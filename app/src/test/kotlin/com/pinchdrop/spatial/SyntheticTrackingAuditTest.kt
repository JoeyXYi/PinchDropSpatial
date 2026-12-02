package com.pinchdrop.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.Random
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Controlled inputs only. Neither the noise levels nor the projection model describe a headset. */
class SyntheticTrackingAuditTest {
    @Test
    fun `corner accuracy with 20 degree tilt and measured synthetic jitter`() {
        val profiles = listOf(
            NoiseProfile("exact", 0f, 0f),
            NoiseProfile("mild", 0.002f, 0.00075f),
            NoiseProfile("heavy", 0.0032f, 0.0015f),
            NoiseProfile("stress", 0.005f, 0.0025f),
        )
        val report = profiles.mapIndexed { index, profile ->
            val layouts = Random(GEOMETRY_SEED)
            val noise = Random(NOISE_SEED + index)
            val metrics = CornerMetrics()
            for (width in widths) for (aspect in aspects) {
                repeat(120) {
                    val expected = layout(layouts, width, aspect)
                    when (val result = runAlignment(expected, profile, noise)) {
                        AlignmentRun.TimedOut -> metrics.timeouts++
                        AlignmentRun.Rejected -> metrics.geometryRejected++
                        is AlignmentRun.Aligned -> metrics.compare(expected, result.pose)
                    }
                }
            }
            println(metrics.describe(profile))
            metrics
        }

        assertEquals(1920, report[0].accepted)
        assertTrue(report[0].millimeters.quantile(0.95) < 0.002)
        assertTrue(report[1].accepted >= 1900)
        assertTrue(report[1].millimeters.quantile(0.95) < 6.0)
        assertTrue(report[2].accepted >= 1600)
        assertTrue(report[2].millimeters.quantile(0.95) < 9.0)
        assertTrue(report[3].accepted >= 1600)
        assertTrue(report[3].millimeters.quantile(0.95) < 14.0)
    }

    @Test
    fun `incorrect winding back facing and nearly collinear taps are rejected`() {
        val layouts = Random(GEOMETRY_SEED + 1)
        val noise = Random(NOISE_SEED + 1)
        val rejected = linkedMapOf("reverse winding" to 0, "back facing" to 0, "nearly collinear" to 0,
            "wrong aspect" to 0, "ambiguous 90-degree rotation of square" to 0)
        val attempts = 480
        repeat(attempts) { trial ->
            val expected = layout(layouts, widths[trial % widths.size], aspects[trial / widths.size % aspects.size])
            val (left, right, top) = expected.tappedCorners()
            val flipped = expected.copy(right = -expected.right)
            val wrongTurn = expected.copy(aspect = 1f)
            val observations = mapOf(
                "reverse winding" to (listOf(top, right, left) to expected.aspect),
                "back facing" to (flipped.tappedCorners() to expected.aspect),
                "nearly collinear" to (listOf(left, right,
                    right + expected.right * (expected.heightMeters * 0.85f) + expected.up * (expected.heightMeters * 0.10f),
                ) to expected.aspect),
                "wrong aspect" to (listOf(left, right, top) to expected.aspect * 1.75f),
                "ambiguous 90-degree rotation of square" to (listOf(
                    wrongTurn.point(1f, 1f), wrongTurn.point(1f, 0f), wrongTurn.point(0f, 0f),
                ) to 1f),
            )
            for ((label, observation) in observations) {
                val (points, aspect) = observation
                if (fit(points.map { it + noise.vector(0.001f) }, aspect) is PhotoCornerFit.Rejected) {
                    rejected[label] = rejected.getValue(label) + 1
                }
            }
        }
        println(rejected.entries.joinToString(" | ") { "${it.key}: ${it.value}/$attempts rejected" })
        assertEquals(attempts, rejected.getValue("reverse winding"))
        assertEquals(attempts, rejected.getValue("back facing"))
        assertEquals(attempts, rejected.getValue("nearly collinear"))
        assertEquals(attempts, rejected.getValue("wrong aspect"))
        assertEquals(0, rejected.getValue("ambiguous 90-degree rotation of square"))
    }

    @Test
    fun `isolated open spikes cannot release across a pause and a fresh gesture still works`() {
        val noise = Random(NOISE_SEED + 19)
        val attempts = 240
        repeat(attempts) { trial ->
            val simulation = PickupSimulation(PhotoPixels(1, 1, intArrayOf(-1)), 64)
            assertTrue(simulation.calibrate(head, Vec3(0f, 1.25f, -0.42f), 0.069f))
            val gesture = GestureClock(simulation, noise)
            gesture.runFor(0.4, open = true)
            gesture.runFor(3.0, open = false)
            assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)

            gesture.packet(open = true)
            val shortPause = trial % 2 == 0
            gesture.waitWithoutUpdates(if (shortPause) noise.uniform(0.116, 0.176) else noise.uniform(0.230, 0.430))
            gesture.packet(open = true)
            gesture.runFor(0.085, open = false)
            assertNull("pause trial $trial opened without a sustained gesture", simulation.reveal)

            if (shortPause) {
                assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)
            } else {
                assertEquals(PickupStatus.OPEN_HAND, simulation.status)
                gesture.runFor(0.3, open = true)
                gesture.runFor(2.9, open = false)
            }
            gesture.runFor(0.23, open = true)
            assertNotNull("pause trial $trial did not allow a deliberate release", simulation.reveal)
        }
        println("Gesture pause audit: 0/$attempts false releases, $attempts/$attempts deliberate releases")
    }

    @Test
    fun `corner dwell rejects continuous drift and returning to the previously tapped corner`() {
        val alignment = PhoneAlignment(0.0, quick = false)
        val firstCorner = Vec3(-0.05f, 1.28f, -0.42f)
        val nextCorner = firstCorner + Vec3(0.042f, 0f, 0f)
        var time = 1.0
        fun hold(point: Vec3, seconds: Double): Int {
            val stop = time + seconds
            var count = 0
            while (time < stop) {
                val hand = TrackedHand(point, null, null, time)
                if (alignment.observe(time, hand, head) != null) count++
                time += 1.0 / 30
            }
            return count
        }

        repeat(42) { frame ->
            val moving = firstCorner + Vec3(frame * 0.002f, 0f, 0f)
            assertNull(alignment.observe(time, TrackedHand(moving, null, null, time), head))
            time += 1.0 / 30
        }
        assertEquals(1, hold(firstCorner, 0.78))
        assertEquals(1, alignment.guide!!.completed)

        time += 0.22
        assertEquals(0, hold(nextCorner, 0.11))
        assertEquals(0, hold(firstCorner, 1.20))
        assertEquals(1, alignment.guide!!.completed)
        assertEquals(1, hold(nextCorner, 0.86))
        assertEquals(2, alignment.guide!!.completed)
    }

    private fun runAlignment(expected: PhotoPose, profile: NoiseProfile, noise: Random): AlignmentRun {
        val alignment = PhoneAlignment(0.0, quick = false)
        var now = 1.0
        val colors = PhotoPixels(1, 1, intArrayOf(-1))
        val simulation = PickupSimulation(colors, 64)
        for (point in expected.tappedCorners()) {
            val biasedPoint = point + noise.vector(profile.cornerBias)
            while (!alignment.expired(now)) {
                val tip = biasedPoint + noise.vector(profile.packetNoise)
                val observation = TrackedHand(tip, null, null, observedAtSeconds = now)
                val accepted = alignment.observe(now, observation, head) != null
                now += 1.0 / 30.0
                if (accepted) break
            }
            if (alignment.expired(now)) return AlignmentRun.TimedOut
            now += 0.21
        }

        // Use the actual Stage path, including dwell and transfer to simulation.
        check(alignment.complete)
        val fault = alignment.apply(simulation, head, quickWidthMeters = 0.069f, aspect = expected.aspect)
        return if (fault == null) AlignmentRun.Aligned(simulation.photoPose!!) else AlignmentRun.Rejected
    }

    private fun layout(rng: Random, width: Float, aspect: Float): PhotoPose {
        val angle = rng.uniform(0.0, 2.0 * PI).toFloat()
        val tiltAxis = Vec3(cos(angle), sin(angle), 0f)
        val tilt = (20 * PI / 180.0).toFloat()
        val roll = rng.uniform(-0.27, 0.27).toFloat()
        val right = rotate(Vec3(cos(roll), sin(roll), 0f), tiltAxis, tilt)
        val up = rotate(Vec3(-sin(roll), cos(roll), 0f), tiltAxis, tilt)
        return PhotoPose(Vec3(
            rng.uniform(-0.13, 0.13).toFloat(),
            (head.position.y + rng.uniform(-0.26, 0.12)).toFloat(),
            -rng.uniform(0.30, 0.75).toFloat(),
        ), right, up, width, aspect)
    }

    private fun rotate(vector: Vec3, axis: Vec3, radians: Float) =
        vector * cos(radians) + axis.cross(vector) * sin(radians) + axis * (axis.dot(vector) * (1f - cos(radians)))

    private fun fit(points: List<Vec3>, aspect: Float): PhotoCornerFit =
        solvePhotoCorners(points[0], points[1], points[2], head.position, aspect)

    private fun PhotoPose.tappedCorners() = listOf(point(0f, 1f), point(1f, 1f), point(1f, 0f))

    private class GestureClock(private val simulation: PickupSimulation, private val rng: Random) {
        private var time = 0.0
        private val handCenter = Vec3(0.16f, 1.22f, -0.44f)

        fun packet(open: Boolean) {
            val gap = ((if (open) 0.066f else 0.014f) + rng.nextGaussian().toFloat() * 0.003f).coerceAtLeast(0.004f)
            val position = handCenter + rng.vector(0.0018f)
            val hand = TrackedHand(position + Vec3(gap, 0.02f, 0f), position + Vec3(0f, 0.02f, 0f), position, time)
            simulation.update(time, hand, head)
            simulation.update(time + 0.006, hand, head)
            time += rng.uniform(0.021, 0.039)
        }

        fun runFor(duration: Double, open: Boolean) {
            val stop = time + duration
            while (time < stop) packet(open)
        }

        fun waitWithoutUpdates(duration: Double) {
            time += duration - 0.03
        }
    }

    private data class NoiseProfile(val name: String, val packetNoise: Float, val cornerBias: Float)

    private sealed interface AlignmentRun {
        data class Aligned(val pose: PhotoPose) : AlignmentRun
        data object Rejected : AlignmentRun
        data object TimedOut : AlignmentRun
    }

    private class CornerMetrics {
        var accepted = 0
        var geometryRejected = 0
        var timeouts = 0
        val millimeters = ArrayList<Double>()
        private val pixels = ArrayList<Double>()
        private val untappedMillimeters = ArrayList<Double>()

        fun compare(expected: PhotoPose, aligned: PhotoPose) {
            accepted++
            for (v in listOf(0f, 1f)) for (u in listOf(0f, 1f)) {
                val truth = expected.point(u, v)
                val estimate = aligned.point(u, v)
                val spatial = truth.distanceTo(estimate) * 1000.0
                millimeters.add(spatial)
                pixels.add(projectedDistance(truth, estimate))
                if (u == 0f && v == 0f) untappedMillimeters.add(spatial)
            }
        }

        fun describe(profile: NoiseProfile): String = String.format(
            Locale.ROOT,
            "%s σ=%.2f mm per axis, corner bias σ=%.2f mm: accepted=%d rejects=%d timeouts=%d | all corners P50/P95 %.3f/%.3f mm, %.3f/%.3f px | untapped corner P95 %.3f mm",
            profile.name, profile.packetNoise * 1000.0, profile.cornerBias * 1000.0,
            accepted, geometryRejected, timeouts,
            millimeters.quantile(0.50), millimeters.quantile(0.95),
            pixels.quantile(0.50), pixels.quantile(0.95), untappedMillimeters.quantile(0.95),
        )
    }

    private companion object {
        const val GEOMETRY_SEED = 831104L
        const val NOISE_SEED = 448109L
        val widths = listOf(0.035f, 0.045f, 0.069f, 0.115f)
        val aspects = listOf(9f / 16f, 1f, 4f / 3f, 16f / 9f)
        val head = HeadPose(Vec3(0f, 1.62f, 0f), Vec3.FORWARD, Vec3.UP)

        fun Random.uniform(min: Double, max: Double): Double = min + (max - min) * nextDouble()

        fun Random.vector(sigma: Float) = if (sigma == 0f) Vec3.ZERO else Vec3(
            nextGaussian().toFloat() * sigma, nextGaussian().toFloat() * sigma, nextGaussian().toFloat() * sigma,
        )

        fun List<Double>.quantile(p: Double): Double {
            val sorted = sorted()
            return sorted[(ceil(p * size).toInt() - 1).coerceIn(0, lastIndex)]
        }

        fun projectedDistance(a: Vec3, b: Vec3): Double {
            val eyeA = a - head.position
            val eyeB = b - head.position
            return 500.0 * hypot((eyeA.x / eyeA.z - eyeB.x / eyeB.z).toDouble(),
                (eyeA.y / eyeA.z - eyeB.y / eyeB.z).toDouble())
        }
    }
}

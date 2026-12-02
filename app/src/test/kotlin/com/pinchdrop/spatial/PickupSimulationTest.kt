package com.pinchdrop.spatial

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PickupSimulationTest {
    private val photo = PhotoPixels(2, 4, intArrayOf(RED, BLUE, RED, BLUE, RED, BLUE, RED, BLUE))
    private val head = HeadPose(Vec3(0f, 1.65f, 0f), Vec3.FORWARD, Vec3.UP)
    private val phone = Vec3(0.05f, 1.27f, -0.45f)
    private val palm = Vec3(0.22f, 1.19f, -0.40f)
    private val open = hand(gap = 0.063f)
    private val pinch = hand(gap = 0.015f)

    @Test
    fun `manual calibration makes a head facing plane at the fingertip`() {
        val simulation = PickupSimulation(photo)
        assertEquals(PickupStatus.NEEDS_PHOTO, simulation.status)
        assertFalse(simulation.calibrate(head, head.position, 0.07f))
        assertFalse(simulation.calibrate(head, phone, Float.NaN))
        assertFalse(simulation.setPhotoPose(PhotoPose(phone, Vec3.UP, Vec3.UP, 0.07f, 0.5f)))
        assertTrue(simulation.calibrate(head, phone, 0.07f))

        val pose = simulation.photoPose!!
        assertEquals(phone, pose.point(0.5f, 0.5f))
        assertEquals(0.035f, pose.point(1f, 0f).x - phone.x, EPSILON)
        assertEquals(0.07f, pose.point(1f, 0f).y - phone.y, EPSILON)
        assertTrue(pose.normal.dot(head.position - phone) > 0f)
        assertEquals(PickupStatus.OPEN_HAND, simulation.status)
    }

    @Test
    fun `pickup renders the original photo colors then opens into a world locked scene`() {
        val simulation = calibrated()
        begin(simulation)
        advance(simulation, 0.18, 0.28, pinch)
        val sheet = sampleSparks(simulation)
        assertTrue(sheet.size in 1..1400)
        assertEquals(setOf(RED and 0xFFFFFF, BLUE and 0xFFFFFF), sheet.map { it.rgb }.toSet())
        assertTrue(sheet.all { it.position.z in (phone.z - 0.001f)..(phone.z + 0.003f) })
        val photoPlane = simulation.photoPose!!
        assertTrue(sheet.all { spark ->
            val offset = spark.position - phone
            val extent = spark.radius * 1.4143f
            abs(offset.dot(photoPlane.right)) + extent <= photoPlane.widthMeters * 0.5f &&
                abs(offset.dot(photoPlane.up)) + extent <= photoPlane.heightMeters * 0.5f
        })

        advance(simulation, 0.3, 3.0, pinch)
        assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)
        assertNull(simulation.reveal)
        assertTrue("Settled photo grains should have been absorbed", sampleSparks(simulation).isEmpty())
        advance(simulation, 3.01, 3.13, open)
        val released = simulation.reveal!!
        assertTrue(released.center.distanceTo(palm) < 0.006f)
        assertEquals(head.position + Vec3.FORWARD * 0.36f, released.destination)
        assertNull("Opening the hand should retire its particle mesh", simulation.snapshotSparks())

        val movedHead = HeadPose(Vec3(0.7f, 1.62f, 0.3f), Vec3.RIGHT, Vec3.UP)
        simulation.update(5.7, null, movedHead)
        val finished = simulation.reveal!!
        assertEquals(PickupStatus.REVEALED, simulation.status)
        assertEquals(released.destination, finished.destination)
        assertEquals(released.forward, finished.forward)
        assertEquals(finished.destination.x, finished.modelPosition.x, EPSILON)
        assertEquals(finished.destination.y, finished.modelPosition.y, EPSILON)
        assertEquals(finished.destination.z, finished.modelPosition.z, EPSILON)
        assertTrue(sampleSparks(simulation).isEmpty())
    }

    @Test
    fun `an already pinched hand and a brief tap cannot activate the reveal`() {
        val simulation = calibrated()
        advance(simulation, 0.0, 0.2, pinch)
        assertEquals(PickupStatus.OPEN_HAND, simulation.status)
        advance(simulation, 0.21, 0.36, open)
        advance(simulation, 0.37, 0.44, pinch)
        assertEquals(PickupStatus.COLLECTING, simulation.status)
        advance(simulation, 0.45, 3.4, open)
        assertEquals(PickupStatus.READY, simulation.status)
        assertNull(simulation.reveal)
        assertTrue(sampleSparks(simulation).isEmpty())
    }

    @Test
    fun `a one sample open spike does not cancel the early pickup`() {
        val simulation = calibrated()
        begin(simulation)
        simulation.update(0.21, open, head)
        advance(simulation, 0.23, 0.44, pinch)
        assertEquals(PickupStatus.COLLECTING, simulation.status)
        assertTrue(sampleSparks(simulation).isNotEmpty())
    }

    @Test
    fun `pinching survives a near threshold sample while needing a confirmed closing sample`() {
        val simulation = calibrated()
        advance(simulation, 0.00, 0.08, open)
        simulation.update(0.09, pinch, head)
        advance(simulation, 0.10, 0.16, hand(gap = 0.031f))
        assertEquals(PickupStatus.READY, simulation.status)

        // A fresh closing sample commits the previously debounced approach to the threshold.
        simulation.update(0.17, pinch, head)
        assertEquals(PickupStatus.COLLECTING, simulation.status)
    }

    @Test
    fun `re-rendering a single tracking packet cannot confirm a pinch or a release`() {
        val simulation = calibrated()
        advance(simulation, 0.00, 0.07, open.copy(observedAtSeconds = 0.0))
        assertEquals(PickupStatus.OPEN_HAND, simulation.status)
        simulation.update(0.08, open.copy(observedAtSeconds = 0.078), head)
        assertEquals(PickupStatus.READY, simulation.status)

        advance(simulation, 0.10, 0.18, pinch.copy(observedAtSeconds = 0.1))
        assertEquals(PickupStatus.READY, simulation.status)
        advance(simulation, 0.19, 3.0, pinch)
        assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)

        advance(simulation, 3.01, 3.15, open.copy(observedAtSeconds = 3.01))
        assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)
        assertNull(simulation.reveal)
        simulation.update(3.16, open.copy(observedAtSeconds = 3.155), head)
        assertNull(simulation.reveal)
        simulation.update(3.22, open.copy(observedAtSeconds = 3.215), head)
        assertNotNull(simulation.reveal)
    }

    @Test
    fun `brief occlusion keeps the transfer while a long dropout never counts as release`() {
        val simulation = calibrated()
        begin(simulation)
        advance(simulation, 0.18, 1.0, pinch)
        advance(simulation, 1.02, 1.15, null)
        assertEquals(PickupStatus.COLLECTING, simulation.status)
        assertNull(simulation.reveal)
        advance(simulation, 1.16, 3.0, pinch)
        assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)

        advance(simulation, 3.01, 3.12, TrackedHand(null, null, palm))
        assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)
        assertNull(simulation.reveal)
        advance(simulation, 3.13, 3.45, TrackedHand(null, null, palm))
        assertEquals(PickupStatus.OPEN_HAND, simulation.status)
        advance(simulation, 3.46, 3.80, open)
        assertEquals(PickupStatus.READY, simulation.status)
        assertNull(simulation.reveal)

        advance(simulation, 3.81, 6.65, pinch)
        assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)
        advance(simulation, 6.66, 6.85, open)
        assertNotNull(simulation.reveal)
    }

    @Test
    fun `a frame pause cannot convert a lost pinch into a late reveal`() {
        val simulation = calibrated()
        begin(simulation)
        advance(simulation, 0.18, 3.0, pinch)
        assertEquals(PickupStatus.OPEN_TO_REVEAL, simulation.status)
        advance(simulation, 4.0, 4.35, open)
        assertEquals(PickupStatus.READY, simulation.status)
        assertNull(simulation.reveal)
    }

    @Test
    fun `different render rates produce the same world placement from 30 Hz hand measurements`() {
        val revealTimes = listOf(24, 45, 72, 120).map { framesPerSecond ->
            val simulation = calibrated()
            var firstReveal = Double.NaN
            repeat(6 * framesPerSecond) { frame ->
                val now = frame.toDouble() / framesPerSecond
                val sensorSample = (now * 30).toInt() / 30.0
                val sample = if (sensorSample in 0.35..3.10) pinch else open
                simulation.update(now, sample.copy(observedAtSeconds = sensorSample), head)
                if (simulation.reveal != null && firstReveal.isNaN()) firstReveal = now
            }
            assertEquals(PickupStatus.REVEALED, simulation.status)
            assertEquals(head.position + Vec3.FORWARD * 0.36f, simulation.reveal!!.destination)
            firstReveal
        }
        assertTrue(revealTimes.max() - revealTimes.min() <= 0.10)
    }

    @Test
    fun `a deliberate hold followed by an early open still completes its transfer`() {
        val simulation = calibrated()
        begin(simulation)
        advance(simulation, 0.18, 0.7, pinch)
        advance(simulation, 0.71, 1.7, open)
        assertEquals(PickupStatus.COLLECTING, simulation.status)
        assertNull(simulation.reveal)
        advance(simulation, 1.71, 3.0, open)
        assertNotNull(simulation.reveal)
    }

    @Test
    fun `preview supports an uncalibrated scene and replay preserves calibration`() {
        val simulation = PickupSimulation(photo)
        simulation.showPreview(1.0, head)
        assertEquals(PickupStatus.REVEALING, simulation.status)
        simulation.update(3.3, null, null)
        assertEquals(PickupStatus.REVEALED, simulation.status)
        simulation.reset()
        assertEquals(PickupStatus.NEEDS_PHOTO, simulation.status)

        assertTrue(simulation.calibrate(head, phone, 0.07f))
        simulation.showPreview(3.4, head)
        simulation.reset()
        assertEquals(PickupStatus.OPEN_HAND, simulation.status)
        assertEquals(phone, simulation.photoPose!!.center)
        simulation.clearPhotoPose()
        assertEquals(PickupStatus.NEEDS_PHOTO, simulation.status)
    }

    @Test
    fun `reveal distance clamps both endpoints and ignores nonfinite values`() {
        val simulation = PickupSimulation(photo)
        assertEquals(0.36f, simulation.revealDistanceMeters, EPSILON)
        assertEquals(0.16f, simulation.setRevealDistanceMeters(-5f), EPSILON)
        assertEquals(0.16f, simulation.setRevealDistanceMeters(Float.NaN), EPSILON)
        assertEquals(0.16f, simulation.setRevealDistanceMeters(Float.POSITIVE_INFINITY), EPSILON)
        assertEquals(3.36f, simulation.setRevealDistanceMeters(10f), EPSILON)
        assertEquals(3.36f, simulation.setRevealDistanceMeters(Float.NEGATIVE_INFINITY), EPSILON)
    }

    @Test
    fun `moving the scene after preview uses the captured viewer and world heading`() {
        val simulation = calibrated()
        simulation.setRevealDistanceMeters(0.16f)
        simulation.showPreview(0.1, head)
        assertEquals(head.position + Vec3.FORWARD * 0.16f, simulation.reveal!!.destination)

        val turned = HeadPose(Vec3(1f, 1.90f, -0.7f), Vec3.RIGHT, Vec3.UP)
        simulation.update(2.2, null, turned)
        assertEquals(head.position + Vec3.FORWARD * 0.16f, simulation.reveal!!.destination)
        simulation.setRevealDistanceMeters(3.36f)
        assertEquals(head.position + Vec3.FORWARD * 3.36f, simulation.reveal!!.destination)
        simulation.update(3.0, null, turned)
        assertEquals(head.position + Vec3.FORWARD * 3.36f, simulation.reveal!!.destination)
        assertEquals(Vec3.FORWARD, simulation.reveal!!.forward)
        assertEquals(PickupStatus.REVEALED, simulation.status)
    }

    @Test
    fun `manual pickup and replay keep the selected distance and fresh release heading`() {
        val simulation = calibrated()
        simulation.setRevealDistanceMeters(1.36f)
        begin(simulation)
        advance(simulation, 0.18, 3.0, pinch)
        advance(simulation, 3.01, 3.12, open)
        assertEquals(head.position + Vec3.FORWARD * 1.36f, simulation.reveal!!.destination)

        simulation.reset()
        assertEquals(PickupStatus.OPEN_HAND, simulation.status)
        assertEquals(1.36f, simulation.revealDistanceMeters, EPSILON)
        advance(simulation, 3.2, 3.3, open)
        advance(simulation, 3.31, 6.2, pinch)
        val newHead = HeadPose(Vec3(-0.4f, 1.60f, 0.2f), Vec3.RIGHT, Vec3.UP)
        simulation.update(6.21, open, newHead)
        simulation.update(6.28, open, newHead)
        assertEquals(newHead.position + Vec3.RIGHT * 1.36f, simulation.reveal!!.destination)

        simulation.clearPhotoPose()
        simulation.showPreview(7.0, newHead)
        assertEquals(newHead.position + Vec3.RIGHT * 1.36f, simulation.reveal!!.destination)
    }

    @Test
    fun `height and distance retarget an in-progress preview along locked world axes`() {
        val simulation = PickupSimulation(photo)
        val rolledHead = HeadPose(head.position, Vec3.FORWARD, Vec3(0.6f, 0.8f, 0f))
        val movedHead = HeadPose(Vec3(1f, 2f, 0.4f), Vec3.RIGHT, Vec3.UP)
        assertEquals(0f, simulation.revealHeightMeters, EPSILON)

        simulation.showPreview(0.1, rolledHead)
        simulation.update(0.85, null, movedHead)
        val growing = simulation.reveal!!
        val revision = simulation.sparkRevision
        assertTrue(growing.progress > 0f && growing.progress < 1f)
        assertEquals(3f, simulation.setRevealHeightMeters(10f), EPSILON)
        assertEquals(3f, simulation.setRevealHeightMeters(Float.NaN), EPSILON)
        assertEquals(3f, simulation.setRevealHeightMeters(Float.POSITIVE_INFINITY), EPSILON)
        assertTrue(simulation.sparkRevision > revision)
        assertEquals(
            growing.copy(destination = head.position + Vec3.FORWARD * 0.36f + Vec3.UP * 3f),
            simulation.reveal,
        )

        simulation.setRevealDistanceMeters(1.16f)
        assertEquals(head.position + Vec3.FORWARD * 1.16f + Vec3.UP * 3f, simulation.reveal!!.destination)
        assertEquals(-3f, simulation.setRevealHeightMeters(-10f), EPSILON)
        assertEquals(-3f, simulation.setRevealHeightMeters(Float.NEGATIVE_INFINITY), EPSILON)
        simulation.update(2.1, null, movedHead)
        val final = simulation.reveal!!
        assertEquals(PickupStatus.REVEALED, simulation.status)
        assertEquals(head.position + Vec3.FORWARD * 1.16f - Vec3.UP * 3f, final.destination)
        assertTrue(final.modelPosition.distanceTo(final.destination) < EPSILON)
    }

    @Test
    fun `gesture replay retains both adjustments and captures a new release origin`() {
        val simulation = calibrated()
        simulation.setRevealHeightMeters(-0.2f)
        simulation.setRevealDistanceMeters(1.36f)
        begin(simulation)
        advance(simulation, 0.18, 3.0, pinch)
        advance(simulation, 3.01, 3.12, open)
        assertEquals(head.position + Vec3.FORWARD * 1.36f - Vec3.UP * 0.2f, simulation.reveal!!.destination)

        simulation.setRevealHeightMeters(0.35f)
        simulation.reset()
        assertEquals(PickupStatus.OPEN_HAND, simulation.status)
        assertEquals(0.35f, simulation.revealHeightMeters, EPSILON)
        assertEquals(1.36f, simulation.revealDistanceMeters, EPSILON)

        advance(simulation, 3.2, 3.3, open)
        advance(simulation, 3.31, 6.2, pinch)
        val newHead = HeadPose(Vec3(-0.4f, 1.30f, 0.2f), Vec3.RIGHT, Vec3.UP)
        simulation.update(6.21, open, newHead)
        simulation.update(6.28, open, newHead)
        val destination = newHead.position + Vec3.RIGHT * 1.36f + Vec3.UP * 0.35f
        assertEquals(destination, simulation.reveal!!.destination)

        simulation.update(8.3, null, head)
        assertEquals(destination, simulation.reveal!!.destination)
        simulation.setRevealHeightMeters(0f)
        assertEquals(newHead.position + Vec3.RIGHT * 1.36f, simulation.reveal!!.destination)
    }

    @Test
    fun `a captured flight stays byte stable after hand movement reset and a new photo plane`() {
        val simulation = calibrated()
        assertNull(simulation.snapshotSparks())
        begin(simulation)
        advance(simulation, 0.18, 0.90, pinch)
        val frame = checkNotNull(simulation.snapshotSparks())
        val original = sampleSparks(simulation)
        val duringFlight = simulation.sparkRevision
        assertTrue(original.isNotEmpty())

        val displacement = Vec3(-0.23f, 0.13f, 0.06f)
        val movedHand = TrackedHand(pinch.indexTip!! + displacement, pinch.thumbTip!! + displacement, palm + displacement)
        advance(simulation, 0.91, 1.16, movedHand)
        assertEquals(duringFlight, simulation.sparkRevision)
        assertTrue(original != sampleSparks(simulation))
        simulation.reset()
        assertTrue(simulation.sparkRevision > duringFlight)
        assertNull(simulation.snapshotSparks())

        assertTrue(simulation.calibrate(head, phone + Vec3(0.10f, 0f, 0.03f), 0.10f))
        simulation.setRevealDistanceMeters(1.56f)
        advance(simulation, 1.17, 1.29, open)
        advance(simulation, 1.30, 2.11, movedHand)
        assertTrue(original != sampleSparks(simulation))

        val worker = Executors.newSingleThreadExecutor()
        try {
            repeat(3) {
                val expanded = worker.submit<List<Spark>> { sampleSparks(frame) }.get(3, TimeUnit.SECONDS)
                assertEquals(original, expanded)
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun `release retires the hand mesh and preserves the captured photo flight`() {
        val simulation = calibrated()
        begin(simulation)
        advance(simulation, 0.18, 0.90, pinch)
        val frame = checkNotNull(simulation.snapshotSparks())
        val original = sampleSparks(simulation)
        val initialRevision = simulation.sparkRevision
        assertTrue(original.isNotEmpty())

        advance(simulation, 0.91, 3.0, pinch)
        advance(simulation, 3.01, 3.13, open)
        assertNotNull(simulation.reveal)
        assertTrue(simulation.sparkRevision > initialRevision)
        for (now in listOf(3.13, 3.24, 3.38, 3.62, 4.04)) {
            simulation.update(now, open, head)
            assertNull("Released hand emitted a second mesh at $now", simulation.snapshotSparks())
        }
        simulation.setRevealDistanceMeters(2.8f)
        assertEquals(original, sampleSparks(frame))
    }

    @Test
    fun `preview unfolds without inventing particles from a hand`() {
        val simulation = PickupSimulation(photo)
        simulation.showPreview(1.0, head)
        for (elapsed in listOf(0.0, 0.05, 0.12, 0.25, 0.5, 0.9, 1.9)) {
            simulation.update(1.0 + elapsed, null, head)
            assertNotNull(simulation.reveal)
            assertNull("Preview emitted a hand mesh at +${elapsed}s", simulation.snapshotSparks())
        }
    }

    private fun calibrated() = PickupSimulation(photo).also {
        assertTrue(it.calibrate(head, phone, 0.07f))
    }

    private fun hand(gap: Float) = TrackedHand(palm + Vec3(gap, 0.02f, 0f), palm + Vec3(0f, 0.02f, 0f), palm)

    private fun begin(simulation: PickupSimulation) {
        advance(simulation, 0.00, 0.08, open)
        assertEquals(PickupStatus.READY, simulation.status)
        advance(simulation, 0.09, 0.17, pinch)
        assertEquals(PickupStatus.COLLECTING, simulation.status)
    }

    private fun advance(simulation: PickupSimulation, from: Double, to: Double, hand: TrackedHand?) {
        var now = from
        while (now < to) {
            simulation.update(now, hand, head)
            now += 1.0 / 90.0
        }
        simulation.update(to, hand, head)
    }

    private data class Spark(val position: Vec3, val rgb: Int, val alpha: Float, val radius: Float)

    private fun sampleSparks(simulation: PickupSimulation): List<Spark> = sampleSparks(simulation::forEachSpark)

    private fun sampleSparks(snapshot: SparkSnapshot): List<Spark> = buildList {
        snapshot.forEachSpark { x, y, z, rgb, alpha, radius ->
            val position = Vec3(x, y, z)
            assertTrue(position.isFinite())
            assertTrue(alpha in 0f..1f)
            assertTrue(radius > 0f)
            add(Spark(position, rgb, alpha, radius))
        }
    }

    private companion object {
        const val RED = -0xabf8f
        const val BLUE = -0xe39c1f
        const val EPSILON = 0.0001f
    }
}

package com.pinchdrop.spatial

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MovingHandPickupTest {
    @Test
    fun `one finger can open a moving hand without pulling the pour toward that finger`() {
        for (movingThumb in listOf(true, false)) {
            val pickup = simulation()
            for (frame in 0..340) {
                val now = frame / 90.0
                val travel = ((now - 1.0) / 0.8).toFloat().coerceIn(0f, 1f)
                val actual = start + Vec3.RIGHT * (0.23f * travel + 0.12f * (now - 3.1).toFloat().coerceAtLeast(0f))
                val opening = now < 0.16 || now >= 3.1
                val gap = if (opening) 0.080f else 0.014f
                val index = actual + Vec3.UP * (0.061f + if (movingThumb) 0f else gap - 0.014f)
                val thumb = index - Vec3.UP * gap
                pickup.update(now, TrackedHand(index, thumb, start, now), head)
                val pour = pickup.pouringPhoto
                if (pour != null) {
                    assertTrue("Opening a finger moved the release by ${pour.source.center.distanceTo(actual)} m",
                        pour.source.center.distanceTo(actual) < 0.007f)
                    break
                }
            }
            assertNotNull(pickup.reveal)
        }
    }

    private val head = HeadPose(Vec3(0f, 1.65f, 0f), Vec3.FORWARD, Vec3.UP)
    private val start = Vec3(0.13f, 1.41f, -0.47f)
    private val photo = PhotoPixels(1, 1, intArrayOf(-1))

    private fun simulation() = PickupSimulation(photo).apply {
        check(calibrate(head, Vec3(0.09f, 1.53f, -0.62f), 0.20f))
    }

    private fun hand(at: Vec3, reportedPalm: Vec3?, now: Double, open: Boolean): TrackedHand {
        val midpoint = at + Vec3(0f, 0.055f, -0.016f)
        val halfGap = Vec3(if (open) 0.035f else 0.007f, 0f, 0f)
        return TrackedHand(midpoint + halfGap, midpoint - halfGap, reportedPalm, now)
    }

    @Test
    fun `late flight and release follow moving fingertips when the palm joint freezes or disappears`() {
        val displacement = Vec3(0.26f, 0.04f, -0.02f)
        for (mode in listOf("healthy", "absent", "frozen", "jitter at old pose")) {
            val simulation = simulation()
            for (frame in 0..300) {
                val now = frame / 90.0
                val observed = (frame / 3) / 30.0
                val movement = ((observed - 0.8) / 0.55).coerceIn(0.0, 1.0).toFloat()
                val actual = start + displacement * movement
                val palm = when {
                    movement == 0f || mode == "healthy" -> actual
                    mode == "frozen" -> start
                    mode == "jitter at old pose" -> start + Vec3(
                        0.0075f * cos(observed * 34).toFloat(), 0.0065f * sin(observed * 34).toFloat(), 0f,
                    )
                    else -> null
                }
                simulation.update(now, hand(actual, palm, observed, observed < 0.17 || observed >= 3.0), head)
                if (frame == 180) {
                    var nearOldHand = 0
                    var nearMovingHand = 0
                    simulation.forEachSpark { x, y, z, _, alpha, _ ->
                        if (alpha >= 0.035f) {
                            val point = Vec3(x, y, z)
                            if (point.distanceTo(start) < 0.06f) nearOldHand++
                            if (point.distanceTo(actual) < 0.06f) nearMovingHand++
                        }
                    }
                    assertTrue("$mode flight ends at the vacated hand ($nearOldHand marks)", nearOldHand < 4)
                    assertTrue("$mode flight never reaches the moving hand", nearMovingHand > 30)
                }
            }
            val release = checkNotNull(simulation.reveal)
            assertTrue("$mode releases from a stale position", release.center.distanceTo(start + displacement) < 0.018f)
            assertNull(simulation.carriedPhoto)
        }
    }

    @Test
    fun `the gathered photo moves with the hand through the receipt cue and pours from its last live phase`() {
        val simulation = simulation()
        val displacement = Vec3(-0.24f, 0.08f, 0.04f)
        var previous = 0f
        var sawPartial = false
        var lastHeld: CarriedPhoto? = null
        var lastHeldAt = Double.NaN
        var pourStart: PourFrame? = null
        var pouredAt = Double.NaN
        for (frame in 0..380) {
            val now = frame / 90.0
            val observed = (frame / 3) / 30.0
            val travel = ((observed - 2.78) / 0.34).coerceIn(0.0, 1.0).toFloat()
            val actual = start + displacement * travel
            simulation.update(now, hand(actual, actual, observed, observed < 0.17 || observed >= 3.40), head)
            val carried = simulation.carriedPhoto
            when {
                now < 1.65 -> assertNull("Nothing has reached the hand at $now", carried)
                simulation.reveal != null -> assertNull("Release retained a second photo at $now", carried)
                carried != null -> {
                    assertTrue(carried.gathered > 0f && carried.gathered >= previous && carried.gathered <= 1f)
                    previous = carried.gathered
                    if (carried.gathered < 1f) sawPartial = true
                    assertEquals(simulation.photoPose!!.right, carried.right)
                    assertEquals(simulation.photoPose!!.up, carried.up)
                    assertTrue("Carried photo lags the current observation", carried.center.distanceTo(actual) < 0.015f)
                    if (lastHeld != null) {
                        assertEquals(now - lastHeldAt, (carried.flowSeconds - lastHeld.flowSeconds).toDouble(), 0.00001)
                    }
                    lastHeld = carried
                    lastHeldAt = now
                }
            }
            if (observed >= 2.80 && simulation.reveal == null) {
                assertNotNull("No photo follows the hand", carried)
                assertEquals(1f, carried!!.gathered, 0.0001f)
            }
            val pour = simulation.pouringPhoto
            if (simulation.reveal == null) {
                assertNull(pour)
            } else if (pourStart == null) {
                val first = checkNotNull(pour)
                val last = checkNotNull(lastHeld)
                assertEquals(0f, first.elapsedSeconds, 0f)
                assertEquals(last.center, first.source.center)
                assertEquals(last.right, first.source.right)
                assertEquals(last.up, first.source.up)
                assertEquals(1f, first.source.gathered, 0f)
                assertEquals(now - lastHeldAt, (first.source.flowSeconds - last.flowSeconds).toDouble(), 0.00001)
                assertTrue(first.direction.dot(head.forward) > 0f)
                assertEquals(1f, first.direction.lengthSquared(), 0.00001f)
                pouredAt = now
                pourStart = first
            } else if (now - pouredAt < PourFrame.DURATION_SECONDS) {
                val current = checkNotNull(pour)
                assertEquals(pourStart.source, current.source)
                assertEquals(pourStart.direction, current.direction)
                assertEquals(now - pouredAt, current.elapsedSeconds.toDouble(), 0.00001)
            } else {
                assertNull(pour)
            }
        }
        assertTrue(sawPartial)
        assertNotNull(simulation.reveal)
        simulation.reset()
        assertNull(simulation.carriedPhoto)
        assertNull(simulation.pouringPhoto)
        simulation.showPreview(5.0, head)
        assertNull(simulation.carriedPhoto)
        assertNull(simulation.pouringPhoto)
    }

    @Test
    fun `a stale packet cannot pin a carried photo in space or falsely trigger release`() {
        val simulation = simulation()
        for (frame in 0..270) {
            val now = frame / 90.0
            simulation.update(now, hand(start, start, now, now < 0.17), head)
        }
        assertNotNull(simulation.carriedPhoto)
        simulation.update(3.10, hand(start, start, 3.0, false), head)
        assertNull(simulation.carriedPhoto)
        assertNull(simulation.reveal)
        val resumed = start + Vec3(0.11f, -0.03f, -0.04f)
        simulation.update(3.11, hand(resumed, resumed, 3.11, false), head)
        assertTrue(simulation.carriedPhoto!!.center.distanceTo(resumed) < 0.015f)
        simulation.update(3.12, hand(resumed, resumed, 3.12, true), head)
        assertNotNull(simulation.carriedPhoto)
        assertFalse(simulation.status == PickupStatus.REVEALING)
        simulation.update(3.13, null, head)
        assertNull(simulation.pouringPhoto)
        simulation.update(3.22, null, head)
        assertNull("Stale tracking during opening must hide the held grains", simulation.carriedPhoto)
        assertNull(simulation.pouringPhoto)
    }

    @Test
    fun `opening the thumb against a fixed index does not pull the photo off a reliable palm`() {
        val simulation = simulation()
        val index = start + Vec3(0.014f, 0.06f, 0f)
        for (frame in 0..310) {
            val now = frame / 90.0
            val gap = if (now < 0.17 || now >= 3.10) 0.085f else 0.010f
            val thumb = index - Vec3(gap, 0f, 0f)
            simulation.update(now, TrackedHand(index, thumb, start, now), head)
            simulation.carriedPhoto?.let { assertTrue(it.center.distanceTo(start) < 0.003f) }
        }
        assertEquals(start, checkNotNull(simulation.pouringPhoto).source.center)
    }
}

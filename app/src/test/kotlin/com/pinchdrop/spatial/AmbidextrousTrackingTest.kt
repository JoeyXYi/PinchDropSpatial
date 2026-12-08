package com.pinchdrop.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AmbidextrousTrackingTest {
    private val head = HeadPose(Vec3(0f, 1.65f, 0f), Vec3.FORWARD, Vec3.UP)
    private val photoCenter = Vec3(0f, 1.41f, -0.62f)
    private val leftPalm = photoCenter + Vec3(-0.20f, 0f, 0f)
    private val rightPalm = photoCenter + Vec3(0.12f, 0f, 0f)

    @Test
    fun `either hand can gather and open independently of the other hand`() {
        for (usesLeft in listOf(true, false)) {
            val fixture = PickupFixture()
            val pickupPalm = if (usesLeft) leftPalm else rightPalm
            val otherPalm = if (usesLeft) rightPalm else leftPalm

            fun advance(frames: Int, pickupOpen: Boolean, otherOpen: Boolean) {
                fixture.advance(frames) { time ->
                    val pickup = hand(pickupPalm, pickupOpen, time)
                    val other = hand(otherPalm, otherOpen, time)
                    if (usesLeft) TrackedHands(pickup, other) else TrackedHands(other, pickup)
                }
            }

            advance(20, pickupOpen = false, otherOpen = true)
            assertEquals(PickupStatus.READY, fixture.simulation.status)
            assertNull(fixture.simulation.carriedPhoto)

            advance(15, pickupOpen = true, otherOpen = true)
            advance(290, pickupOpen = false, otherOpen = true)
            assertEquals(PickupStatus.OPEN_TO_REVEAL, fixture.simulation.status)
            assertEquals(pickupPalm, fixture.simulation.carriedPhoto?.center)
            assertNull(fixture.simulation.reveal)

            advance(18, pickupOpen = true, otherOpen = false)
            assertNotNull(fixture.simulation.reveal)
            assertEquals(pickupPalm, fixture.simulation.reveal?.center)
        }
    }

    @Test
    fun `losing the gathering hand cancels the pickup while a fresh pinch can use the remaining hand`() {
        val fixture = PickupFixture()
        fixture.advance(15) { time -> TrackedHands(left = hand(leftPalm, open = true, time)) }
        fixture.advance(290) { time -> TrackedHands(left = hand(leftPalm, open = false, time)) }
        assertEquals(leftPalm, fixture.simulation.carriedPhoto?.center)

        fixture.advance(15) { time -> TrackedHands(right = hand(rightPalm, open = true, time)) }
        assertEquals(PickupStatus.OPEN_TO_REVEAL, fixture.simulation.status)
        assertNull(fixture.simulation.reveal)

        fixture.advance(25) { time -> TrackedHands(right = hand(rightPalm, open = false, time)) }
        assertEquals(PickupStatus.OPEN_HAND, fixture.simulation.status)
        assertNull(fixture.simulation.reveal)

        fixture.advance(15) { time -> TrackedHands(right = hand(rightPalm, open = true, time)) }
        fixture.advance(290) { time -> TrackedHands(right = hand(rightPalm, open = false, time)) }
        assertEquals(rightPalm, fixture.simulation.carriedPhoto?.center)
    }

    @Test
    fun `each phone corner requires a dwell from one hand and the next corner can use the other`() {
        val alignment = PhoneAlignment(now = 0.0, quick = false)
        val bottomLeft = Vec3(-0.05f, 1.40f, -0.62f)
        val bottomRight = bottomLeft + Vec3.RIGHT * 0.07f
        var now = 1.0

        fun hold(frames: Int, point: Vec3, left: Boolean): List<AlignmentPoint> = buildList {
            repeat(frames) {
                val sample = TrackedHand(point, null, null, now)
                val hands = if (left) TrackedHands(left = sample) else TrackedHands(right = sample)
                alignment.observeHands(now, hands, head)?.let(::add)
                now += 1.0 / 30.0
            }
        }

        assertEquals(emptyList<AlignmentPoint>(), hold(12, bottomLeft, left = false))
        assertEquals(emptyList<AlignmentPoint>(), hold(12, bottomLeft, left = true))
        assertEquals(listOf(AlignmentPoint.BOTTOM_LEFT), hold(9, bottomLeft, left = true))
        assertEquals(listOf(AlignmentPoint.BOTTOM_RIGHT), hold(30, bottomRight, left = false))
    }

    private fun hand(palm: Vec3, open: Boolean, time: Double): TrackedHand {
        val index = palm + Vec3.UP * 0.061f
        val thumb = index - Vec3.UP * (if (open) 0.082f else 0.015f)
        return TrackedHand(index, thumb, palm, time)
    }

    private inner class PickupFixture {
        val simulation = PickupSimulation(PhotoPixels(1, 1, intArrayOf(-1)), targetParticleCount = 64).apply {
            check(calibrate(head, photoCenter, 0.20f))
        }
        private var frame = 0

        fun advance(frames: Int, hands: (Double) -> TrackedHands) {
            repeat(frames) {
                val now = frame++ / 100.0
                simulation.updateHands(now, hands(now), head)
            }
        }
    }
}

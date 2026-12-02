package com.pinchdrop.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoFlowTest {
    private val flow = PhotoFlow().apply {
        setPhoto(PhotoPixels(2, 2, intArrayOf(0xFFAA33, 0x2266CC, 0x667733, 0x9F5522)))
    }

    private data class Grain(val center: Vec3, val radius: Float, val tail: Float, val color: Int)

    private fun frame(time: Float, fill: Float = 1f, elapsed: Float = 0f, direction: Vec3 = Vec3.ZERO): Map<Int, Grain> =
        buildMap {
            flow.sample(time, fill, elapsed, direction, -Vec3.UP) { id, x, y, z, radius, tail, color ->
                put(id, Grain(Vec3(x, y, z), radius, tail, color))
            }
        }

    @Test
    fun `color keeps circulating with a stationary hand before and after the cue`() {
        for (time in listOf(2.2f, 4f, 90f, 1800f)) {
            val collecting = frame(time, fill = 0.65f)
            val settled = frame(time)
            assertTrue(collecting.size in 1 until settled.size)
            assertEquals(PhotoFlow.COUNT, settled.size)
            assertEquals(4, settled.values.map { it.color }.toSet().size)
            for (dt in listOf(0.12f, 0.75f)) {
                val later = frame(time + dt)
                val movement = settled.map { (id, grain) ->
                    assertEquals(grain.color, later.getValue(id).color)
                    grain.center.distanceTo(later.getValue(id).center)
                }.sorted()
                assertTrue("Flow froze at $time + $dt", movement[movement.size / 2] > 0.003f)
            }
        }
    }

    @Test
    fun `the same moving grains leave immediately and stretch into a stream`() {
        val heldTime = 4.12f
        val held = frame(heldTime)
        val directions = listOf(Vec3.FORWARD, Vec3(0.2f, 0.95f, -0.15f), Vec3(-0.6f, -0.8f, -0.12f))
        for (heading in directions) {
            val dir = heading.normalizedOr(Vec3.FORWARD)
            assertEquals("No gap or jump at release", held, frame(heldTime, direction = dir))
            val first = frame(heldTime, elapsed = 0.01f, direction = dir)
            assertEquals(held.keys, first.keys)
            for ((id, grain) in held) {
                val next = first.getValue(id)
                val step = next.center - grain.center
                assertTrue(step.dot(dir) > 0.001f && step.lengthSquared() < 0.0004f)
                assertEquals(grain.color, next.color)
            }
            val mid = frame(heldTime, elapsed = 0.25f, direction = dir)
            assertEquals(held.keys, mid.keys)
            val distances = mid.values.map { it.center.dot(dir) }
            assertTrue("Pour should develop a length of its own", distances.max() - distances.min() > 0.20f)
            for (ms in 120..550 step 10) {
                val visible = frame(heldTime, elapsed = ms / 1000f, direction = dir)
                assertTrue("A grain returned to the original hand at $ms ms",
                    visible.values.all { it.center.distanceTo(Vec3.ZERO) - it.radius - it.tail > 0.05f })
            }
            assertTrue(frame(heldTime, elapsed = PourFrame.DURATION_SECONDS, direction = dir).isEmpty())
        }
    }
}

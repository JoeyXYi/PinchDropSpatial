package com.pinchdrop.spatial

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneRevealTargetsTest {
    @Test
    fun `scene targets and model share the right down forward transform`() {
        val pose = SceneModelPose.at(frame(1f))
        val point = pose.point(Vec3(2f, 1f, 3f), ::Vec3)
        assertEquals(4.58f, point.x, 0.00001f)
        assertEquals(0.14f, point.y, 0.00001f)
        assertEquals(0.72f, point.z, 0.00001f)
    }

    @Test
    fun `depth wave arrives near surfaces first and fades into the native scene`() {
        val targets = SceneRevealTargets.read(ByteArrayInputStream(sampleAsset()))
        assertEquals(16, targets.size)

        fun colorsAt(progress: Float): Set<Int> {
            val release = frame(progress)
            val colors = mutableSetOf<Int>()
            targets.forEachSpark(release, SceneModelPose.at(release), null) { x, y, z, rgb, alpha, radius ->
                assertTrue(Vec3(x, y, z).isFinite())
                assertTrue(alpha in 0f..1f && radius > 0f)
                colors.add(rgb)
            }
            return colors
        }

        assertEquals(setOf(NEAR), colorsAt(0.17f))
        assertEquals(setOf(FAR), colorsAt(0.74f))
        assertTrue(colorsAt(1f).isEmpty())
    }

    @Test
    fun `all shipped depth waves clear the release point without later grains reappearing there`() {
        val scenes = listOf(File("src/main/assets/scenes"), File("app/src/main/assets/scenes")).first { it.isDirectory }
        val head = HeadPose(Vec3(0f, 1.65f, 0f), Vec3.FORWARD, Vec3.UP)
        val issues = mutableListOf<String>()
        for (id in listOf("00-autumn", "02-waterfall", "10-snow", "11-lake")) {
            val targets = File(scenes, "$id/reveal.pdr").inputStream().use { SceneRevealTargets.read(it) }
            val simulation = PickupSimulation(PhotoPixels(1, 1, intArrayOf(-1)))
            simulation.showPreview(1.0, head)
            var firstIntrusion: Int? = null
            var lastIntrusion: Int? = null
            var visibleOutsideBy350ms = false
            var largestWave = 0
            for (millis in 120..1900 step 10) {
                simulation.update(1.0 + millis / 1000.0, null, head)
                val release = checkNotNull(simulation.reveal)
                var outgoing = 0
                targets.forEachSpark(release, SceneModelPose.at(release), head) { x, y, z, _, alpha, radius ->
                    if (alpha >= 0.035f) {
                        val distance = Vec3(x, y, z).distanceTo(release.center)
                        // The outer hexagon in SparkBillboards is the largest rendered footprint.
                        val haloExtent = radius * sqrt(sqrt(alpha)) * 1.28f * 1.56f
                        if (distance - haloExtent < 0.05f) {
                            if (firstIntrusion == null) firstIntrusion = millis
                            lastIntrusion = millis
                        } else {
                            if (millis <= 350) visibleOutsideBy350ms = true
                            if (distance > 0.12f) outgoing++
                        }
                    }
                }
                largestWave = maxOf(largestWave, outgoing)
            }
            if (firstIntrusion != null) issues.add("$id has particles within 5 cm at +$firstIntrusion..${lastIntrusion}ms")
            if (!visibleOutsideBy350ms) issues.add("$id has no visible outgoing wave by +350ms")
            if (largestWave < targets.size / 3) issues.add("$id carries only $largestWave of ${targets.size} points past 12 cm")
        }
        assertTrue(issues.joinToString("\n"), issues.isEmpty())
    }

    @Test
    fun `malformed target data does not enter the renderer`() {
        val invalid = sampleAsset().apply { this[0] = 'X'.code.toByte() }
        assertThrows(IllegalArgumentException::class.java) {
            SceneRevealTargets.read(ByteArrayInputStream(invalid))
        }
    }

    private fun frame(progress: Float) = RevealFrame(
        center = Vec3(1f, 1f, -0.5f),
        destination = Vec3(2f, 1f, -1f),
        right = Vec3(0f, 0f, 1f),
        up = Vec3.UP,
        forward = Vec3.RIGHT,
        progress = progress,
    )

    private fun sampleAsset(): ByteArray = ByteBuffer.allocate(8 + 16 * 16)
        .order(ByteOrder.LITTLE_ENDIAN)
        .apply {
            put(byteArrayOf(80, 68, 82, 49)) // PDR1
            putInt(16)
            repeat(16) { index ->
                putFloat(index * 0.05f)
                putFloat(0.2f)
                putFloat(if (index < 8) 2f else 8f)
                putInt(if (index < 8) NEAR else FAR)
            }
        }.array()

    private companion object {
        const val NEAR = 0xFFE39A
        const val FAR = 0xA8DCFF
    }
}

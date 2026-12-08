package com.pinchdrop.spatial

import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.ln1p
import kotlin.math.sqrt

/** Maps particle targets from the source camera's right, down and forward axes into the scene. */
internal data class SceneModelPose(
    val origin: Vec3,
    val right: Vec3,
    val down: Vec3,
    val forward: Vec3,
    val scale: Float,
) {
    inline fun <T> point(source: Vec3, result: (Float, Float, Float) -> T): T = result(
        origin.x + (right.x * source.x + down.x * source.y + forward.x * source.z) * scale,
        origin.y + (right.y * source.x + down.y * source.y + forward.y * source.z) * scale,
        origin.z + (right.z * source.x + down.z * source.y + forward.z * source.z) * scale,
    )

    companion object {
        const val SCALE = 0.86f
        private const val EXPANSION_END = 0.46f

        fun at(reveal: RevealFrame): SceneModelPose {
            val expansion = (reveal.progress / EXPANSION_END).coerceAtMost(1f)
            val expanding = reveal.copy(progress = expansion)
            return SceneModelPose(
                expanding.modelPosition, expanding.right, -expanding.up, expanding.forward,
                SCALE * (0.027f + 0.973f * expanding.scaleProgress),
            )
        }
    }
}

/** A small depth-stratified sample extracted from the same model as the native Gaussian scene. */
internal class SceneRevealTargets private constructor(private val targets: List<Target>) {
    private data class Target(val point: Vec3, val rgb: Int, val depth: Float, val grain: Float)

    val size: Int get() = targets.size

    fun forEachSpark(reveal: RevealFrame, scene: SceneModelPose, head: HeadPose?, consumer: SparkConsumer) {
        if (reveal.progress <= 0f || reveal.progress >= 0.96f) return
        val eye = head?.position ?: reveal.center
        val seed = reveal.center
        for (target in targets) {
            // Depth staggers the light. All samples travel with the expanding scene from frame one.
            val launch = 0.19f * target.depth + 0.03f * target.grain
            val arrival = 0.44f + 0.29f * target.depth + 0.045f * target.grain
            if (reveal.progress <= launch || reveal.progress >= arrival + 0.20f) continue
            val light = smooth(launch, launch + 0.075f, reveal.progress) *
                (1f - smooth(arrival - 0.02f, arrival + 0.20f, reveal.progress))
            if (light < 0.035f) continue

            scene.point(target.point) { x, y, z ->
                val dx = x - eye.x
                val dy = y - eye.y
                val dz = z - eye.z
                val distance = sqrt(dx * dx + dy * dy + dz * dz).coerceIn(0.18f, 12f)
                // Retain a readable angular size as points settle several meters into the scene.
                val radius = (0.0015f + distance * 0.0015f) * (0.80f + target.grain * 0.48f)
                // Fade in once the entire glow has left the space occupied by the fingertips.
                val sx = x - seed.x
                val sy = y - seed.y
                val sz = z - seed.z
                val clear = RELEASE_CLEARANCE_METERS + radius * 2f
                val bright = clear + 0.035f
                val clearance = smooth(clear * clear, bright * bright, sx * sx + sy * sy + sz * sz)
                val alpha = light * clearance * 0.88f
                if (alpha >= 0.035f) consumer.accept(x, y, z, target.rgb, alpha, radius)
            }
        }
    }

    companion object {
        private const val MAGIC = 0x50445231 // PDR1
        private const val MAX_POINTS = 1_200
        private const val RELEASE_CLEARANCE_METERS = 0.05f

        fun read(stream: InputStream): SceneRevealTargets {
            val input = DataInputStream(stream)
            require(input.readInt() == MAGIC) { "Invalid scene reveal header" }
            val count = Integer.reverseBytes(input.readInt())
            require(count in 16..MAX_POINTS) { "Invalid scene reveal point count: $count" }
            val points = List(count) {
                fun float() = Float.fromBits(Integer.reverseBytes(input.readInt()))
                val sample = Vec3(float(), float(), float())
                val rgb = Integer.reverseBytes(input.readInt())
                require(sample.isFinite() && sample.z in 0.32f..28.001f &&
                    kotlin.math.abs(sample.x) <= sample.z * 1.601f &&
                    kotlin.math.abs(sample.y) <= sample.z * 1.601f && rgb in 0..0xFFFFFF) {
                    "Invalid scene reveal point"
                }
                sample to rgb
            }
            require(input.read() == -1) { "Unexpected data after scene reveal points" }

            val nearest = ln1p(points.minOf { it.first.z })
            val farthest = ln1p(points.maxOf { it.first.z })
            val range = (farthest - nearest).coerceAtLeast(0.01f)
            val targets = points.mapIndexed { index, (point, rgb) ->
                val grain = ((index * 0x7feb352d) ushr 16) / 65535f
                Target(point, rgb, ((ln1p(point.z) - nearest) / range).coerceIn(0f, 1f), grain)
            }
            return SceneRevealTargets(targets)
        }

        private fun smooth(start: Float, end: Float, value: Float): Float {
            val amount = ((value - start) / (end - start)).coerceIn(0f, 1f)
            return amount * amount * (3f - 2f * amount)
        }
    }
}

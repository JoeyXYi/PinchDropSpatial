package com.pinchdrop.spatial

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** A grain keeps its image sample and its phase as it travels from a held current into the pour. */
internal class PhotoFlow {
    private val random = Random(17)
    private val grains = List(COUNT) { index ->
        Grain(
            (index % COLUMNS + 0.15f + 0.70f * random.nextFloat()) / COLUMNS,
            (index / COLUMNS + 0.15f + 0.70f * random.nextFloat()) / ROWS,
            random.nextFloat() * 6.2831855f,
            2.9f + random.nextFloat() * 2.9f,
            0.012f + random.nextFloat() * 0.012f,
            0.0010f + random.nextFloat() * 0.0011f,
            0.63f + 0.89f * random.nextFloat(),
            // Relatively prime to COUNT, so early arrivals sample the whole image.
            (index * 47) % COUNT,
        )
    }
    private val colors = IntArray(COUNT)

    fun setPhoto(pixels: PhotoPixels) {
        fun linear(channel: Int): Int {
            val srgb = channel / 255f
            return (255f * (0.035f + 0.965f * srgb * srgb)).toInt()
        }
        for ((i, g) in grains.withIndex()) {
            val rgb = pixels.colorAt(g.u, g.v)
            colors[i] = linear(rgb shr 16 and 255) or (linear(rgb shr 8 and 255) shl 8) or
                (linear(rgb and 255) shl 16) or (255 shl 24)
        }
    }

    /** All coordinates are in metres relative to the current hand or the latched release position. */
    fun sample(flowSeconds: Float, gathered: Float, pourSeconds: Float, direction: Vec3, down: Vec3, emit: GrainConsumer) {
        val t = pourSeconds
        val spread = (t / 0.32f).coerceIn(0f, 1f)
        val fall = (0.58f * t) / (1f + 4f * t)
        val gravity = down - direction * down.dot(direction)
        for ((i, g) in grains.withIndex()) {
            val fraction = (gathered * COUNT - g.order).coerceIn(0f, 1f)
            val lifetime = 0.42f + 0.12f * (g.speed - 0.63f) / 0.89f
            val fade = ((lifetime - t) / 0.17f).coerceIn(0f, 1f)
            val r = g.radius * sqrt(fraction * fade)
            if (r <= 0f) continue

            // Two slender, interleaved currents with varying speeds keep flowing through the stream.
            val a = g.angle + g.rate * (flowSeconds + t)
            val s = sin(a)
            val c = cos(a)
            val lane = if (i % 2 == 0) 1f else -1f
            val x = g.orbit * c * (1f + spread * 0.6f)
            val y = (0.48f * g.orbit * s + lane * 0.0023f * c) * (1f + spread)
            val z = (s * c * lane * 0.010f + g.orbit * 0.24f * s)
            // All existing grains leave immediately. Different speeds lengthen the stream.
            val travel = (0.78f * t + 2.65f * t * t) * g.speed
            val sag = fall * (1.06f - g.speed * 0.22f)
            emit.accept(i, x + travel * direction.x + sag * gravity.x,
                y + travel * direction.y + sag * gravity.y, z + travel * direction.z + sag * gravity.z,
                r, 0.010f * spread * g.speed * fade, colors[i])
        }
    }

    private data class Grain(
        val u: Float, val v: Float, val angle: Float, val rate: Float,
        val orbit: Float, val radius: Float, val speed: Float, val order: Int,
    )

    companion object {
        private const val COLUMNS = 13
        private const val ROWS = 11
        const val COUNT = COLUMNS * ROWS
    }
}

internal fun interface GrainConsumer {
    fun accept(index: Int, x: Float, y: Float, z: Float, radius: Float, tail: Float, color: Int)
}

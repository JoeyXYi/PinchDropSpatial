package com.pinchdrop.spatial

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class SparkVertexBufferTest {
    @Test
    fun `a smaller flight replaces every retired slot on each backing buffer`() {
        val vertices = IntArray(32)
        val buffers = List(2) { ByteBuffer.allocateDirect(vertices.size * Int.SIZE_BYTES) }
        for ((frame, activeWords) in listOf(32, 32, 4, 4, 0, 0).withIndex()) {
            // Consecutive submissions may map different buffers, each with its own older contents.
            val buffer = buffers[frame % buffers.size]
            for (word in 0 until activeWords) vertices[word] = frame * 100 + word + 1
            val expected = IntArray(vertices.size) { if (it < activeWords) vertices[it] else 0 }
            writeSparkVertices(vertices, activeWords, buffer)
            val received = IntArray(vertices.size)
            buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(received)
            assertArrayEquals("frame $frame", expected, received)
        }
    }
}

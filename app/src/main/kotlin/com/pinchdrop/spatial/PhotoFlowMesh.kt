package com.pinchdrop.spatial

import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.math.Vector3
import java.nio.ByteOrder

/** A small independent vertex stream; the native transform follows the hand on every observation. */
internal class PhotoFlowMesh {
    private val flow = PhotoFlow()
    private val words = IntArray(PhotoFlow.COUNT * 6 * 4)
    val resource: MeshResource = RawMeshDescriptorBuilder().use { builder ->
        builder.streamLayout(RawMeshStreamLayout(bufferSlot = 0, stride = 16))
            .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3))
            .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4,
                isNormalized = true, recordByteOffset = 12))
            .vertexCount(PhotoFlow.COUNT * 6).indexCount(PhotoFlow.COUNT * 24)
            .addSubMesh(0, PhotoFlow.COUNT * 24, 0, "Flowing photo")
            .boundingBox(BoundingBox(Vector3.ZERO, Vector3(4f, 4f, 4f))).isDynamic(true)
            .build().use { descriptor ->
                RawMesh.create(descriptor).use { raw ->
                    check(raw.populateVertexBuffer(0) {
                        it.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(words)
                        true
                    })
                    check(raw.populateIndicesBuffer {
                        val indices = it.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        for (i in 0 until PhotoFlow.COUNT) {
                            val base = i * 6
                            for (side in 0 until 4) {
                                val edge = (base + 1 + side).toShort()
                                val next = (base + 1 + (side + 1) % 4).toShort()
                                indices.put(base.toShort()).put(edge).put(next)
                                indices.put((base + 5).toShort()).put(next).put(edge)
                            }
                        }
                        true
                    })
                    MeshResource.createWithRawMesh(raw, "PinchDrop held and poured photo")
                }
            }
    }

    fun setPhoto(pixels: PhotoPixels) = flow.setPhoto(pixels)

    fun update(time: Float, gathered: Float, elapsed: Float, direction: Vec3, down: Vec3): Boolean {
        // Write every slot so a recycled native buffer cannot bring back a departed grain.
        words.fill(0)
        flow.sample(time, gathered, elapsed, direction, down) { i, x, y, z, r, tail, rgba ->
            val base = i * 6
            vertex(base, x, y, z + r, rgba)
            vertex(base + 1, x + r, y, z, rgba)
            vertex(base + 2, x, y + r, z, rgba)
            vertex(base + 3, x - r, y, z, rgba)
            vertex(base + 4, x, y - r, z, rgba)
            vertex(base + 5, x - direction.x * tail, y - direction.y * tail, z - r - direction.z * tail, rgba)
        }
        return resource.updateRawMeshVertexBuffer(0) {
            it.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(words)
            true
        }
    }

    private fun vertex(i: Int, x: Float, y: Float, z: Float, rgba: Int) {
        val offset = i * 4
        words[offset] = x.toRawBits()
        words[offset + 1] = y.toRawBits()
        words[offset + 2] = z.toRawBits()
        words[offset + 3] = rgba
    }
}

package com.pinchdrop.spatial

import android.os.SystemClock
import android.util.Log
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** All allocated slots are indexed for both draws, including on a newly mapped SDK buffer. */
internal fun writeSparkVertices(vertices: IntArray, activeWords: Int, buffer: ByteBuffer) {
    vertices.fill(0, activeWords)
    buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(vertices)
}

/** Draws photo-colored sparks as small, layered billboards using one dynamic mesh. */
internal class SparkBillboards private constructor(
    parent: Entity,
    private val mesh: MeshResource,
    private val materials: Array<Material>,
    private val verifyRetiredSlots: Boolean,
) : Closeable {
    private val entity = Entity().apply {
        enabled = false
        components.set(ModelComponent(mesh, materials))
        parent.addChild(this)
    }
    // A record contains three float32 position bit patterns followed by four tightly packed RGBA bytes.
    private val vertexWords = IntArray(SPARK_CAPACITY * WORDS_PER_SPARK)
    // A single in-flight buffer keeps IPC off the frame thread without building a stale queue.
    private val uploader = Executors.newSingleThreadExecutor { Thread(it, "PinchDrop particle upload") }
    private val frames = SparkFrameGate()
    private var upload: Future<Upload>? = null
    private var visibleSparkCount = 0
    private var nextUploadAtNanos = 0L
    private var isVisible = false
    private var firstUpload = true
    private var firstSceneUpload = true
    private var previousRevealProgress = -1f
    private var failed = false
    private var peakSparks = 0
    private var skippedBusy = 0
    private val snapshotTimes = UpdateTimes()
    private val buildTimes = UpdateTimes()
    private val submitTimes = UpdateTimes()
    private val updateTimes = UpdateTimes()
    private var emptyBuilds = 0
    private var staleBuilds = 0

    val available: Boolean get() = !failed
    val hasPendingUpload: Boolean get() = upload != null

    fun draw(
        simulation: PickupSimulation,
        head: HeadPose?,
        reveal: RevealFrame?,
        scene: SceneModelPose?,
        targets: SceneRevealTargets?,
    ): Int {
        if (frames.observe(simulation.sparkRevision)) hidePreviousFrames()
        val progress = reveal?.progress ?: -1f
        if (progress < previousRevealProgress || progress < 0f) firstSceneUpload = true
        previousRevealProgress = progress
        val collecting = simulation.status == PickupStatus.COLLECTING
        val revealing = reveal != null && reveal.progress < 0.96f
        val active = collecting || revealing
        if (upload?.isDone == true) finishUpload(active)
        if (!active || failed) {
            setVisible(false)
            if (upload == null) logUpdateTimings()
            nextUploadAtNanos = 0L
            return 0
        }
        val beganAt = SystemClock.elapsedRealtimeNanos()
        if (upload != null) {
            if (beganAt >= nextUploadAtNanos) skippedBusy++
            return visibleSparkCount
        }
        if (beganAt < nextUploadAtNanos) return visibleSparkCount
        val snapshot = simulation.snapshotSparks()
        val generation = frames.generation
        val snapshotNanos = SystemClock.elapsedRealtimeNanos() - beganAt
        nextUploadAtNanos = beganAt + UPDATE_INTERVAL_NANOS
        if (snapshot == null && (reveal == null || scene == null || targets == null)) {
            setVisible(false)
            return 0
        }
        // Everything below the handoff is immutable except for the worker-owned mesh buffer.
        upload = uploader.submit<Upload> {
            buildAndUpload(snapshot, head, reveal, scene, targets, generation, snapshotNanos)
        }
        return visibleSparkCount
    }

    private fun buildAndUpload(
        snapshot: SparkSnapshot?,
        head: HeadPose?,
        reveal: RevealFrame?,
        scene: SceneModelPose?,
        targets: SceneRevealTargets?,
        generation: Long,
        snapshotNanos: Long,
    ): Upload {
        val buildBeganAt = SystemClock.elapsedRealtimeNanos()
        if (!frames.accepts(generation)) return Upload(generation, 0, 0, snapshotNanos, 0, 0, null)
        val right = head?.right ?: Vec3.RIGHT
        val up = head?.up ?: Vec3.UP
        var count = 0
        val submitSpark = SparkConsumer { x, y, z, rgb, alpha, radius ->
            if (count < SPARK_CAPACITY && alpha >= 0.035f && radius > 0f) {
                writeSpark(count * WORDS_PER_SPARK, x, y, z, rgb, alpha, radius, right, up)
                count++
            }
        }
        snapshot?.forEachSpark(submitSpark)
        val countWithoutScene = count
        if (reveal != null && scene != null && targets != null) {
            targets.forEachSpark(reveal, scene, head, submitSpark)
        }

        val buildNanos = SystemClock.elapsedRealtimeNanos() - buildBeganAt
        if (count == 0 || !frames.accepts(generation)) {
            return Upload(generation, count, count - countWithoutScene, snapshotNanos, buildNanos, 0, null)
        }
        val submitBeganAt = SystemClock.elapsedRealtimeNanos()
        val accepted = try {
            writeMeshBuffer(count)
        } catch (error: Exception) {
            val submitNanos = SystemClock.elapsedRealtimeNanos() - submitBeganAt
            return Upload(generation, count, count - countWithoutScene, snapshotNanos, buildNanos, submitNanos, false, error)
        }
        val submitNanos = SystemClock.elapsedRealtimeNanos() - submitBeganAt
        return Upload(generation, count, count - countWithoutScene, snapshotNanos, buildNanos, submitNanos, accepted)
    }

    private fun writeMeshBuffer(count: Int): Boolean {
        // The SDK supplies the target storage for each callback. Publish all indexed slots.
        return mesh.updateRawMeshVertexBuffer(0) { buffer ->
            writeSparkVertices(vertexWords, count * WORDS_PER_SPARK, buffer)
            if (BuildConfig.DEBUG && verifyRetiredSlots) {
                val words = buffer.asIntBuffer()
                var bright = 0
                for (slot in count until SPARK_CAPACITY) {
                    val haloAlpha = slot * WORDS_PER_SPARK + 3
                    val coreAlpha = haloAlpha + VERTICES_PER_DISK * WORDS_PER_VERTEX
                    if ((words.get(haloAlpha) or words.get(coreAlpha)) ushr 24 != 0) bright++
                }
                Log.i(RENDER_TAG, "RAW_TAIL_VERIFIED current=$count retired=${SPARK_CAPACITY - count} bright=$bright")
            }
            true
        }
    }

    private fun finishUpload(showEntity: Boolean) {
        val pending = upload ?: return
        upload = null
        val result = try {
            pending.get()
        } catch (error: Exception) {
            Log.e(RENDER_TAG, "SPARK_MESH_UPDATE_FAILED; falling back to the native scene", error)
            failed = true
            return
        }
        val current = frames.accepts(result.generation)
        snapshotTimes.add(result.snapshotNanos)
        buildTimes.add(result.buildNanos)
        if (!current) staleBuilds++
        if (result.accepted == null) {
            if (current && result.count == 0) {
                emptyBuilds++
                if (showEntity) setVisible(false)
            }
            return
        }
        submitTimes.add(result.submitNanos)
        updateTimes.add(result.snapshotNanos + result.buildNanos + result.submitNanos)
        if (!result.accepted) {
            if (current) {
                Log.e(RENDER_TAG, "SPARK_MESH_UPDATE_REJECTED; falling back to the native scene", result.error)
                failed = true
            }
            return
        }
        if (current && firstUpload) {
            Log.i(RENDER_TAG, "SPARK_MESH_UPDATED count=${result.count}")
            firstUpload = false
        }
        if (current && firstSceneUpload && result.sceneCount > 0) {
            Log.i(RENDER_TAG, "SCENE_TARGETS_VISIBLE count=${result.sceneCount}")
            firstSceneUpload = false
        }
        peakSparks = maxOf(peakSparks, result.count)
        if (current && showEntity) {
            visibleSparkCount = result.count
            setVisible(true)
        }
    }

    private fun logUpdateTimings() {
        if (snapshotTimes.count == 0) return
        Log.i(
            RENDER_TAG,
            "SPARK_CPU_UPDATES count=${updateTimes.count} peakSparks=$peakSparks " +
                "meanMicros=${updateTimes.mean} maxMicros=${updateTimes.max} " +
                "p50Micros=${updateTimes.percentile(50)} p95Micros=${updateTimes.percentile(95)} " +
                "slow90Hz=${updateTimes.slow90Hz} ${snapshotTimes.summary("mainSnapshot")} " +
                "${buildTimes.summary("workerBuild")} ${submitTimes.summary("workerSubmit")} " +
                "emptyBuilds=$emptyBuilds staleBuilds=$staleBuilds skippedBusy=$skippedBusy",
        )
        peakSparks = 0
        skippedBusy = 0
        emptyBuilds = 0
        staleBuilds = 0
        snapshotTimes.reset()
        buildTimes.reset()
        submitTimes.reset()
        updateTimes.reset()
    }

    private fun writeSpark(
        offset: Int, x: Float, y: Float, z: Float, rgb: Int, alpha: Float, radius: Float, right: Vec3, up: Vec3,
    ) {
        val red = (rgb ushr 16) and 255
        val green = (rgb ushr 8) and 255
        val blue = rgb and 255
        val luma = softLight[red] * 0.2126f + softLight[green] * 0.7152f + softLight[blue] * 0.0722f
        // Upstream Glow.metal uses a low neutral floor, 22% luma and a power of 1.62 for its mist.
        val mistR = 0.13f + 0.77f * (0.78f * softLight[red] + 0.22f * luma)
        val mistG = 0.14f + 0.77f * (0.78f * softLight[green] + 0.22f * luma)
        val mistB = 0.12f + 0.77f * (0.78f * softLight[blue] + 0.22f * luma)
        val halo = packLinearRgb(mistR, mistG, mistB)
        // The small bright center carries the contrast of the original photograph through the glow.
        val core = packLinearRgb(
            mistR * 0.52f + photoLight[red] * 0.48f,
            mistG * 0.52f + photoLight[green] * 0.48f,
            mistB * 0.52f + photoLight[blue] * 0.48f,
        )
        // Share the fade between area and opacity, retaining low-alpha subpixel sparks.
        val coverage = sqrt(alpha.coerceIn(0f, 1f))
        val extent = radius * sqrt(coverage) * 1.28f
        val centerAlpha = (coverage * 255f).roundToInt() shl 24
        val coreRimAlpha = (coverage * 0.12f * 255f).roundToInt() shl 24
        var cursor = offset
        for (layer in 0 until LAYER_COUNT) {
            val isHalo = layer == 0
            val color = if (isHalo) halo else core
            val rimColor = if (isHalo) color else color or coreRimAlpha
            val layerExtent = extent * if (isHalo) 1.56f else 0.72f
            putVertex(cursor, x, y, z, color or centerAlpha)
            cursor += WORDS_PER_VERTEX
            for (side in 0 until SIDES) {
                val h = hexX[side] * layerExtent
                val v = hexY[side] * layerExtent
                putVertex(cursor, x + right.x * h + up.x * v, y + right.y * h + up.y * v,
                    z + right.z * h + up.z * v, rimColor)
                cursor += WORDS_PER_VERTEX
            }
        }
    }

    private fun putVertex(offset: Int, x: Float, y: Float, z: Float, rgba: Int) {
        vertexWords[offset] = x.toRawBits()
        vertexWords[offset + 1] = y.toRawBits()
        vertexWords[offset + 2] = z.toRawBits()
        vertexWords[offset + 3] = rgba
    }

    private fun setVisible(visible: Boolean) {
        if (!visible) visibleSparkCount = 0
        if (visible == isVisible) return
        entity.enabled = visible
        isVisible = visible
    }

    fun discardPendingFrames() {
        frames.invalidate()
        hidePreviousFrames()
        firstSceneUpload = true
        previousRevealProgress = -1f
    }

    private fun hidePreviousFrames() {
        setVisible(false)
        nextUploadAtNanos = 0L
    }

    override fun close() {
        frames.close()
        hidePreviousFrames()
        try {
            if (entity.valid) entity.destroy()
        } finally {
            uploader.execute {
                finishUpload(showEntity = false)
                logUpdateTimings()
                for (resource in materials.asList() + mesh) {
                    runCatching { resource.close() }.onFailure {
                        Log.w(RENDER_TAG, "SPARK_RESOURCE_CLOSE_FAILED", it)
                    }
                }
            }
            uploader.shutdown()
        }
    }

    private data class Upload(
        val generation: Long,
        val count: Int,
        val sceneCount: Int,
        val snapshotNanos: Long,
        val buildNanos: Long,
        val submitNanos: Long,
        val accepted: Boolean?,
        val error: Exception? = null,
    )

    private class UpdateTimes {
        private val buckets = IntArray(512)
        private var sumMicros = 0L
        var count = 0
            private set
        var max = 0L
            private set
        var slow90Hz = 0
            private set
        val mean: Long get() = sumMicros / maxOf(count, 1)

        fun add(nanos: Long) {
            val micros = nanos / 1_000
            sumMicros += micros
            max = maxOf(max, micros)
            if (micros > 11_111) slow90Hz++
            buckets[(micros / 250).coerceAtMost(buckets.lastIndex.toLong()).toInt()]++
            count++
        }

        fun percentile(percent: Int): Long {
            if (count == 0) return 0
            val rank = (count * percent.toLong() + 99) / 100
            var seen = 0
            for (index in buckets.indices) {
                seen += buckets[index]
                if (seen >= rank) return if (index == buckets.lastIndex) max else minOf(max, (index + 1) * 250L)
            }
            return max
        }

        fun summary(prefix: String) = "${prefix}Count=$count ${prefix}MeanMicros=$mean " +
            "${prefix}P50Micros=${percentile(50)} ${prefix}P95Micros=${percentile(95)} " +
            "${prefix}MaxMicros=$max ${prefix}Slow90Hz=$slow90Hz"

        fun reset() {
            buckets.fill(0)
            count = 0
            sumMicros = 0L
            max = 0L
            slow90Hz = 0
        }
    }

    companion object {
        private const val SPARK_CAPACITY = 2_560
        private const val LAYER_COUNT = 2
        private const val SIDES = 6
        private const val VERTICES_PER_DISK = SIDES + 1
        private const val VERTICES_PER_SPARK = LAYER_COUNT * VERTICES_PER_DISK
        private const val WORDS_PER_VERTEX = 4
        private const val WORDS_PER_SPARK = VERTICES_PER_SPARK * WORDS_PER_VERTEX
        private const val STRIDE = WORDS_PER_VERTEX * Int.SIZE_BYTES
        private const val INDICES_PER_LAYER = SPARK_CAPACITY * SIDES * 3
        private const val UPDATE_INTERVAL_NANOS = 21_000_000L

        private val hexX = floatArrayOf(1f, 0.5f, -0.5f, -1f, -0.5f, 0.5f)
        private val hexY = floatArrayOf(0f, 0.8660254f, 0.8660254f, 0f, -0.8660254f, -0.8660254f)
        private val softLight = FloatArray(256) { (it / 255.0).pow(1.62).toFloat() }
        private val photoLight = FloatArray(256) {
            val srgb = it / 255.0
            val contrast = ((srgb - 0.5) * 1.15 + 0.53).coerceIn(0.0, 1.0)
            (contrast.pow(2.2) * 1.20 + srgb * 0.035).coerceAtMost(1.0).toFloat()
        }

        // The SDK consumes normalized linear RGB; LITTLE_ENDIAN stores the red byte first on ARM64.
        private fun packLinearRgb(red: Float, green: Float, blue: Float): Int =
            (red * 255f).roundToInt() or ((green * 255f).roundToInt() shl 8) or ((blue * 255f).roundToInt() shl 16)

        suspend fun prepare(parent: Entity, verifyRetiredSlots: Boolean = false): SparkBillboards {
            val beganAt = SystemClock.elapsedRealtime()
            var mesh: MeshResource? = null
            val materials = ArrayList<Material>(LAYER_COUNT)
            try {
                withContext(Dispatchers.IO) {
                    mesh = createMesh()
                    repeat(LAYER_COUNT) { layer ->
                        val material = UnlitMaterial.create(BlendingMode.TRANSPARENT)
                        materials.add(material)
                        material.setBaseColor(Color4.fromSRGBHex("#FFFFFF"))
                        material.setOpacity(if (layer == 0) 0.28f else 0.94f)
                        material.setApplyToneMapping(false)
                        material.setCullingMode(MaterialCullingMode.NONE)
                        material.setDepthWrite(false)
                    }
                }
                return SparkBillboards(parent, checkNotNull(mesh), materials.toTypedArray(), verifyRetiredSlots).also {
                    mesh = null
                    materials.clear()
                    Log.i(RENDER_TAG, "SPARK_MESH_PREPARED millis=${SystemClock.elapsedRealtime() - beganAt}")
                }
            } finally {
                materials.forEach { it.close() }
                mesh?.close()
            }
        }

        private fun createMesh(): MeshResource = RawMeshDescriptorBuilder().use { builder ->
            builder.streamLayout(RawMeshStreamLayout(bufferSlot = 0, stride = STRIDE))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3))
                .streamAttribute(RawMeshStreamAttribute(
                    MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4,
                    isNormalized = true, recordByteOffset = 3 * Float.SIZE_BYTES,
                ))
                .vertexCount(SPARK_CAPACITY * VERTICES_PER_SPARK)
                .indexCount(LAYER_COUNT * INDICES_PER_LAYER)
                .apply {
                    addSubMesh(0, INDICES_PER_LAYER, 0, "Photo halo")
                    addSubMesh(INDICES_PER_LAYER, INDICES_PER_LAYER, 1, "Photo core")
                }
                // Hand and phone can move through the entire active room after the mesh is created.
                .boundingBox(BoundingBox(Vector3(0f, 1f, 0f), Vector3(16f, 8f, 16f)))
                .isDynamic(true)
                .build().use { descriptor ->
                    RawMesh.create(descriptor).use { raw ->
                        check(raw.populateVertexBuffer(0) { buffer ->
                            val words = buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                            repeat(SPARK_CAPACITY * WORDS_PER_SPARK) { words.put(0) }
                            true
                        })
                        check(raw.populateIndicesBuffer { buffer ->
                            val indices = buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            for (layer in 0 until LAYER_COUNT) {
                                for (slot in 0 until SPARK_CAPACITY) {
                                    val center = slot * VERTICES_PER_SPARK + layer * VERTICES_PER_DISK
                                    for (side in 0 until SIDES) {
                                        indices.put(center.toShort())
                                        indices.put((center + 1 + side).toShort())
                                        indices.put((center + 1 + (side + 1) % SIDES).toShort())
                                    }
                                }
                            }
                            true
                        })
                        MeshResource.createWithRawMesh(raw, "PinchDrop spark billboards")
                    }
                }
        }
    }
}

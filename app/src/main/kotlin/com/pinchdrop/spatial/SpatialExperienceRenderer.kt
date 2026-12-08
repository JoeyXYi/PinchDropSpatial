package com.pinchdrop.spatial

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.OpacityControllerComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import kotlin.math.sqrt

internal const val RENDER_TAG = "PinchDropRender"

/** Owns a single native Stage scene and its renderer resources. Call on the Stage's main thread. */
class SpatialExperienceRenderer(
    context: Context,
    private val stageRoot: Entity,
    splatPerformanceMode: Boolean,
) : Closeable {
    private val appContext = context.applicationContext
    private val sceneEntity = child(stageRoot)
    private val sceneTransform = sceneEntity.transform()
    private val sceneOpacity = OpacityControllerComponent(0f)
    // Use the same native path and full cloud during the fade and steady viewing.
    private val sceneComponent = GaussianSplattingComponent().apply { enablePerformanceMode = splatPerformanceMode }
    private val cardEntity = child(stageRoot)
    private val carriedEntity = child(stageRoot)
    private val frameEntity = child(stageRoot)
    private val cardTransform = cardEntity.transform()
    private val carriedTransform = carriedEntity.transform()
    private val frameTransform = frameEntity.transform()
    private val cardMesh = createCardMesh()
    private val carriedMesh = PhotoFlowMesh()
    private val frameMesh = createBracketMesh()
    private val cardMaterial = visualMaterial().apply { setDepthWrite(false) }
    private val carriedMaterial = visualMaterial().apply { setDepthWrite(false) }
    private val frameMaterial = visualMaterial().apply {
        setBaseColor(Color4.fromSRGBHex("#A4FFE5"))
        setDepthWrite(false)
    }
    private val corners = List(4) {
        child(frameEntity).apply {
            enabled = true
            components.set(ModelComponent(frameMesh, frameMaterial))
        }.transform()
    }

    private var sceneTargets: SceneRevealTargets? = null
    private var sceneResource: GaussianSplattingResource? = null
    private var photoTexture: TextureResource? = null
    private var sparks: SparkBillboards? = null
    private var previousPhoto: PhotoPose? = null
    private var previousReveal: RevealFrame? = null
    private var currentStatus: PickupStatus? = null
    private var peelStartedAtNanos = 0L
    private var cardOpacity = 1f
    private var previousCarry: CarriedPhoto? = null
    private var previousPour: PourFrame? = null
    private var sceneRequest = 0
    private var photoRequest = 0
    private var closed = false
    private var frameVisible = false
    private var photoVisible = false
    private var appliedSceneOpacity = 0f

    val hasPendingFinalUpload: Boolean get() = sparks?.hasPendingUpload == true

    init {
        sceneEntity.components.set(sceneOpacity)
        sceneEntity.components.set(sceneComponent)
        val scale = SceneModelPose.SCALE
        sceneTransform.setScaleVector(Vector3(scale, scale, scale))
        cardEntity.components.set(ModelComponent(cardMesh, cardMaterial))
        carriedEntity.components.set(ModelComponent(carriedMesh.resource, carriedMaterial))
    }

    suspend fun loadScene(modelAssetPath: String) {
        check(!closed)
        updateCarriedPhoto(null, null)
        sparks?.discardPendingFrames()
        val request = ++sceneRequest
        val beganAt = SystemClock.elapsedRealtime()
        var pending: GaussianSplattingResource? = null
        try {
            val targets = withContext(Dispatchers.IO) {
                val targets = loadSceneTargets(modelAssetPath)
                pending = GaussianSplattingResource(modelAssetPath, LoadType.FROM_ASSETS)
                targets
            }
            if (closed || request != sceneRequest) return
            setSceneOpacity(0f)
            sceneEntity.enabled = false
            val previous = sceneResource
            val resource = checkNotNull(pending)
            sceneComponent.gaussianSplattingResource = resource
            sceneResource = resource
            pending = null
            previous?.close()
            sceneTargets = targets
            previousReveal = null
            Log.i(
                RENDER_TAG,
                "NATIVE_MODEL_PREPARED path=$modelAssetPath points=${targets?.size ?: 0} " +
                    "millis=${SystemClock.elapsedRealtime() - beganAt}",
            )
        } finally {
            pending?.close()
        }
    }

    private fun loadSceneTargets(modelAssetPath: String): SceneRevealTargets? {
        val targetPath = modelAssetPath.substringBeforeLast('/', missingDelimiterValue = "")
            .let { if (it.isEmpty()) "reveal.pdr" else "$it/reveal.pdr" }
        return try {
            appContext.assets.open(targetPath).buffered().use(SceneRevealTargets::read)
        } catch (error: IOException) {
            Log.w(RENDER_TAG, "SCENE_TARGETS_UNAVAILABLE path=$targetPath", error)
            null
        } catch (error: IllegalArgumentException) {
            Log.w(RENDER_TAG, "SCENE_TARGETS_INVALID path=$targetPath", error)
            null
        }
    }

    suspend fun loadPhoto(photoAssetPath: String): PhotoPixels {
        check(!closed)
        val request = ++photoRequest
        var pendingPhoto: TextureResource? = null
        try {
            val pixels = withContext(Dispatchers.IO) {
                val bitmap = decodePhoto(appContext, photoAssetPath)
                val pixels = try {
                    val sampled = bitmap.toPhotoPixels()
                    pendingPhoto = TextureResource(bitmap)
                    sampled
                } finally {
                    bitmap.recycle()
                }
                pixels
            }
            if (!closed && request == photoRequest) {
                val previous = photoTexture
                val texture = checkNotNull(pendingPhoto)
                cardMaterial.setBaseColorTexture(texture)
                carriedMesh.setPhoto(pixels)
                photoTexture = texture
                pendingPhoto = null
                previous?.close()

                if (sparks == null) {
                    val prepared = try {
                        val movingReplay = BuildConfig.DEBUG && (appContext as? PinchDropApplication)?.debugMode?.movingPickup == true
                        SparkBillboards.prepare(stageRoot, verifyRetiredSlots = movingReplay)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.e(RENDER_TAG, "SPARK_MESH_UNAVAILABLE; falling back to the native scene", error)
                        null
                    }
                    if (closed || request != photoRequest) prepared?.close() else sparks = prepared
                }
            }
            return pixels
        } finally {
            pendingPhoto?.close()
        }
    }

    fun render(simulation: PickupSimulation, head: HeadPose?, showPhotoCard: Boolean = false) {
        if (closed) return
        updateCarriedPhoto(simulation.carriedPhoto, simulation.pouringPhoto)
        val reveal = simulation.reveal
        val sparkScene = reveal?.takeIf { it.progress < 0.96f }?.let(SceneModelPose::at)
        val sparkCount = sparks?.draw(simulation, head, reveal, sparkScene, sceneTargets) ?: 0
        updatePhone(simulation.photoPose, simulation.status, showPhotoCard, sparkCount)
        updateReveal(reveal)
    }

    // The same mesh owns the color in the hand and in the outgoing stream. Its local coordinates
    // change throughout the hold; its native transform follows every new hand observation.
    private fun updateCarriedPhoto(held: CarriedPhoto?, pour: PourFrame?) {
        val source = held ?: pour?.source
        val previous = previousCarry
        if (source == previous && pour == previousPour) return
        if (source == null) {
            carriedEntity.enabled = false
            previousCarry = null
            previousPour = null
            return
        }
        val normal = source.right.cross(source.up)
        if (previous == null || previous.right != source.right || previous.up != source.up) {
            carriedTransform.setQuaternion(basisRotation(source.right, source.up, normal))
        }
        if (previous?.center != source.center) carriedTransform.setPosition(source.center.asVector3())

        fun local(vector: Vec3) = Vec3(vector.dot(source.right), vector.dot(source.up), vector.dot(normal))
        val direction = pour?.let { local(it.direction) } ?: Vec3.ZERO
        val drawn = carriedMesh.update(source.flowSeconds, source.gathered, pour?.elapsedSeconds ?: 0f,
            direction, local(-Vec3.UP))
        if (drawn) {
            if (previous == null) carriedEntity.enabled = true
            previousCarry = source
            previousPour = pour
        } else {
            carriedEntity.enabled = false
            previousCarry = null
            previousPour = null
        }
    }

    private fun updatePhone(photo: PhotoPose?, status: PickupStatus, showPhotoCard: Boolean, sparkCount: Int) {
        val collecting = status == PickupStatus.COLLECTING || status == PickupStatus.OPEN_TO_REVEAL
        val showAlignment = photo != null && (status == PickupStatus.OPEN_HAND || status == PickupStatus.READY)

        if (photo != null && photo != previousPhoto) {
            val rotation = basisRotation(photo.right, photo.up, photo.normal)
            val center = photo.center
            cardTransform.setPosition(center.asVector3())
            cardTransform.setQuaternion(rotation)
            cardTransform.setScaleVector(Vector3(photo.widthMeters, photo.heightMeters, 1f))

            frameTransform.setPosition((center + photo.normal * 0.002f).asVector3())
            frameTransform.setQuaternion(rotation)
            val leg = (photo.widthMeters * 0.17f).coerceIn(0.008f, 0.022f)
            for ((index, corner) in corners.withIndex()) {
                val xSign = if (index % 2 == 0) -1f else 1f
                val ySign = if (index < 2) -1f else 1f
                corner.setPosition(Vector3(xSign * photo.widthMeters * 0.5f, ySign * photo.heightMeters * 0.5f, 0f))
                corner.setScaleVector(Vector3(-xSign * leg, -ySign * leg, 1f))
            }
        }

        if (showAlignment && currentStatus != status) {
            val tint = if (status == PickupStatus.READY) "#ACFFE6" else "#FFCC8A"
            frameMaterial.setBaseColor(Color4.fromSRGBHex(tint))
        }

        // Crossfade the virtual card as the painted particle sheet takes its place.
        val opacity = if (collecting && showPhotoCard) {
            val now = SystemClock.elapsedRealtimeNanos()
            if (sparkCount > 0 && peelStartedAtNanos == 0L) peelStartedAtNanos = now
            val progress = if (peelStartedAtNanos == 0L) 0f else {
                ((now - peelStartedAtNanos) / 190_000_000f).coerceIn(0f, 1f)
            }
            1f - progress * progress * (3f - 2f * progress)
        } else {
            peelStartedAtNanos = 0L
            1f
        }
        val cardVisible = photo != null && showPhotoCard && photoTexture != null &&
            (showAlignment || collecting) && opacity > 0f
        if (cardVisible && opacity != cardOpacity) {
            cardMaterial.setOpacity(opacity)
            cardOpacity = opacity
        }
        if (frameVisible != showAlignment) {
            frameEntity.enabled = showAlignment
            frameVisible = showAlignment
        }
        if (photoVisible != cardVisible) {
            cardEntity.enabled = cardVisible
            photoVisible = cardVisible
        }
        previousPhoto = photo
        currentStatus = status
    }

    private fun updateReveal(reveal: RevealFrame?) {
        val previous = previousReveal
        if (reveal == previous) return
        previousReveal = reveal
        if (reveal == null || sceneResource == null) {
            setSceneOpacity(0f)
            sceneEntity.enabled = false
            return
        }
        val fade = ((reveal.progress - SCENE_FADE_START) / (SCENE_FADE_END - SCENE_FADE_START)).coerceIn(0f, 1f)
        val opacity = fade * fade * (3f - 2f * fade)
        // A preview can restart while the previous cloud is still visible.
        if (opacity == 0f) setSceneOpacity(0f)
        // The sparks carry the motion. The complete cloud fades in at its viewing pose.
        if (previous?.destination != reveal.destination) {
            sceneTransform.setPosition(reveal.destination.asVector3())
        }
        if (previous == null || previous.right != reveal.right || previous.up != reveal.up ||
            previous.forward != reveal.forward) {
            sceneTransform.setQuaternion(basisRotation(reveal.right, -reveal.up, reveal.forward))
        }
        // Activate at the start of the reveal so the cloud can warm up before it becomes visible.
        if (previous == null) sceneEntity.enabled = true
        if (opacity > 0f) {
            if (appliedSceneOpacity == 0f) Log.i(RENDER_TAG, "GAUSSIAN_REVEAL_SHOW")
            setSceneOpacity(opacity)
        }
    }

    private fun setSceneOpacity(opacity: Float) {
        if (appliedSceneOpacity == opacity) return
        sceneOpacity.opacity = opacity
        appliedSceneOpacity = opacity
    }

    override fun close() {
        if (closed) return
        closed = true
        sparks?.close()
        if (frameEntity.valid) frameEntity.destroy()
        if (cardEntity.valid) cardEntity.destroy()
        if (carriedEntity.valid) carriedEntity.destroy()
        if (sceneEntity.valid) sceneEntity.destroy()
        sceneResource?.close()
        frameMaterial.close()
        cardMaterial.close()
        carriedMaterial.close()
        photoTexture?.close()
        frameMesh.close()
        cardMesh.close()
        carriedMesh.resource.close()
    }

    companion object {
        private const val SCENE_FADE_START = 0.34f
        private const val SCENE_FADE_END = 0.92f

        private fun decodePhoto(context: Context, path: String): Bitmap {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.assets.open(path).use { BitmapFactory.decodeStream(it, null, bounds) }
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize.coerceAtLeast(1) > 1_500) {
                    inSampleSize = inSampleSize.coerceAtLeast(1) * 2
                }
            }
            return context.assets.open(path).use { stream ->
                checkNotNull(BitmapFactory.decodeStream(stream, null, options)) { "Cannot decode photo asset: $path" }
            }
        }

        private fun Bitmap.toPhotoPixels(): PhotoPixels {
            val pixels = IntArray(width * height)
            getPixels(pixels, 0, width, 0, 0, width, height)
            return PhotoPixels(width, height, pixels)
        }
    }
}

private fun child(parent: Entity) = Entity().apply {
    enabled = false
    parent.addChild(this)
}

private fun Entity.transform() = checkNotNull(components[TransformComponent::class.java])

private fun Vec3.asVector3() = Vector3(x, y, z)

private fun visualMaterial(): UnlitMaterial = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
    setCullingMode(MaterialCullingMode.NONE)
    setApplyToneMapping(false)
}

private fun createCardMesh(): MeshResource {
    val positions = listOf(
        Vector3(-0.5f, -0.5f, 0f), Vector3(0.5f, -0.5f, 0f),
        Vector3(0.5f, 0.5f, 0f), Vector3(-0.5f, 0.5f, 0f),
    )
    // The SDK samples bitmap row 0 at v = 1, so the upright card maps its top vertices to v = 1.
    val uv = listOf(Vector2(0f, 0f), Vector2(1f, 0f), Vector2(1f, 1f), Vector2(0f, 1f))
    val model = MeshModel(positions, listOf(0, 1, 2, 0, 2, 3), uv0 = uv)
    return MeshResource.createWithMeshModel(model, name = "PinchDrop photo card")
}

private fun createBracketMesh(): MeshResource {
    val width = 0.14f
    val notch = 0.23f
    val positions = listOf(
        Vector3(0f, 0f, 0f), Vector3(1f, 0f, 0f), Vector3(1f, width, 0f),
        Vector3(notch, width, 0f), Vector3(width, notch, 0f), Vector3(width, 1f, 0f),
        Vector3(0f, 1f, 0f),
    )
    val model = MeshModel(positions, listOf(0, 1, 2, 0, 2, 3, 0, 3, 4, 0, 4, 5, 0, 5, 6))
    return MeshResource.createWithMeshModel(model, name = "PinchDrop alignment bracket")
}

/** Construct a quaternion from the three columns of an orthonormal rotation matrix. */
private fun basisRotation(x: Vec3, y: Vec3, z: Vec3): Quat {
    val trace = x.x + y.y + z.z
    return when {
        trace > 0f -> {
            val s = 2f * sqrt(trace + 1f)
            Quat((y.z - z.y) / s, (z.x - x.z) / s, (x.y - y.x) / s, s / 4f)
        }
        x.x > y.y && x.x > z.z -> {
            val s = 2f * sqrt(1f + x.x - y.y - z.z)
            Quat(s / 4f, (x.y + y.x) / s, (x.z + z.x) / s, (y.z - z.y) / s)
        }
        y.y > z.z -> {
            val s = 2f * sqrt(1f + y.y - x.x - z.z)
            Quat((x.y + y.x) / s, s / 4f, (y.z + z.y) / s, (z.x - x.z) / s)
        }
        else -> {
            val s = 2f * sqrt(1f + z.z - x.x - y.y)
            Quat((x.z + z.x) / s, (y.z + z.y) / s, s / 4f, (x.y - y.x) / s)
        }
    }
}

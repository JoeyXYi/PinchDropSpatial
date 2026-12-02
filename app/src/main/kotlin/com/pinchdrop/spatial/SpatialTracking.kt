package com.pinchdrop.spatial

import android.util.Log
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandPose
import com.pico.spatial.tracking.hand.HandTrackingData
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingData
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Keeps binder callbacks out of the renderer, and prevents stale joints looking like a release. */
internal class SpatialTracking {
    private val heads = HMDTrackingProvider()
    private val hands = HandTrackingProvider()
    private val latestHead = AtomicReference<Timed<HeadPose>?>(null)
    private val latestHands = AtomicReference<Timed<TrackedHands>?>(null)
    private val acceptingFrames = AtomicBoolean(false)
    private var headStarted = false
    private var handStarted = false

    private val headListener = DataProvider.DataListener<HMDTrackingData> { packet ->
        if (!acceptingFrames.get()) return@DataListener
        val pose = packet.hmdPose
        val rotation = pose?.rotation
        val position = pose?.position?.toSample()
        if (position != null && rotation != null && rotation.isFinite() && rotation.length() > 0.5f) {
            val forward = rotation.rotateVector(SDK_FORWARD).toSample()
            val up = rotation.rotateVector(Vector3.UP).toSample()
            latestHead.set(if (forward != null && up != null) Timed(HeadPose(position, forward, up)) else null)
        } else {
            latestHead.set(null)
        }
    }

    private val handListener = DataProvider.DataListener<HandTrackingData> { packet ->
        if (!acceptingFrames.get()) return@DataListener
        val observedAt = System.nanoTime() / 1_000_000_000.0
        latestHands.set(Timed(TrackedHands(packet.left.toSample(observedAt), packet.right.toSample(observedAt)), observedAt))
    }

    val handPermissionRequired: Boolean
        get() = runCatching { hands.supportState == DataProvider.SupportState.WITHOUT_PERMISSION }
            .getOrDefault(false)

    fun start() {
        acceptingFrames.set(true)
        if (!headStarted) headStarted = subscribe(heads, headListener, "head")
        if (!handStarted) handStarted = subscribe(hands, handListener, "hands")
    }

    fun retrySupportedPendingProviders() {
        if (readyToRetry(heads, headStarted)) {
            if (headStarted) unsubscribe(heads, headListener)
            latestHead.set(null)
            headStarted = subscribe(heads, headListener, "head retry")
        }
        if (readyToRetry(hands, handStarted)) {
            if (handStarted) unsubscribe(hands, handListener)
            latestHands.set(null)
            handStarted = subscribe(hands, handListener, "hands retry")
        }
    }

    fun stop() {
        acceptingFrames.set(false)
        if (headStarted) unsubscribe(heads, headListener)
        if (handStarted) unsubscribe(hands, handListener)
        headStarted = false
        handStarted = false
        latestHead.set(null)
        latestHands.set(null)
    }

    fun headAt(now: Double): HeadPose? = latestHead.get()?.recent(now, 0.35)

    fun handAt(now: Double, rightHand: Boolean): TrackedHand? {
        val sample = latestHands.get()?.recent(now, 0.12) ?: return null
        return if (rightHand) sample.right else sample.left
    }

    private fun <T> subscribe(provider: DataProvider<T>, listener: DataProvider.DataListener<T>, label: String): Boolean {
        return try {
            provider.addListener(listener)
            val result = provider.start()
            Log.i(LOG_TAG, "TRACKING $label start=$result support=${provider.supportState}")
            true
        } catch (error: RuntimeException) {
            unsubscribe(provider, listener)
            Log.w(LOG_TAG, "Tracking provider unavailable: $label", error)
            false
        }
    }

    private fun readyToRetry(provider: DataProvider<*>, subscribed: Boolean): Boolean = runCatching {
        (!subscribed || provider.state == DataProvider.State.PENDING) &&
            provider.supportState == DataProvider.SupportState.SUPPORTED
    }.getOrDefault(false)

    private fun <T> unsubscribe(provider: DataProvider<T>, listener: DataProvider.DataListener<T>) {
        runCatching { provider.removeListener(listener) }
        runCatching { provider.stop() }
    }

    private data class TrackedHands(val left: TrackedHand?, val right: TrackedHand?)

    private data class Timed<T>(val value: T, val at: Double = System.nanoTime() / 1_000_000_000.0) {
        fun recent(now: Double, maxAge: Double): T? = value.takeIf { now - at <= maxAge }
    }
}

private fun HandPose?.toSample(observedAt: Double): TrackedHand? {
    if (this == null) return null
    val index = handJoints.firstOrNull { it.index == HandJoint.Index.INDEX_TIP }?.position?.toHandJoint()
    val thumb = handJoints.firstOrNull { it.index == HandJoint.Index.THUMB_TIP }?.position?.toHandJoint()
    val palm = handJoints.firstOrNull { it.index == HandJoint.Index.PALM }?.position?.toHandJoint()
    return if (index == null && thumb == null && palm == null) null else TrackedHand(index, thumb, palm, observedAt)
}

private fun Vector3.toSample(): Vec3? = Vec3(x, y, z).takeIf(Vec3::isFinite)

private fun Vector3.toHandJoint(): Vec3? = toSample()?.takeIf { it.lengthSquared() > 0.000001f }

private val SDK_FORWARD = Vector3(0f, 0f, -1f)

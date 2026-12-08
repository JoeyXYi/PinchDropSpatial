package com.pinchdrop.spatial

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(other: Vec3) = Vec3(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3) = Vec3(x - other.x, y - other.y, z - other.z)
    operator fun unaryMinus() = Vec3(-x, -y, -z)
    operator fun times(scale: Float) = Vec3(x * scale, y * scale, z * scale)

    fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z
    fun cross(other: Vec3) = Vec3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x,
    )

    fun lengthSquared(): Float = dot(this)
    fun distanceTo(other: Vec3): Float = sqrt((this - other).lengthSquared())
    fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()

    fun normalizedOr(fallback: Vec3): Vec3 {
        val lengthSquared = lengthSquared()
        return if (lengthSquared.isFinite() && lengthSquared > 0.000_001f) {
            this * (1f / sqrt(lengthSquared))
        } else {
            fallback
        }
    }

    companion object {
        val ZERO = Vec3(0f, 0f, 0f)
        val RIGHT = Vec3(1f, 0f, 0f)
        val UP = Vec3(0f, 1f, 0f)
        val FORWARD = Vec3(0f, 0f, -1f)
    }
}

data class HeadPose(val position: Vec3, val forward: Vec3, val up: Vec3) {
    val right: Vec3 get() = forward.cross(up).normalizedOr(Vec3.RIGHT)
}

data class TrackedHand(
    val indexTip: Vec3?,
    val thumbTip: Vec3?,
    val palm: Vec3?,
    /** Monotonic timestamp of this tracking observation, when distinct from frame time. */
    val observedAtSeconds: Double? = null,
)

/** A world-space plane with right/up unit vectors and image aspect width divided by height. */
data class PhotoPose(
    val center: Vec3,
    val right: Vec3,
    val up: Vec3,
    val widthMeters: Float,
    val aspect: Float,
) {
    val heightMeters: Float get() = widthMeters / aspect
    val normal: Vec3 get() = right.cross(up).normalizedOr(-Vec3.FORWARD)

    /** The left and top image edges are u = 0 and v = 0. */
    fun point(u: Float, v: Float): Vec3 = center + right * ((u - 0.5f) * widthMeters) +
        up * ((0.5f - v) * heightMeters)
}

/** Landing fraction and continuous motion phase of the photo grains held in the tracked hand. */
data class CarriedPhoto(val center: Vec3, val right: Vec3, val up: Vec3, val gathered: Float, val flowSeconds: Float)

/** First frame uses the exact held pose and phase. Thereafter the stream travels in one locked world direction. */
data class PourFrame(val source: CarriedPhoto, val elapsedSeconds: Float, val direction: Vec3) {
    companion object {
        const val DURATION_SECONDS = 0.55f
    }
}

data class PhotoPixels(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(width > 0 && height > 0 && width.toLong() * height == argb.size.toLong())
    }

    val aspect: Float get() = width.toFloat() / height

    internal fun colorAt(u: Float, v: Float): Int {
        val x = (u * width).toInt().coerceIn(0, width - 1)
        val y = (v * height).toInt().coerceIn(0, height - 1)
        return argb[y * width + x] and 0xFFFFFF
    }
}

enum class PickupStatus {
    NEEDS_PHOTO, OPEN_HAND, READY, COLLECTING, OPEN_TO_REVEAL, REVEALING, REVEALED,
}

data class RevealFrame(
    val center: Vec3,
    val destination: Vec3,
    val right: Vec3,
    val up: Vec3,
    val forward: Vec3,
    val progress: Float,
) {
    val scaleProgress: Float
        get() = (1f - (1f + 5f * progress) * exp(-5f * progress)) / (1f - 6f * exp(-5f))
    val modelPosition: Vec3 get() = center + (destination - center) * scaleProgress
}

fun interface SparkConsumer {
    /** `rgb` stores sRGB as 0xRRGGBB, and `radius` is in meters. */
    fun accept(x: Float, y: Float, z: Float, rgb: Int, alpha: Float, radius: Float)
}

/** An immutable particle frame. Its shareable sample table is expanded only when consumed. */
fun interface SparkSnapshot {
    fun forEachSpark(consumer: SparkConsumer)
}

/** A single-writer simulation. Mutate it and acquire snapshots on the Stage thread. */
class PickupSimulation(photo: PhotoPixels, targetParticleCount: Int = 1_400) {
    private class Dot(
        val u: Float,
        val v: Float,
        val rgb: Int,
        val grain: Float,
        val brightness: Float,
        val delayFromLeft: Float,
        val delayFromRight: Float,
        val duration: Float,
        val spreadX: Float,
        val spreadY: Float,
        val spreadZ: Float,
    )

    private val photoAspect = photo.aspect
    // Flight snapshots share this immutable table of original photo samples.
    private val dots: Array<Dot> = samplePhoto(photo, targetParticleCount.coerceIn(64, 16_000))
    private val arrivalsFromLeft = FloatArray(dots.size) { dots[it].delayFromLeft + dots[it].duration }.apply { sort() }
    private val arrivalsFromRight = FloatArray(dots.size) { dots[it].delayFromRight + dots[it].duration }.apply { sort() }

    var photoPose: PhotoPose? = null
        private set
    var status: PickupStatus = PickupStatus.NEEDS_PHOTO
        private set
    var reveal: RevealFrame? = null
        private set
    var revealDistanceMeters: Float = DEFAULT_REVEAL_DISTANCE_METERS
        private set
    var revealHeightMeters: Float = DEFAULT_REVEAL_HEIGHT_METERS
        private set
    internal var sparkRevision: Long = 0
        private set

    private var lastFrameAt = Double.NEGATIVE_INFINITY
    private val leftHand = GestureHand()
    private val rightHand = GestureHand()
    private var pickupHand: GestureHand? = null
    private var pickupTime = Double.NaN
    private var readyTime = Double.NaN
    private var revealTime = Double.NaN
    private var revealViewerPosition: Vec3? = null
    private var pourStart: PourFrame? = null
    private var horizontalForward = Vec3.FORWARD
    private var pickedUpFrom: PhotoPose? = null
    private var peelFromRight = false

    /** The renderer moves this image on the tracking frame, independently of asynchronous spark uploads. */
    val carriedPhoto: CarriedPhoto?
        get() {
            val held = status == PickupStatus.OPEN_TO_REVEAL
            val hand = pickupHand ?: return null
            if ((!held && status != PickupStatus.COLLECTING) || !hand.isFresh(lastFrameAt)) return null
            val source = pickedUpFrom ?: return null
            val center = hand.palm ?: return null
            val age = (lastFrameAt - pickupTime).toFloat().coerceAtLeast(0f)
            val fraction = if (held) 1f else {
                val arrivals = if (peelFromRight) arrivalsFromRight else arrivalsFromLeft
                // Count only grains that have landed. For simultaneous landings, include the entire group.
                var low = 0
                var high = arrivals.size
                while (low < high) {
                    val mid = (low + high) ushr 1
                    if (arrivals[mid] <= age) low = mid + 1 else high = mid
                }
                if (low == 0) return null
                low.toFloat() / arrivals.size
            }
            return CarriedPhoto(center, source.right, source.up, fraction, age)
        }

    val pouringPhoto: PourFrame?
        get() {
            val start = pourStart ?: return null
            val elapsed = (lastFrameAt - revealTime).toFloat().coerceAtLeast(0f)
            return if (elapsed >= PourFrame.DURATION_SECONDS) null else start.copy(elapsedSeconds = elapsed)
        }

    fun calibrate(
        head: HeadPose,
        indexTip: Vec3,
        widthMeters: Float,
        aspect: Float = photoAspect,
    ): Boolean {
        if (!validHead(head) || !indexTip.isFinite()) return false
        val distance = indexTip.distanceTo(head.position)
        if (distance !in 0.12f..1.5f) return false

        // A prescribed center and width are enough for a stationary, headset-facing phone.
        val forward = head.forward.normalizedOr(Vec3.FORWARD)
        val right = head.right
        val up = right.cross(forward).normalizedOr(Vec3.UP)
        return setPhotoPose(PhotoPose(indexTip, right, up, widthMeters, aspect))
    }

    fun setPhotoPose(value: PhotoPose): Boolean {
        if (!value.center.isFinite() || !value.aspect.isFinite() || value.aspect !in 0.1f..8f ||
            !value.widthMeters.isFinite() || value.widthMeters !in 0.025f..0.35f ||
            !value.right.lengthSquared().isFinite() || value.right.lengthSquared() < 0.000_001f ||
            !value.up.lengthSquared().isFinite() || value.up.lengthSquared() < 0.000_001f
        ) return false

        val right = value.right.normalizedOr(Vec3.RIGHT)
        val perpendicularUp = value.up - right * value.up.dot(right)
        if (perpendicularUp.lengthSquared() < 0.000_001f) return false
        val up = perpendicularUp.normalizedOr(Vec3.UP)
        photoPose = value.copy(right = right, up = up)
        reset()
        return true
    }

    fun clearPhotoPose() {
        photoPose = null
        reset()
    }

    /** Replay the experience from the same calibrated phone pose. */
    fun reset() {
        resetPickup()
        leftHand.clearTimestamps()
        rightHand.clearTimestamps()
        reveal = null
        pourStart = null
        revealTime = Double.NaN
        revealViewerPosition = null
    }

    /** Changes the distance from the original release viewpoint along its locked world heading. */
    fun setRevealDistanceMeters(distance: Float): Float {
        if (!distance.isFinite()) return revealDistanceMeters
        val clamped = distance.coerceIn(MIN_REVEAL_DISTANCE_METERS, MAX_REVEAL_DISTANCE_METERS)
        if (clamped == revealDistanceMeters) return clamped
        revealDistanceMeters = clamped
        updateRevealDestination()
        return clamped
    }

    /** Offsets the destination along world up from the original release viewpoint. */
    fun setRevealHeightMeters(height: Float): Float {
        if (!height.isFinite()) return revealHeightMeters
        val clamped = height.coerceIn(MIN_REVEAL_HEIGHT_METERS, MAX_REVEAL_HEIGHT_METERS)
        if (clamped == revealHeightMeters) return clamped
        revealHeightMeters = clamped
        updateRevealDestination()
        return clamped
    }

    fun showPreview(nowSeconds: Double, head: HeadPose) {
        if (!nowSeconds.isFinite() || !validHead(head)) return
        reset()
        startReveal(
            now = maxOf(nowSeconds, lastFrameAt),
            head = head,
            seed = head.position + head.forward.normalizedOr(Vec3.FORWARD) * 0.48f - head.up * 0.16f,
        )
    }

    fun update(nowSeconds: Double, hand: TrackedHand?, head: HeadPose?) =
        updateHands(nowSeconds, TrackedHands(right = hand), head)

    internal fun updateHands(nowSeconds: Double, hands: TrackedHands, head: HeadPose?) {
        if (!nowSeconds.isFinite() || nowSeconds < lastFrameAt) return
        lastFrameAt = nowSeconds
        val validHead = head?.takeIf(::validHead)
        if (validHead != null) rememberHeading(validHead)

        val activeReveal = reveal
        if (activeReveal != null) {
            val progress = ((nowSeconds - revealTime) / REVEAL_SECONDS).toFloat().coerceIn(0f, 1f)
            if (activeReveal.progress != progress) reveal = activeReveal.copy(progress = progress)
            status = if (progress < 1f) PickupStatus.REVEALING else PickupStatus.REVEALED
            return
        }

        val source = photoPose ?: return
        if (pickupHand?.isLost(nowSeconds) == true) resetPickup()
        val active = pickupHand
        if (active == null) {
            val leftPinched = leftHand.observe(nowSeconds, hands.left, validHead, carrying = false)
            val rightPinched = rightHand.observe(nowSeconds, hands.right, validHead, carrying = false)
            val chosen = when {
                leftPinched && rightPinched -> {
                    val leftDistance = checkNotNull(leftHand.palm).distanceTo(source.center)
                    val rightDistance = checkNotNull(rightHand.palm).distanceTo(source.center)
                    if (leftDistance <= rightDistance) leftHand else rightHand
                }
                leftPinched -> leftHand
                rightPinched -> rightHand
                else -> null
            }
            if (chosen != null) beginPickup(nowSeconds, source, chosen)
            else status = if (leftHand.ready || rightHand.ready) PickupStatus.READY else PickupStatus.OPEN_HAND
            return
        }

        // Only the hand that gathered the photo may move it or release it.
        val sample = if (active === leftHand) hands.left else hands.right
        active.observe(nowSeconds, sample, validHead, carrying = true)
        if (active.opened && active.openSince - pickupTime < MINIMUM_HOLD) {
            resetPickup()
            active.ready = true
            status = PickupStatus.READY
            return
        }

        if (nowSeconds >= readyTime) {
            status = PickupStatus.OPEN_TO_REVEAL
            if (active.opened && nowSeconds >= readyTime + RECEIPT_PAUSE && validHead != null) {
                val held = carriedPhoto
                if (held != null) startReveal(nowSeconds, validHead, held.center, held)
            }
        }
    }

    /** Captures the immutable state and table references for one physical frame without sampling particles. */
    fun snapshotSparks(): SparkSnapshot? {
        val hand = pickupHand ?: return null
        if (status != PickupStatus.COLLECTING || !hand.isFresh(lastFrameAt)) return null
        val source = pickedUpFrom ?: return null
        val target = hand.palm ?: return null
        val age = (lastFrameAt - pickupTime).toFloat()
        return if (age <= 0.015f) null else FlyingSparks(dots, source, target, age, peelFromRight)
    }

    fun forEachSpark(consumer: SparkConsumer) {
        snapshotSparks()?.forEachSpark(consumer)
    }

    private fun beginPickup(now: Double, source: PhotoPose, hand: GestureHand) {
        val target = checkNotNull(hand.palm)
        pickupHand = hand
        sparkRevision++
        pickedUpFrom = source
        peelFromRight = (target - source.center).dot(source.right) >= 0f
        pickupTime = now
        readyTime = now + (if (peelFromRight) arrivalsFromRight else arrivalsFromLeft).last()
        status = PickupStatus.COLLECTING
    }

    private fun resetPickup() {
        if (pickedUpFrom != null || reveal != null) sparkRevision++
        pickedUpFrom = null
        pickupTime = Double.NaN
        readyTime = Double.NaN
        pickupHand = null
        leftHand.resetGesture()
        rightHand.resetGesture()
        status = if (photoPose == null) PickupStatus.NEEDS_PHOTO else PickupStatus.OPEN_HAND
    }

    private fun rememberHeading(head: HeadPose) {
        horizontalForward = Vec3(head.forward.x, 0f, head.forward.z).normalizedOr(horizontalForward)
    }

    /** The two hands keep separate timing and palm history, including before a pinch begins. */
    private class GestureHand {
        var ready = false
        var opened = false
            private set
        var openSince = Double.NaN
            private set
        var palm: Vec3? = null
            private set

        private var lastHandAt = Double.NEGATIVE_INFINITY
        private var lastFingertipsAt = Double.NEGATIVE_INFINITY
        private var pinchedSince = Double.NaN
        private var palmOffset: Vec3? = null
        private var lastTrustedPalm: Vec3? = null
        private var closedGrip: ClosedGrip? = null
        private var lastTrustedGap = 0f

        fun isFresh(now: Double): Boolean = now - lastHandAt <= CARRIER_FRESH_SECONDS &&
            now - lastFingertipsAt <= CARRIER_FRESH_SECONDS

        fun isLost(now: Double): Boolean = now - lastHandAt > HAND_LOSS_GRACE ||
            now - lastFingertipsAt > FINGERTIP_LOSS_GRACE

        fun resetGesture() {
            ready = false
            opened = false
            openSince = Double.NaN
            pinchedSince = Double.NaN
            palm = null
            palmOffset = null
            lastTrustedPalm = null
            closedGrip = null
        }

        fun clearTimestamps() {
            lastHandAt = Double.NEGATIVE_INFINITY
            lastFingertipsAt = Double.NEGATIVE_INFINITY
        }

        fun observe(now: Double, hand: TrackedHand?, head: HeadPose?, carrying: Boolean): Boolean {
            if (isLost(now)) resetGesture()
            val observedAt = hand?.let { sample ->
                (sample.observedAtSeconds ?: now).takeIf {
                    it.isFinite() && now - it in -MEASUREMENT_LEAD..HAND_LOSS_GRACE && it >= lastHandAt
                }
            }
            // A short pose gap may preserve the flight, but it cannot confirm a pending gesture.
            if (observedAt != null && observedAt - lastFingertipsAt > GESTURE_SAMPLE_GAP) {
                openSince = Double.NaN
                pinchedSince = Double.NaN
            }
            val gap = if (hand != null && observedAt != null) measureHand(observedAt, hand, head, carrying) else null
            if (isLost(now)) return false

            // Re-rendering an unchanged SDK sample must never extend its gesture evidence.
            val evidenceTime = observedAt ?: now
            openSince = when {
                gap == null -> Double.NaN
                gap >= PINCH_OPEN -> openSince.orNow(evidenceTime)
                gap > OPEN_EXIT -> openSince
                else -> Double.NaN
            }
            opened = gap != null && gap >= PINCH_OPEN && evidenceTime - openSince >= OPEN_CONFIRM
            if (carrying) return false
            if (opened) ready = true
            pinchedSince = when {
                !ready || gap == null -> Double.NaN
                gap <= PINCH_CLOSE -> pinchedSince.orNow(evidenceTime)
                gap < PINCH_EXIT -> pinchedSince
                else -> Double.NaN
            }
            return gap != null && gap <= PINCH_CLOSE && evidenceTime - pinchedSince >= PINCH_CONFIRM
        }

        private fun measureHand(now: Double, hand: TrackedHand, head: HeadPose?, carrying: Boolean): Float? {
            val index = hand.indexTip?.takeIf(Vec3::isFinite)
            val thumb = hand.thumbTip?.takeIf(Vec3::isFinite)
            val measuredPalm = hand.palm?.takeIf(Vec3::isFinite)
            val gap = if (index != null && thumb != null) index.distanceTo(thumb) else null
            val measuredTarget = if (index != null && thumb != null && gap != null) {
                lastFingertipsAt = now
                val midpoint = (index + thumb) * 0.5f
                val openingCenter = if (gap > PINCH_CLOSE) closedGrip?.followOpening(index, thumb) else null
                val resolved = resolvePalm(midpoint, gap, measuredPalm, head, openingCenter)
                if (gap <= PINCH_CLOSE && carrying) closedGrip = ClosedGrip(index, thumb, resolved)
                resolved
            } else {
                measuredPalm
            }
            if (measuredTarget != null) {
                palm = measuredTarget
                lastHandAt = now
            }
            return gap
        }

        private fun resolvePalm(midpoint: Vec3, gap: Float, measured: Vec3?, head: HeadPose?, openingCenter: Vec3?): Vec3 {
            val offset = palmOffset ?: head?.let { -it.up * 0.032f - it.forward * 0.022f } ?: Vec3(0f, -0.032f, 0.022f)
            val fromTips = openingCenter ?: (midpoint + offset)
            if (measured == null || measured.distanceTo(midpoint) > MAX_PALM_TO_PINCH_METERS) return fromTips

            // Some partial poses repeat the old PALM while both fingertips translate. Retain the last
            // reliable offset until the palm itself moves again, so repeated packets cannot train in that error.
            val prior = lastTrustedPalm
            if (prior != null && measured.distanceTo(prior) < PALM_STILL_METERS) {
                val disagreement = measured.distanceTo(fromTips)
                val apertureChange = abs(gap - lastTrustedGap)
                // Opening a thumb against a stationary index legitimately translates their midpoint.
                if (apertureChange < 0.012f || disagreement > apertureChange * 0.55f + 0.006f) {
                    val followTips = smooth(0.010f, PALM_TIP_DISAGREEMENT_METERS, disagreement)
                    return measured + (fromTips - measured) * followTips
                }
            }
            lastTrustedPalm = measured
            lastTrustedGap = gap
            palmOffset = measured - midpoint
            return measured
        }
    }

    private data class ClosedGrip(val index: Vec3, val thumb: Vec3, val center: Vec3) {
        fun followOpening(currentIndex: Vec3, currentThumb: Vec3): Vec3 {
            val indexTravel = currentIndex - index
            val thumbTravel = currentThumb - thumb
            val opening = thumbTravel - indexTravel
            val length2 = opening.lengthSquared()
            if (length2 < 0.000001f) return center + (indexTravel + thumbTravel) * 0.5f
            // The part of the two displacements they share carries the palm. If only one finger
            // opens, translating by the midpoint would move the scene by half the new aperture.
            val common = (-indexTravel.dot(opening) / length2).coerceIn(0f, 1f)
            return center + indexTravel + opening * common
        }
    }

    private fun revealDestination(origin: Vec3, forward: Vec3): Vec3 =
        origin + forward * revealDistanceMeters + Vec3.UP * revealHeightMeters

    private fun updateRevealDestination() {
        val origin = revealViewerPosition ?: return
        val activeReveal = reveal ?: return
        sparkRevision++
        reveal = activeReveal.copy(destination = revealDestination(origin, activeReveal.forward))
    }

    private fun startReveal(now: Double, head: HeadPose, seed: Vec3, held: CarriedPhoto? = null) {
        rememberHeading(head)
        val forward = horizontalForward
        sparkRevision++
        revealTime = now
        revealViewerPosition = head.position
        val destination = revealDestination(head.position, forward)
        pourStart = held?.let {
            // The native model is anchored at its camera origin; its visible surfaces lie farther ahead.
            val toScene = destination + forward * 1.1f - seed
            val outward = toScene + forward * (0.60f - toScene.dot(forward)).coerceAtLeast(0f)
            PourFrame(it, 0f, outward.normalizedOr(forward))
        }
        reveal = RevealFrame(
            center = seed,
            destination = destination,
            right = forward.cross(Vec3.UP),
            up = Vec3.UP,
            forward = forward,
            progress = 0f,
        )
        status = PickupStatus.REVEALING
    }

    private class FlyingSparks(
        private val dots: Array<Dot>,
        private val source: PhotoPose,
        private val target: Vec3,
        private val age: Float,
        private val peelFromRight: Boolean,
    ) : SparkSnapshot {
        override fun forEachSpark(consumer: SparkConsumer) {
            val fadeIn = smooth(0.015f, PHOTO_LOCK * 0.8f, age)
            val normal = source.normal
            val origin = source.center + normal * 0.002f
            val tip = source.right * source.widthMeters
            val height = source.heightMeters
            val vertical = source.up * height
            val radiusScale = (source.widthMeters / 0.07f).coerceIn(0.72f, 1.6f)

            for (dot in dots) {
                val delay = if (peelFromRight) dot.delayFromRight else dot.delayFromLeft
                val phase = (age - delay) / dot.duration
                if (phase >= 1f) continue

                val u = dot.u - 0.5f
                val v = 0.5f - dot.v
                val startX = origin.x + tip.x * u + vertical.x * v
                val startY = origin.y + tip.y * u + vertical.y * v
                val startZ = origin.z + tip.z * u + vertical.z * v
                val radius = (0.00065f + dot.grain * 0.0009f) * radiusScale
                val edgeX = (0.5f - abs(u)) * source.widthMeters
                val edgeY = (0.5f - abs(v)) * height
                // Even a camera-facing sprite viewed at a diagonal should stay inside the photo.
                val pinnedRadius = minOf(radius, minOf(edgeX, edgeY) * 0.69f)
                if (phase <= 0f) {
                    if (fadeIn > 0.01f) consumer.accept(
                        startX, startY, startZ, dot.rgb,
                        fadeIn * (0.42f + dot.brightness * 0.56f), pinnedRadius,
                    )
                    continue
                }

                // Peel gently, then keep moving into the hand as each grain is absorbed.
                val t = phase * phase * (2f - phase)
                val arc = sin(PI.toFloat() * t)
                val curl = arc * (0.018f + 0.027f * dot.grain)
                val drift = arc * sin(phase * 6.2f + dot.grain * 5.6f) * 0.022f
                val absorbed = smooth(0.70f, 1f, phase)
                consumer.accept(
                    lerp(startX, target.x + dot.spreadX, t) + normal.x * curl + source.right.x * drift,
                    lerp(startY, target.y + dot.spreadY, t) + 0.055f * arc + normal.y * curl + source.right.y * drift,
                    lerp(startZ, target.z + dot.spreadZ, t) + normal.z * curl + source.right.z * drift,
                    dot.rgb,
                    fadeIn * (0.66f + 0.32f * dot.brightness) * (1f - absorbed),
                    lerp(pinnedRadius, radius, smooth(0f, 0.12f, phase)) * (1f + 0.9f * arc - 0.5f * absorbed),
                )
            }
        }
    }

    companion object {
        const val MIN_REVEAL_DISTANCE_METERS = 0.16f
        const val DEFAULT_REVEAL_DISTANCE_METERS = 0.36f
        const val MAX_REVEAL_DISTANCE_METERS = 3.36f
        const val MIN_REVEAL_HEIGHT_METERS = -3f
        const val DEFAULT_REVEAL_HEIGHT_METERS = 0f
        const val MAX_REVEAL_HEIGHT_METERS = 3f

        private const val PINCH_OPEN = 0.048f
        private const val OPEN_EXIT = 0.044f
        private const val PINCH_CLOSE = 0.028f
        private const val PINCH_EXIT = 0.033f
        private const val OPEN_CONFIRM = 0.055
        private const val PINCH_CONFIRM = 0.045
        private const val GESTURE_SAMPLE_GAP = 0.10
        private const val HAND_LOSS_GRACE = 0.20
        private const val CARRIER_FRESH_SECONDS = 0.085
        private const val MAX_PALM_TO_PINCH_METERS = 0.16f
        private const val PALM_STILL_METERS = 0.016f
        private const val PALM_TIP_DISAGREEMENT_METERS = 0.028f
        private const val FINGERTIP_LOSS_GRACE = 0.32
        private const val MEASUREMENT_LEAD = 0.04
        private const val MINIMUM_HOLD = 0.22
        private const val RECEIPT_PAUSE = 0.11
        private const val PHOTO_LOCK = 0.21f
        private const val PEEL_SECONDS = 0.54f
        private const val REVEAL_SECONDS = 1.9

        private fun Double.orNow(now: Double): Double = if (isNaN()) now else this

        private fun validHead(value: HeadPose): Boolean = value.position.isFinite() && value.forward.isFinite() &&
            value.up.isFinite() && value.forward.cross(value.up).lengthSquared() > 0.000_001f

        private fun samplePhoto(photo: PhotoPixels, count: Int): Array<Dot> {
            val columns = sqrt(count * photo.aspect.coerceIn(0.1f, 8f)).roundToInt().coerceAtLeast(1)
            val rows = (count / columns).coerceAtLeast(1)
            return Array(columns * rows) { index ->
                val u = (index % columns + 0.5f + (noise(index, 1) - 0.5f) * 0.56f) / columns
                val v = (index / columns + 0.5f + (noise(index, 2) - 0.5f) * 0.56f) / rows
                val rgb = photo.colorAt(u, v)
                val grain = noise(index, 3)
                val brightness = sqrt(
                    (0.2126f * (rgb shr 16 and 0xFF) + 0.7152f * (rgb shr 8 and 0xFF) +
                        0.0722f * (rgb and 0xFF)) / 255f,
                )
                val angle = noise(index, 4) * 2f * PI.toFloat()
                val z = 2f * noise(index, 5) - 1f
                val inPlane = sqrt(1f - z * z)
                val radius = 0.0035f + 0.020f * sqrt(noise(index, 6))
                val wave = 0.11f * v + (grain - 0.5f) * 0.12f
                Dot(
                    u = u,
                    v = v,
                    rgb = rgb,
                    grain = grain,
                    brightness = brightness,
                    delayFromLeft = PHOTO_LOCK + PEEL_SECONDS * (0.89f * u + wave).coerceIn(0f, 1f),
                    delayFromRight = PHOTO_LOCK + PEEL_SECONDS * (0.89f * (1f - u) + wave).coerceIn(0f, 1f),
                    duration = 1.45f + 0.17f * grain + 0.045f * v,
                    spreadX = radius * inPlane * cos(angle),
                    spreadY = radius * inPlane * sin(angle),
                    spreadZ = radius * z,
                )
            }
        }

        private fun noise(index: Int, salt: Int): Float {
            var n = (index + 1) * -1_640_531_527 xor (salt * 1_597_334_677)
            n = (n xor (n ushr 16)) * -2_048_144_789
            n = (n xor (n ushr 13)) * -1_028_477_387
            n = n xor (n ushr 16)
            return (n ushr 8) / 16_777_216f
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun smooth(low: Float, high: Float, x: Float): Float {
            val t = ((x - low) / (high - low)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}

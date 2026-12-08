package com.pinchdrop.spatial

internal enum class AlignmentPoint { BOTTOM_LEFT, BOTTOM_RIGHT, TOP_RIGHT, CENTER }

internal data class AlignmentGuide(
    val target: AlignmentPoint,
    val completed: Int,
    val total: Int,
    val holdProgress: Int,
)

/** Samples only fresh tracked points. A completed corner cannot be reused without moving the hand. */
internal class PhoneAlignment(now: Double, quick: Boolean) {
    private val targets = if (quick) listOf(AlignmentPoint.CENTER) else CORNERS
    private val measurements = ArrayList<Vec3>(targets.size)
    private val leftDwell = FingertipDwell()
    private val rightDwell = FingertipDwell()
    private var acceptAfter = now + FIRST_SETTLE_SECONDS
    private var deadline = now + STEP_TIMEOUT_SECONDS

    val complete: Boolean get() = measurements.size == targets.size
    val guide: AlignmentGuide?
        get() = targets.getOrNull(measurements.size)?.let { target ->
            AlignmentGuide(target, measurements.size, targets.size, maxOf(leftDwell.holdPercent, rightDwell.holdPercent))
        }

    fun observe(now: Double, hand: TrackedHand?, head: HeadPose?): AlignmentPoint? =
        observeHands(now, TrackedHands(right = hand), head)

    fun observeHands(now: Double, hands: TrackedHands, head: HeadPose?): AlignmentPoint? {
        if (complete) return null
        if (now < acceptAfter || head == null) {
            leftDwell.clear()
            rightDwell.clear()
            return null
        }
        val previous = measurements.lastOrNull()
        val left = observeCorner(now, hands.left, leftDwell, head.position, previous)
        val right = observeCorner(now, hands.right, rightDwell, head.position, previous)
        val measured = if (left != null && right != null) {
            // A simultaneous hold favors the fingertip nearer the user's sightline.
            val leftSightline = (left - head.position).normalizedOr(head.forward).dot(head.forward)
            val rightSightline = (right - head.position).normalizedOr(head.forward).dot(head.forward)
            if (leftSightline > rightSightline) left else right
        } else {
            left ?: right ?: return null
        }
        val target = targets[measurements.size]
        measurements.add(measured)
        leftDwell.clear()
        rightDwell.clear()
        acceptAfter = now + NEXT_SETTLE_SECONDS
        deadline = now + STEP_TIMEOUT_SECONDS
        return target
    }

    private fun observeCorner(
        now: Double,
        hand: TrackedHand?,
        dwell: FingertipDwell,
        viewer: Vec3,
        previous: Vec3?,
    ): Vec3? {
        val point = hand?.indexTip
        if (point == null || !point.isFinite() || point.distanceTo(viewer) !in 0.12f..1.5f ||
            previous != null && point.distanceTo(previous) < MINIMUM_CORNER_MOVEMENT
        ) {
            dwell.clear()
            return null
        }
        val measured = dwell.observe(point, hand.observedAtSeconds ?: now) ?: return null
        if (previous != null && measured.distanceTo(previous) < MINIMUM_CORNER_MOVEMENT) {
            dwell.clear()
            return null
        }
        return measured
    }

    fun expired(now: Double): Boolean = now >= deadline

    fun apply(simulation: PickupSimulation, head: HeadPose, quickWidthMeters: Float, aspect: Float): PhotoCornerIssue? {
        check(complete)
        if (targets.size == 1) {
            val center = measurements.single()
            val sightline = center - head.position
            val horizontal = Vec3(sightline.x, 0f, sightline.z).normalizedOr(head.forward)
            return if (simulation.calibrate(HeadPose(head.position, horizontal, Vec3.UP), center, quickWidthMeters, aspect)) {
                null
            } else {
                PhotoCornerIssue.INVALID_MEASUREMENT
            }
        }
        val fit = solvePhotoCorners(measurements[0], measurements[1], measurements[2], head.position, aspect)
        return when (fit) {
            is PhotoCornerFit.Aligned -> if (simulation.setPhotoPose(fit.pose)) null else PhotoCornerIssue.INVALID_MEASUREMENT
            is PhotoCornerFit.Rejected -> fit.issue
        }
    }

    private companion object {
        val CORNERS = listOf(AlignmentPoint.BOTTOM_LEFT, AlignmentPoint.BOTTOM_RIGHT, AlignmentPoint.TOP_RIGHT)
        const val FIRST_SETTLE_SECONDS = 0.9
        const val NEXT_SETTLE_SECONDS = 0.2
        const val STEP_TIMEOUT_SECONDS = 14.0
        // Leave the previous corner's dwell radius without excluding a small landscape image.
        const val MINIMUM_CORNER_MOVEMENT = 0.016f
    }
}

private class FingertipDwell {
    private data class Observation(val point: Vec3, val time: Double)

    private val window = ArrayDeque<Observation>()
    private var latestAt = Double.NEGATIVE_INFINITY
    var holdPercent = 0
        private set

    fun observe(point: Vec3, observedAt: Double): Vec3? {
        if (!observedAt.isFinite() || observedAt <= latestAt) return null
        if (observedAt - latestAt > MAXIMUM_PACKET_GAP) clear()
        latestAt = observedAt
        window.addLast(Observation(point, observedAt))
        while (window.size > MAXIMUM_PACKETS || (window.size > 1 && window[1].time <= observedAt - HOLD_SECONDS)) {
            window.removeFirst()
        }

        val elapsed = observedAt - window.first().time
        if (elapsed < HOLD_SECONDS || window.size < MINIMUM_PACKETS) {
            holdPercent = ((elapsed / HOLD_SECONDS * 10).toInt() * 10).coerceIn(0, 90)
            return null
        }
        holdPercent = 90

        // Two time-separated centers reject a gliding finger. A majority-inlier estimate then
        // tolerates a few noisy tracking packets without restarting a stationary hold.
        val split = (window.first().time + observedAt) * 0.5
        val early = window.filter { it.time < split }
        val late = window.filter { it.time >= split }
        if (early.size < 2 || late.size < 2 || median(early).distanceTo(median(late)) > MAXIMUM_DRIFT) return null
        val center = median(window)
        val inliers = window.filter { it.point.distanceTo(center) <= HOLD_RADIUS }
        if (inliers.size * 4 < window.size * 3) return null
        holdPercent = 100
        return inliers.fold(Vec3.ZERO) { sum, observation -> sum + observation.point } * (1f / inliers.size)
    }

    fun clear() {
        window.clear()
        holdPercent = 0
        // Retain the observation timestamp to reject a repeated packet when a new dwell starts.
    }

    private fun median(points: List<Observation>): Vec3 {
        fun component(value: (Vec3) -> Float): Float {
            val sorted = points.map { value(it.point) }.sorted()
            return (sorted[sorted.size / 2] + sorted[(sorted.size - 1) / 2]) * 0.5f
        }
        return Vec3(component { it.x }, component { it.y }, component { it.z })
    }

    private companion object {
        const val HOLD_RADIUS = 0.0130f
        const val MAXIMUM_DRIFT = 0.0065f
        const val HOLD_SECONDS = 0.56
        const val MAXIMUM_PACKET_GAP = 0.16
        const val MINIMUM_PACKETS = 5
        const val MAXIMUM_PACKETS = 128
    }
}

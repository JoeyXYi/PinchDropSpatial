package com.pinchdrop.spatial

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Supplies deterministic, inclined-phone hand samples to the debug-only device acceptance run. */
internal class PhoneRehearsal(head: HeadPose, aspect: Float) {
    private val forward = head.forward.normalizedOr(Vec3.FORWARD)
    private val vertical = head.up.normalizedOr(Vec3.UP)
    private val lateral = head.right
    private val center = head.position + forward * 0.54f + lateral * 0.09f - vertical * 0.09f
    private val yawedRight = lateral.turn(vertical, 17f)
    private val pitchedUp = vertical.turn(yawedRight, 19f)
    private val normal = yawedRight.cross(pitchedUp).normalizedOr(-forward)
    private val phone = PhotoPose(center, yawedRight.turn(normal, -11f), pitchedUp.turn(normal, -11f), 0.070f, aspect)
    private val neutralPalm = head.position + forward * 0.46f + lateral * 0.22f - vertical * 0.23f
    private var activeTarget: AlignmentPoint? = null
    private var previousIndex = neutralPalm + vertical * 0.07f
    private var targetBegan = Double.NaN
    private var releaseBegan = Double.NaN

    fun align(now: Double, target: AlignmentPoint): TrackedHand? {
        if (target != activeTarget) {
            activeTarget?.let { previousIndex = location(it) }
            activeTarget = target
            targetBegan = now
        }
        val elapsed = now - targetBegan
        if (elapsed < 0.13) return null
        val destination = location(target)
        val t = ((elapsed - 0.13) / 0.56).toFloat().coerceIn(0f, 1f)
        val index = previousIndex + (destination - previousIndex) * t
        return TrackedHand(index, index - vertical * 0.075f, index - vertical * 0.070f, now)
    }

    fun performPickup(now: Double): TrackedHand {
        if (releaseBegan.isNaN()) releaseBegan = now
        val elapsed = now - releaseBegan
        val index = neutralPalm + vertical * 0.061f
        val gap = if (elapsed < 0.42 || elapsed >= 3.18) 0.081f else 0.015f
        return TrackedHand(index, index - vertical * gap, neutralPalm, now)
    }

    private fun location(target: AlignmentPoint): Vec3 = when (target) {
        AlignmentPoint.BOTTOM_LEFT -> phone.point(0f, 1f)
        AlignmentPoint.BOTTOM_RIGHT -> phone.point(1f, 1f)
        AlignmentPoint.TOP_RIGHT -> phone.point(1f, 0f)
        AlignmentPoint.CENTER -> phone.center
    }
}

/** The two held poses use a fixed room frame so turning the headset cannot move the simulated hand. */
internal class MovingHandRehearsal(private val head: HeadPose, private val started: Double, private val freezePalmJoint: Boolean) {
    private val palmA = head.position + head.forward * 0.49f - head.right * 0.08f - head.up * 0.11f
    private val palmB = palmA + head.right * 0.23f
    private var receivedAt: Double? = null
    private var previousSegment = ""

    fun sample(now: Double, status: PickupStatus, onMarker: (String) -> Unit): TrackedHand {
        if (receivedAt == null && status == PickupStatus.OPEN_TO_REVEAL) receivedAt = now
        val held = receivedAt?.let { now - it } ?: -1.0
        val travel = ((held - 2.2) / 0.7).toFloat().coerceIn(0f, 1f)
        val palm = palmA + (palmB - palmA) * (travel * travel * (3f - 2f * travel))
        val segment = when {
            held < 0.0 -> "COLLECT"
            held < 2.2 -> "HOLD_A"
            held < 2.9 -> "MOVE"
            held < 5.1 -> "HOLD_B"
            else -> "OPEN_B"
        }
        if (segment != previousSegment) {
            onMarker(segment)
            previousSegment = segment
        }
        val index = palm + head.up * 0.061f
        val open = now - started < 0.42 || held >= 5.1
        val gap = if (open) 0.082f else 0.015f
        return TrackedHand(index, index - head.up * gap, if (freezePalmJoint) palmA else palm, now)
    }

    fun releaseEvidence(seed: Vec3): String {
        val fromA = seed.distanceTo(palmA) * 100f
        val fromB = seed.distanceTo(palmB) * 100f
        return java.lang.String.format(java.util.Locale.US,
            "ORIGIN stalePalm=%b fromAcm=%.2f fromBcm=%.2f", freezePalmJoint, fromA, fromB)
    }
}

/** Hold known simulation times for the debug capture mode while the native compositor keeps drawing. */
internal class RehearsalRevealClock {
    private var beganAt: Double? = null
    private var lastCheckpoint = -1
    private val checkpointsMs = intArrayOf(100, 250, 430)

    fun start(now: Double) { beganAt = now }

    fun sample(now: Double, reached: (Int) -> Unit): Double {
        val start = beganAt ?: return now
        var elapsed = now - start
        for ((index, millis) in checkpointsMs.withIndex()) {
            val time = millis / 1000.0
            if (elapsed < time) break
            if (elapsed < time + 2.5) {
                if (lastCheckpoint != index) {
                    lastCheckpoint = index
                    reached(millis)
                }
                return start + time
            }
            elapsed -= 2.5
        }
        return start + elapsed
    }
}

private fun Vec3.turn(axis: Vec3, degrees: Float): Vec3 {
    val radians = (degrees * PI / 180.0).toFloat()
    val cosine = cos(radians)
    val sine = sin(radians)
    return this * cosine + axis.cross(this) * sine + axis * (axis.dot(this) * (1f - cosine))
}

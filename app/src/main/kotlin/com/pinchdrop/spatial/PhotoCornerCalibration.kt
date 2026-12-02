package com.pinchdrop.spatial

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

enum class PhotoCornerIssue {
    INVALID_MEASUREMENT, OUT_OF_REACH, CORNERS_TOO_CLOSE, SHAPE_MISMATCH, FACING_AWAY,
}

sealed interface PhotoCornerFit {
    data class Aligned(val pose: PhotoPose, val rmsErrorMeters: Float) : PhotoCornerFit
    data class Rejected(val issue: PhotoCornerIssue) : PhotoCornerFit
}

/** Fits a rectangular, viewer-facing photo to three points tapped on its visible image corners. */
fun solvePhotoCorners(
    bottomLeft: Vec3,
    bottomRight: Vec3,
    topRight: Vec3,
    viewerPosition: Vec3,
    expectedAspect: Float,
): PhotoCornerFit {
    val corners = listOf(bottomLeft, bottomRight, topRight)
    if (!viewerPosition.isFinite() || corners.any { !it.isFinite() } || expectedAspect !in 0.1f..8f) {
        return PhotoCornerFit.Rejected(PhotoCornerIssue.INVALID_MEASUREMENT)
    }
    if (corners.any { it.distanceTo(viewerPosition) !in 0.12f..1.5f }) {
        return PhotoCornerFit.Rejected(PhotoCornerIssue.OUT_OF_REACH)
    }

    val horizontal = bottomRight - bottomLeft
    val vertical = topRight - bottomRight
    val span = sqrt(horizontal.lengthSquared())
    val height = sqrt(vertical.lengthSquared())
    if (span < 0.025f || height < 0.008f) {
        return PhotoCornerFit.Rejected(PhotoCornerIssue.CORNERS_TOO_CLOSE)
    }
    val rawRight = horizontal * (1f / span)
    val rawUp = vertical * (1f / height)
    // These loose gates reject skipped or moved corners. Orthogonality and scale are fitted below.
    if (span > 0.38f || span / (height * expectedAspect) !in 0.73f..1.37f || abs(rawRight.dot(rawUp)) > 0.43f) {
        return PhotoCornerFit.Rejected(PhotoCornerIssue.SHAPE_MISMATCH)
    }

    val normal = rawRight.cross(rawUp).normalizedOr(Vec3.ZERO)
    val centroid = (bottomLeft + bottomRight + topRight) * (1f / 3f)
    val view = (viewerPosition - centroid).normalizedOr(Vec3.ZERO)
    if (normal.dot(view) <= 0.16f) return PhotoCornerFit.Rejected(PhotoCornerIssue.FACING_AWAY)

    // Fit a uniform scale and a rotation within the measured plane. Centering both triangles
    // before fitting lets all three taps contribute to both photo axes and the center.
    val basisUp = normal.cross(rawRight)
    val templateHeight = 1f / expectedAspect
    val x = floatArrayOf(-2f / 3f, 1f / 3f, 1f / 3f)
    val y = floatArrayOf(-templateHeight / 3f, -templateHeight / 3f, 2f * templateHeight / 3f)
    var cosineSum = 0f
    var sineSum = 0f
    var templateEnergy = 0f
    for (index in corners.indices) {
        val measured = corners[index] - centroid
        val measuredX = measured.dot(rawRight)
        val measuredY = measured.dot(basisUp)
        cosineSum += x[index] * measuredX + y[index] * measuredY
        sineSum += x[index] * measuredY - y[index] * measuredX
        templateEnergy += x[index] * x[index] + y[index] * y[index]
    }
    val alignedEnergy = hypot(cosineSum, sineSum)
    val width = alignedEnergy / templateEnergy
    if (!width.isFinite() || width !in 0.025f..0.35f) {
        return PhotoCornerFit.Rejected(PhotoCornerIssue.SHAPE_MISMATCH)
    }
    val cosine = cosineSum / alignedEnergy
    val sine = sineSum / alignedEnergy
    val right = rawRight * cosine + basisUp * sine
    val up = basisUp * cosine - rawRight * sine
    val center = centroid - (right - up * templateHeight) * (width / 6f)
    val pose = PhotoPose(center, right, up, width, expectedAspect)

    val residual = sqrt((
        (pose.point(0f, 1f) - bottomLeft).lengthSquared() +
            (pose.point(1f, 1f) - bottomRight).lengthSquared() +
            (pose.point(1f, 0f) - topRight).lengthSquared()
        ) / 3f)
    if (residual > (width * 0.10f).coerceAtLeast(0.005f)) {
        return PhotoCornerFit.Rejected(PhotoCornerIssue.SHAPE_MISMATCH)
    }
    return PhotoCornerFit.Aligned(pose, residual)
}

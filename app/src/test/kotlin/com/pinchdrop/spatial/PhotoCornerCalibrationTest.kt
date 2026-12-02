package com.pinchdrop.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoCornerCalibrationTest {
    private val center = Vec3(-0.06f, 1.30f, -0.54f)
    private val right = Vec3(0.79f, 0.35f, -0.5f).normalizedOr(Vec3.RIGHT)
    private val up = Vec3(0.21f, 1f, 0.18f).let {
        (it - right * it.dot(right)).normalizedOr(Vec3.UP)
    }
    private val viewer = Vec3(0.0f, 1.55f, 0f)

    @Test
    fun `three taps recover perspective and actual width without a width measurement`() {
        for (aspect in listOf(0.54f, 1f, 1.33f, 1.68f)) {
            val expected = PhotoPose(center, right, up, 0.072f, aspect)
            val measured = requiredAlignment(fit(expected, viewer))
            assertEquals(0.072f, measured.pose.widthMeters, 0.00001f)
            assertEquals(expected.aspect, measured.pose.aspect, 0.00001f)
            assertTrue(measured.pose.center.distanceTo(expected.center) < 0.00001f)
            assertTrue(measured.pose.right.distanceTo(expected.right) < 0.00005f)
            assertTrue(measured.pose.up.distanceTo(expected.up) < 0.00005f)
            assertTrue(measured.rmsErrorMeters < 0.00001f)
        }
    }

    @Test
    fun `moderate fingertip error is fitted to a physically rectangular image`() {
        val expected = PhotoPose(center, right, up, 0.073f, 1.33f)
        val measured = requiredAlignment(solvePhotoCorners(
            expected.point(0f, 1f) + Vec3(0.0015f, 0.0018f, -0.002f),
            expected.point(1f, 1f) + Vec3(-0.0011f, -0.0026f, 0.0012f),
            expected.point(1f, 0f) + Vec3(-0.0013f, -0.0011f, 0.0015f),
            viewer,
            expected.aspect,
        ))

        assertEquals(expected.widthMeters, measured.pose.widthMeters, 0.005f)
        assertTrue(measured.pose.center.distanceTo(center) < 0.005f)
        assertTrue(measured.pose.normal.dot(expected.normal) > 0.99f)
        assertEquals(0f, measured.pose.right.dot(measured.pose.up), 0.0001f)
        assertEquals(1f, measured.pose.right.lengthSquared(), 0.0001f)
        assertEquals(1f, measured.pose.up.lengthSquared(), 0.0001f)
        assertTrue(measured.rmsErrorMeters in 0.0003f..0.004f)
    }

    @Test
    fun `missing corners malformed triangles and reverse facing photos are rejected`() {
        val photo = PhotoPose(center, right, up, 0.073f, 1f)
        val bottomLeft = photo.point(0f, 1f)
        val bottomRight = photo.point(1f, 1f)
        val topRight = photo.point(1f, 0f)

        assertEquals(PhotoCornerFit.Rejected(PhotoCornerIssue.CORNERS_TOO_CLOSE),
            solvePhotoCorners(bottomLeft, bottomLeft, topRight, viewer, 1f))
        assertEquals(PhotoCornerFit.Rejected(PhotoCornerIssue.SHAPE_MISMATCH),
            solvePhotoCorners(bottomLeft, bottomRight, topRight + right * 0.07f, viewer, 1f))
        assertEquals(PhotoCornerFit.Rejected(PhotoCornerIssue.FACING_AWAY),
            solvePhotoCorners(topRight, bottomRight, bottomLeft, viewer, 1f))
        assertEquals(PhotoCornerFit.Rejected(PhotoCornerIssue.OUT_OF_REACH),
            fit(photo, Vec3(0f, 8f, 6f)))
        assertEquals(PhotoCornerFit.Rejected(PhotoCornerIssue.INVALID_MEASUREMENT),
            solvePhotoCorners(bottomLeft, bottomRight, topRight, viewer, Float.NaN))
    }

    private fun fit(photo: PhotoPose, viewer: Vec3): PhotoCornerFit = solvePhotoCorners(
        photo.point(0f, 1f), photo.point(1f, 1f), photo.point(1f, 0f), viewer, photo.aspect,
    )

    private fun requiredAlignment(fit: PhotoCornerFit): PhotoCornerFit.Aligned {
        assertTrue("Expected an aligned fit, got $fit", fit is PhotoCornerFit.Aligned)
        return fit as PhotoCornerFit.Aligned
    }
}

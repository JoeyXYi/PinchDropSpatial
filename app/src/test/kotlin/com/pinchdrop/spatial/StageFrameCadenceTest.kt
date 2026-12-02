package com.pinchdrop.spatial

import com.pinchdrop.spatial.StageFrameCadence.Phase.COLLECTING
import com.pinchdrop.spatial.StageFrameCadence.Phase.REVEALING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StageFrameCadenceTest {
    @Test
    fun `reports nearest rank percentiles when a phase ends`() {
        val cadence = StageFrameCadence()
        var timestamp = 0L
        assertNull(cadence.observe(timestamp, COLLECTING))
        for (interval in 1L..99L) {
            timestamp += interval
            assertNull(cadence.observe(timestamp, COLLECTING))
        }

        assertEquals(
            StageFrameCadence.Report(COLLECTING, 100, 100, 50, 95, 99, 100),
            cadence.observe(timestamp + 100, null),
        )
        assertNull(cadence.observe(timestamp + 120, null))
    }

    @Test
    fun `assigns a boundary interval to the phase that ran during it`() {
        val cadence = StageFrameCadence()
        cadence.observe(10, null)
        cadence.observe(100, COLLECTING)
        cadence.observe(120, COLLECTING)

        assertEquals(
            StageFrameCadence.Report(COLLECTING, 2, 2, 15, 20, 20, 20),
            cadence.observe(135, REVEALING),
        )
        assertEquals(
            StageFrameCadence.Report(REVEALING, 1, 1, 55, 55, 55, 55),
            cadence.observe(190, null),
        )
    }

    @Test
    fun `a pause discards partial data and excludes the foreground gap`() {
        val cadence = StageFrameCadence()
        cadence.observe(100, REVEALING)
        cadence.observe(150, REVEALING)
        cadence.reset()

        assertNull(cadence.observe(5_000, REVEALING))
        assertEquals(
            StageFrameCadence.Report(REVEALING, 1, 1, 12, 12, 12, 12),
            cadence.observe(5_012, null),
        )
    }

    @Test
    fun `interruptions and repeated timestamps cannot fill the fixed history`() {
        val cadence = StageFrameCadence(capacity = 3)
        cadence.observe(10, COLLECTING)
        cadence.observe(35, COLLECTING)
        cadence.observe(35, COLLECTING)
        cadence.observe(22, COLLECTING)
        cadence.observe(40, COLLECTING)
        cadence.observe(42, COLLECTING)

        assertEquals(
            StageFrameCadence.Report(COLLECTING, 3, 4, 2, 5, 5, 25),
            cadence.observe(43, null),
        )
    }
}

package com.pinchdrop.spatial

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SparkFrameGateTest {
    @Test
    fun `late pickup frames cannot reappear after starting a new gesture`() {
        val gate = SparkFrameGate()
        assertTrue(gate.observe(1))
        val previous = gate.generation
        assertFalse(gate.observe(1))
        assertTrue(gate.accepts(previous))

        assertTrue(gate.observe(2))
        assertFalse(gate.accepts(previous))
        assertTrue(gate.accepts(gate.generation))
    }

    @Test
    fun `switching models and closing reject in flight frames`() {
        val gate = SparkFrameGate()
        gate.observe(1)
        val beforeSwitch = gate.generation
        gate.invalidate()
        assertFalse(gate.accepts(beforeSwitch))

        val beforeClose = gate.generation
        gate.close()
        assertFalse(gate.accepts(beforeClose))
        assertFalse(gate.accepts(gate.generation))
    }
}

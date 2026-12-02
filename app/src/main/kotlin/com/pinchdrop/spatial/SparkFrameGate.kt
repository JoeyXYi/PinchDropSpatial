package com.pinchdrop.spatial

/** Main thread owns invalidation. The worker only checks whether its snapshot is still current. */
internal class SparkFrameGate {
    @Volatile
    var generation: Long = 0
        private set

    @Volatile
    private var closed = false
    private var revision = Long.MIN_VALUE

    fun observe(revision: Long): Boolean {
        if (this.revision == revision) return false
        this.revision = revision
        invalidate()
        return true
    }

    fun invalidate() {
        generation++
    }

    fun accepts(generation: Long): Boolean = !closed && this.generation == generation

    fun close() {
        closed = true
        invalidate()
    }
}

package com.pinchdrop.spatial

/** Measures the application's frame callbacks. Presentation and GPU timings come from the compositor. */
internal class StageFrameCadence(capacity: Int = 1_024) {
    enum class Phase { COLLECTING, REVEALING }

    data class Report(
        val phase: Phase,
        val samples: Int,
        val observed: Long,
        val p50Nanos: Long,
        val p95Nanos: Long,
        val p99Nanos: Long,
        val maxNanos: Long,
    )

    init {
        require(capacity > 0)
    }

    private val intervals = LongArray(capacity)
    private var phase: Phase? = null
    private var previousNanos = 0L
    private var nextIndex = 0
    private var samples = 0
    private var observed = 0L
    private var maxNanos = 0L

    fun observe(callbackNanos: Long, nextPhase: Phase?): Report? {
        val active = phase
        if (active != null && callbackNanos > previousNanos) {
            // The elapsed interval follows the work of the previous callback, including on exit.
            val interval = callbackNanos - previousNanos
            intervals[nextIndex] = interval
            nextIndex = (nextIndex + 1) % intervals.size
            samples = minOf(samples + 1, intervals.size)
            observed++
            maxNanos = maxOf(maxNanos, interval)
            previousNanos = callbackNanos
        }
        if (active == nextPhase) return null

        val report = if (active != null && samples > 0) summarize(active) else null
        reset()
        phase = nextPhase
        previousNanos = callbackNanos
        return report
    }

    /** Discard an interrupted window so time spent away is never counted. */
    fun reset() {
        phase = null
        previousNanos = 0L
        nextIndex = 0
        samples = 0
        observed = 0L
        maxNanos = 0L
    }

    private fun summarize(phase: Phase): Report {
        // Short phases fit in the ring. In a longer run, percentiles use the most recent samples.
        val sorted = intervals.copyOf(samples)
        sorted.sort()
        fun percentile(rank: Int): Long = sorted[((samples.toLong() * rank + 99) / 100).toInt() - 1]
        return Report(phase, samples, observed, percentile(50), percentile(95), percentile(99), maxNanos)
    }
}

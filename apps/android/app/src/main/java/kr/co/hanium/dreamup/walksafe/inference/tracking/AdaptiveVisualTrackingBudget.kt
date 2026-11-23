package kr.co.hanium.dreamup.walksafe.inference.tracking

/**
 * Selects a work-start budget from the cadence of admitted CPU images, not rendering calls.
 * This cannot preempt a native LK call. Source lifetime and image-quality gates remain separate.
 */
class AdaptiveVisualTrackingBudget {
    private val intervals = LongArray(WINDOW_SIZE)
    private var intervalCount = 0
    private var nextInterval = 0
    private var context: VisualFrameKey? = null
    private var previous: VisualFrameKey? = null
    private var selectedBudgetNs = DEFAULT_BUDGET_NS

    /** Clears cadence samples while retaining the accepted context floor against late callbacks. */
    @Synchronized
    fun reset() {
        intervals.fill(0L)
        intervalCount = 0
        nextInterval = 0
        previous = null
        selectedBudgetNs = DEFAULT_BUDGET_NS
    }

    /** Call once for every admitted frame, including frames without a detector result. */
    @Synchronized
    fun budgetForFrame(key: VisualFrameKey): Long {
        if (key.cameraTimestampNs <= 0L || key.frameId < 0L) return DEFAULT_BUDGET_NS
        val accepted = context
        if (accepted != null && (key.epoch < accepted.epoch ||
                (key.epoch == accepted.epoch && key.geometryVersion < accepted.geometryVersion))) {
            return DEFAULT_BUDGET_NS
        }
        if (accepted == null || key.epoch != accepted.epoch || key.geometryVersion != accepted.geometryVersion) {
            reset()
            context = key
        }
        val before = previous
        if (before == null) {
            previous = key
            return selectedBudgetNs
        }
        if (key.frameId <= before.frameId || key.cameraTimestampNs <= before.cameraTimestampNs) {
            return selectedBudgetNs
        }
        val interval = key.cameraTimestampNs - before.cameraTimestampNs
        previous = key
        intervals[nextInterval] = interval
        nextInterval = (nextInterval + 1) % WINDOW_SIZE
        intervalCount = minOf(intervalCount + 1, WINDOW_SIZE)
        // Long gaps still evict old samples, but 67/100ms frame drops cannot inflate cadence.
        val valid = intervals.take(intervalCount).filter { it in 1L..MAX_NOMINAL_INTERVAL_NS }.sorted()
        val sampleCount = if (valid.size < MIN_INTERVALS) valid.size + boundaryExcessCount() else valid.size
        selectedBudgetNs = if (sampleCount < MIN_INTERVALS) DEFAULT_BUDGET_NS else {
            // Any extra samples follow every sorted nominal interval and already yield the maximum allowance.
            val lowerQuartile = valid.getOrNull((sampleCount - 1) / 4)
            if (lowerQuartile == null) MAX_BUDGET_NS
            else (lowerQuartile * 3L / 10L).coerceIn(DEFAULT_BUDGET_NS, MAX_BUDGET_NS)
        }
        return selectedBudgetNs
    }

    private fun boundaryExcessCount(): Int {
        if (intervalCount < MIN_INTERVALS) return 0
        var sawShorter = false
        var excess = 0
        for (offset in 1..MIN_INTERVALS) {
            val interval = intervals[(nextInterval + WINDOW_SIZE - offset) % WINDOW_SIZE]
            if (interval < MAX_NOMINAL_INTERVAL_NS - BOUNDARY_JITTER_NS ||
                interval > MAX_NOMINAL_INTERVAL_NS + BOUNDARY_JITTER_NS) return 0
            if (interval < MAX_NOMINAL_INTERVAL_NS) sawShorter = true
            if (interval > MAX_NOMINAL_INTERVAL_NS) excess++
        }
        return if (sawShorter) excess else 0
    }

    private companion object {
        const val WINDOW_SIZE = 12
        const val MIN_INTERVALS = 6
        const val MAX_NOMINAL_INTERVAL_NS = 50_000_000L
        // 1µs is 0.002% of a 20Hz interval. Only six consecutive intervals straddling the
        // boundary qualify. The original capture timestamps and all freshness checks stay exact.
        const val BOUNDARY_JITTER_NS = 1_000L
        const val DEFAULT_BUDGET_NS = 5_000_000L
        const val MAX_BUDGET_NS = 10_000_000L
    }
}

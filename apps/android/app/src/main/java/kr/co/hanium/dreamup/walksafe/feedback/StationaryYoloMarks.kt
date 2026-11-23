package kr.co.hanium.dreamup.walksafe.feedback

/** Main-thread UI marks only. No motion assertion or authority over inference, distance or speech. */
internal class StationaryYoloMarks(val probe: NamedWarningProbe) {
    enum class Status { UNAVAILABLE, READY, OBSERVING, SEALED, EXPIRED, INVALIDATED, INCONCLUSIVE }

    private var window: NamedWarningProbe.Window? = null
    private var startMs = 0L
    private var state = Status.UNAVAILABLE

    fun status(current: NamedWarningProbe.Window?, now: Long): Status = reconcile(current, now)

    fun press(current: NamedWarningProbe.Window?, now: Long): Status {
        val wasObserving = state == Status.OBSERVING
        val status = reconcile(current, now)
        if (current == null || status == Status.UNAVAILABLE || (wasObserving && status != Status.OBSERVING)) return status
        when (status) {
            Status.READY, Status.INVALIDATED -> {
                if (now < current.startMs || now == Long.MAX_VALUE) return Status.UNAVAILABLE
                startMs = now
                state = Status.OBSERVING
            }
            Status.OBSERVING -> {
                // The action and frame clocks are quantized to ms. Exclude both action buckets;
                // schema 3 stores the inclusive interior, not inferred symptom onset.
                state = if (now - startMs >= 2 && probe.sealSymptom(current, startMs + 1, now - 1, 0, now) ==
                    NamedWarningProbe.SealResult.SEALED) Status.SEALED else Status.INCONCLUSIVE
            }
            else -> Unit // no retry within this window
        }
        return state
    }

    private fun reconcile(current: NamedWarningProbe.Window?, now: Long): Status {
        if (current == null) {
            window = null
            state = Status.UNAVAILABLE
            return state
        }
        if (current.epoch == null || probe.windowForSeal(current.panel, current.epoch) !== current) return Status.UNAVAILABLE
        if (current !== window) {
            window = current
            state = if (state == Status.OBSERVING) Status.INVALIDATED else Status.READY
        }
        if (state == Status.OBSERVING && (now < startMs || now - startMs > MAX_OBSERVATION_MS)) state = Status.EXPIRED
        return state
    }

    private companion object { const val MAX_OBSERVATION_MS = 15_000L }
}

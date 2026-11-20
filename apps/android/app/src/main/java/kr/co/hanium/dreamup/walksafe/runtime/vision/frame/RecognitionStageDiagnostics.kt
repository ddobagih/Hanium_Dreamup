package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

/** Fixed vocabulary only: no frames, identifiers, messages or model outputs. Diagnostic-only. */
internal enum class RecognitionStageReason {
    GENERATION_RETIRED, CAPTURE_MISMATCH, VISUAL_LEASE_DENIED, CAMERA_DENIED,
    SUBMISSION_REJECTED, INVOCATION_COMPLETED,
    METRIC_ONBOARDING, METRIC_RUNTIME_INACTIVE, METRIC_BACKGROUND, METRIC_CAMERA,
    METRIC_MOUNTING, METRIC_SOURCE_LEASE, METRIC_OUTPUT, METRIC_CLEANUP,
    METRIC_CAPABILITY, METRIC_STARTUP, METRIC_TRACKING, METRIC_FRAME, METRIC_DEPTH_GAP,
    PRIMARY_FEATURE, PRIMARY_INPUT, PRIMARY_UNAVAILABLE, PRIMARY_FRAME, PRIMARY_DUPLICATE,
    PRIMARY_BLOCKED, PRIMARY_AUXILIARY_COPY_BUSY, PRIMARY_BUSY, PRIMARY_PACING,
    PRIMARY_GEOMETRY, PRIMARY_SOURCE, PRIMARY_SUBMITTED, PRIMARY_COPY,
    PRIMARY_NATIVE_FLIGHT, PRIMARY_INVOKED, PRIMARY_NATIVE_FAILURE, PRIMARY_NATIVE_RETURNED,
    SAM_INPUT, SAM_LUMA, SAM_FEATURE, SAM_VISUAL_LEASE, SAM_CAPTURE,
    SAM_CONTEXT, SAM_CURRENT_SERVICE, SAM_PROCESSING_LEASE, SAM_TRACKING, SAM_QUALITY,
    SAM_PRIMARY_BUSY, SAM_COPY_BUSY, SAM_NO_SERVICE, SAM_SERVICE_BUSY, SAM_PACING,
    SAM_CROP, SAM_STOPPING, SAM_AUXILIARY_HOLD, SAM_STALE, SAM_FREEZE,
    SAM_RESERVATION, SAM_QUEUED, SAM_QUEUE_REJECTED, SAM_QUEUE_FAILURE,
    SAM_SUBMIT_ATTEMPT, SAM_ACCEPTED, SAM_REPLACED_PENDING, SAM_SUBMIT_STALE,
    SAM_SUBMIT_REJECTED, SAM_SUBMIT_FAILURE, SAM_COMPLETED, SAM_COMPLETION_RETIRED,
    SAM_COMPLETION_DUPLICATE, SAM_DISCARDED,

}
internal fun interface RecognitionStageDiagnostics {
    fun record(generation: Long, reason: RecognitionStageReason)
    companion object { val NONE = RecognitionStageDiagnostics { _, _ -> } }
}
/** One explicitly bound generation; retired callbacks cannot replace its counters. No per-frame IO. */
internal class RecognitionStageCounters(private val generation: Long) : RecognitionStageDiagnostics {
    private val counts = LongArray(RecognitionStageReason.entries.size)
    @Volatile private var active = true
    @Synchronized fun retire() { active = false }
    @Synchronized fun snapshot() = RecognitionStageSnapshot(generation,
        java.util.Collections.unmodifiableList(counts.toList()))
    @Synchronized override fun record(generation: Long, reason: RecognitionStageReason) {
        if (!active || generation != this.generation) return
        val n = counts[reason.ordinal]
        if (n < Long.MAX_VALUE) counts[reason.ordinal] = n + 1L
    }
    @Synchronized fun count(generation: Long, reason: RecognitionStageReason): Long =
        if (generation == this.generation) counts[reason.ordinal] else 0L
}

internal data class RecognitionStageSnapshot(val generation: Long, val counts: List<Long>)

/** Exactly one current bounded primitive array. JDI may read current/generation/counts field-only.
 * Only the real execution owner's generation setter retires it; observing never resets it. */
internal class RecognitionStageExport : RecognitionStageDiagnostics {
    @Volatile private var current = RecognitionStageCounters(0L)
    @Synchronized fun retireTo(generation: Long) {
        if (current.snapshot().generation == generation) return
        current.retire()
        current = RecognitionStageCounters(generation)
    }
    override fun record(generation: Long, reason: RecognitionStageReason) = current.record(generation, reason)
    fun snapshot(): RecognitionStageSnapshot = current.snapshot()
}

/** Sink failures never become admission failures. No logging, tasks, payload retention or IO. */
internal fun RecognitionStageDiagnostics.note(generation: Long, reason: RecognitionStageReason) {
    runCatching { record(generation, reason) }
}

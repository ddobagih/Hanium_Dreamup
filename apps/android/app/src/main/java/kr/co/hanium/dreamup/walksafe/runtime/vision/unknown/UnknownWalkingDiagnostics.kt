package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/** Classifications only: no exception text, paths, frames, credentials, guards or native queries. */
internal enum class UnknownWalkingDecision {
    REQUEST_INSTALLED, REQUEST_CLEARED_BY_START, REQUEST_SUPERSEDED,
    PROFILE_ENTER, PROFILE_RETURNED, PROFILE_THROW, PRE_CREATE,
    FACTORY_ENTER, CONTEXT_ENTER, CONTEXT_RETURNED, CONSTRUCTOR_ENTER,
    CONSTRUCTOR_RETURNED, CONSTRUCTOR_THROW, CONTEXT_THROW, FACTORY_RETURNED, FACTORY_THROW,
    ABANDON_NOT_CURRENT, ABANDON_CONFIG_MISSING, ABANDON_CANDIDATE_MISSING, ABANDON_JOINT_MISSING,
    START_ENTER, START_RETURNED, START_THROW, CALLBACK_NOT_OWNED, ADOPTED, ADOPTION_REJECTED,
    REQUEST_NOT_CURRENT, SOURCE_NOT_CURRENT, AUTHORITY_NOT_CURRENT, OWNER_CLOSING, FACTORY_RESERVATION_LOST,
    ADOPT_START_ERROR, ADOPT_INFO_MISSING, ADOPT_RUNTIME_MISMATCH, ADOPT_WORKLOAD_MISMATCH, ADOPT_SLOT_CHANGED,
    CLEAR_CANCEL_CALIBRATION, CLEAR_RELEASE_LOADING, CLEAR_EXPLICIT_COMPOSITION,
    CLEAR_PRIMARY_RELEASE, CLEAR_DETECTOR_CLOSE, CLEAR_TRANSFER, CLEAR_PAIR_MISSING,
    CLEAR_RUNTIME_ERROR, CLEAR_BUSY_EXPIRED, PREPARATION_THROW,
    CALIBRATION_ONLY_SKIP_WALKING,
}
internal enum class UnknownWalkingDetail {
    NONE, OTHER, GUIDANCE_START_REQUESTED, PAGE_CHANGED, BACKGROUNDED, WALK_TRANSITION, APP_PAUSED,
    ASSERTION, LINKAGE, VM_ERROR, OTHER_ERROR, ILLEGAL_ARGUMENT, ILLEGAL_STATE, SECURITY, OTHER_THROWABLE,
}
internal fun walkingFailure(error: Throwable): UnknownWalkingDetail = when (error) {
    is AssertionError -> UnknownWalkingDetail.ASSERTION
    is LinkageError -> UnknownWalkingDetail.LINKAGE
    is VirtualMachineError -> UnknownWalkingDetail.VM_ERROR
    is Error -> UnknownWalkingDetail.OTHER_ERROR
    is SecurityException -> UnknownWalkingDetail.SECURITY
    is IllegalArgumentException -> UnknownWalkingDetail.ILLEGAL_ARGUMENT
    is IllegalStateException -> UnknownWalkingDetail.ILLEGAL_STATE
    else -> UnknownWalkingDetail.OTHER_THROWABLE
}
internal fun walkingCancellation(reason: String): UnknownWalkingDetail = when (reason) {
    "guidance_start_requested" -> UnknownWalkingDetail.GUIDANCE_START_REQUESTED
    "page_changed" -> UnknownWalkingDetail.PAGE_CHANGED
    "backgrounded" -> UnknownWalkingDetail.BACKGROUNDED
    "walk_transition" -> UnknownWalkingDetail.WALK_TRANSITION
    "app_paused" -> UnknownWalkingDetail.APP_PAUSED
    else -> UnknownWalkingDetail.OTHER
}

/** Latest 64 actual decision points per owner. Snapshot is not an authority/currentness predicate.
 * A request ID is allocated only for newly installed intent, not each capture wrapper.
 * Sequence order is recorder commit order, NOT cross-thread wall time. */
internal class UnknownWalkingDiagnostics {
    private data class Row(val sequence: Long, val request: Long, val generation: Long,
        val decision: UnknownWalkingDecision, val detail: UnknownWalkingDetail)
    private val rows = arrayOfNulls<Row>(64)
    private var sequence = 0L
    private var size = 0
    private var next = 0
    val ownerId = ownerSequence.incrementAndGet()
    init { latest = WeakReference(this) }
    @Synchronized fun record(request: Long, generation: Long, decision: UnknownWalkingDecision,
        detail: UnknownWalkingDetail = UnknownWalkingDetail.NONE) {
        if (sequence == Long.MAX_VALUE) return
        rows[next] = Row(++sequence, request, generation, decision, detail)
        next = (next + 1) % rows.size
        if (size < rows.size) size++
    }
    @Synchronized fun exportText(): String = buildString {
        append("SAM_WALK_DECISIONS_V1\towner=").append(ownerId)
        append("\tcapacity=64\toverwritten=").append(sequence - size).append('\n')
        append("sequence\trequest\tsourceGeneration\tdecision\tdetail\n")
        for (i in 0 until size) {
            val row = requireNotNull(rows[(next - size + rows.size + i) % rows.size])
            append(row.sequence).append('\t').append(row.request).append('\t').append(row.generation)
            append('\t').append(row.decision.name).append('\t').append(row.detail.name).append('\n')
        }
    }
    companion object {
        private val ownerSequence = AtomicLong()
        @Volatile private var latest = WeakReference<UnknownWalkingDiagnostics>(null)
        fun latestText(): String = latest.get()?.exportText() ?: "SAM_WALK_DECISIONS_V1\towner=absent\n"
    }
}

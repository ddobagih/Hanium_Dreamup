package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import java.util.concurrent.atomic.AtomicBoolean
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken

internal enum class End { RAW_NOT_FRESH, AR_CLOCK, SLOT_GUARD, SLOT_READY, CALIBRATION, RETIRED, ROI,
    MASK_MISSING, MASK_AMBIGUOUS, CONFLICTING_SURFACE, TOO_FEW_SUPPORT, AXIS_COVERAGE, NO_CLIQUE, MEASURED, SCAN_COMPLETE }

/** One opt-in active recognition-panel interval. UI owns opening and retirement. */
internal class DisplayDistanceProbe {
    internal class Window(val panel: Long, val epoch: WalkRuntimeEpoch, val startedNs: Long, val id: Long)
    internal class Row(val ordinal: Long, val offsetNs: Long, val words: IntArray)
    // One immutable publication: the reader must rebind this exact reference before printing.
    internal class Export(val windowId: Long, val startedNs: Long, val total: Long, val rows: Array<Row?>)

    private var nextWindowId = 0L
    @Volatile private var window: Window? = null
    @Volatile private var export: Export? = null

    @Synchronized fun observe(panel: Long, epoch: WalkRuntimeEpoch, nowNs: Long) {
        if (window?.let { it.panel == panel && it.epoch == epoch } == true) return
        val next = Window(panel, epoch, nowNs, ++nextWindowId)
        export = Export(next.id, nowNs, 0, arrayOfNulls(CAPACITY))
        window = next
    }

    @Synchronized fun retire() {
        export = null
        window = null
    }

    // Read once at capture claim, never reconstruct membership on completion.
    fun bind(panel: Long, epoch: WalkRuntimeEpoch): Window? =
        window?.takeIf { it.panel == panel && it.epoch == epoch }

    @Synchronized fun begin(binding: Window?, token: FastSamFrameToken): DistanceCut? {
        if (binding == null || window !== binding || token.capturedElapsedNs < binding.startedNs) return null
        val before = export ?: return null
        if (before.total == Long.MAX_VALUE) return null
        val ordinal = before.total + 1
        val index = ((ordinal - 1) % CAPACITY).toInt()
        val offset = token.capturedElapsedNs - binding.startedNs
        val rows = before.rows.copyOf()
        rows[index] = Row(ordinal, offset, IntArray(15) { -1 })
        export = Export(binding.id, binding.startedNs, ordinal, rows)
        return DistanceCut(token) { words -> commit(binding, index, ordinal, offset, words) }
    }

    @Synchronized private fun commit(binding: Window, index: Int, ordinal: Long, offset: Long, words: IntArray) {
        if (window !== binding) return
        val before = export ?: return
        if (before.rows[index]?.ordinal != ordinal) return
        val rows = before.rows.copyOf()
        rows[index] = Row(ordinal, offset, words)
        export = Export(binding.id, binding.startedNs, before.total, rows)
    }

    fun snapshot(): List<IntArray> = export?.rows?.filterNotNull()?.sortedBy { it.ordinal }
        ?.map { it.words.clone() }.orEmpty()

    private companion object { const val CAPACITY = 16 }
}

internal class DistanceCut(val token: FastSamFrameToken, private val export: ((IntArray) -> Unit)? = null) {
    @Volatile var slot: End? = null
        private set
    val grouped = Counts()
    val advisory = Counts()
    private val advisoryClaimed = AtomicBoolean(false)
    // Only a clone is published; no writer mutates an exported row.
    private val committed = export?.let { IntArray(15) { -1 } }

    fun claimAdvisory() = advisoryClaimed.compareAndSet(false, true)

    @Synchronized fun recordSlot(end: End) {
        if (slot != null) return
        slot = end
        committed?.let { it[0] = end.ordinal; export?.invoke(it.clone()) }
    }

    @Synchronized fun publishGrouped() {
        val c = grouped
        if (c.end == null) return
        committed?.let {
            it[1] = c.end.code; it[2] = c.reliable; it[3] = c.projected
            for (i in c.rows.indices) { it[4 + i] = c.rows[i]; it[7 + i] = c.rowEnd[i].code }
            export?.invoke(it.clone())
        }
    }

    @Synchronized fun publishAdvisory() {
        val c = advisory
        if (c.end == null) return
        committed?.let {
            it[10] = c.end.code; it[11] = c.reliable; it[12] = c.inside; it[13] = c.support
            export?.invoke(it.clone())
        }
    }

    private val End?.code get() = this?.ordinal ?: -1

    class Counts {
        var reliable = -1
        var projected = -1
        var inside = -1
        var support = -1
        var end: End? = null
        val rows = IntArray(3) { -1 }
        val rowEnd = arrayOfNulls<End>(3)
    }
}

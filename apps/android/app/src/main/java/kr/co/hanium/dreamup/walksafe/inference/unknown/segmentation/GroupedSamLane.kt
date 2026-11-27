package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation

import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.RecognitionStageReason

internal data class GroupedSamPanel(val id: Long, val current: () -> Boolean)

/** Display-only worker: one process-wide flight, no queued inputs. */
internal class GroupedSamLane(private val nowNs: () -> Long, private val executor: Executor = worker) {
    private class Publication(val panel: Long, val capturedNs: Long, val cameraNs: Long,
        val current: () -> Boolean, val result: GroupedSamDisplay, val note: (RecognitionStageReason) -> Unit) {
        val displayed = AtomicBoolean(false)
    }
    private val lock = Any()
    private var revision = 0L
    @Volatile private var latest: Publication? = null

    fun clear() = synchronized(lock) { revision++; latest = null }

    fun display(panel: Long, currentCameraNs: Long): GroupedSamDisplay? {
        val p = latest ?: return null
        if (p.panel != panel || p.cameraNs > currentCameraNs || !fresh(p.capturedNs)) return null
        if (!runCatching(p.current).getOrDefault(false) || latest !== p || !fresh(p.capturedNs)) return null
        if (p.result.count > 0 && p.displayed.compareAndSet(false, true)) p.note(RecognitionStageReason.SAM_GROUP_DISPLAYED)
        return p.result
    }

    fun offer(panel: Long, input: GroupedSamInput, current: () -> Boolean, note: (RecognitionStageReason) -> Unit) {
        val token = input.capture.token
        if (!fresh(token.capturedElapsedNs) || !current()) { note(RecognitionStageReason.SAM_GROUP_RETIRED); return }
        val id = synchronized(lock) {
            if (!inFlight.compareAndSet(false, true)) { note(RecognitionStageReason.SAM_GROUP_BUSY); return }
            revision
        }
        note(RecognitionStageReason.SAM_GROUP_OFFERED)
        try {
            executor.execute {
                try {
                    val started = nowNs()
                    fun sourceCurrent() = revisionIsCurrent(id) && fresh(token.capturedElapsedNs) && current()
                    fun withinBudget() = nowNs() - started in 0L..WORK_NS
                    if (!sourceCurrent()) { note(RecognitionStageReason.SAM_GROUP_RETIRED); return@execute }
                    val output = GroupedSamAdapter.display(input) { withinBudget() && fresh(token.capturedElapsedNs) }
                    if (!sourceCurrent()) { note(RecognitionStageReason.SAM_GROUP_RETIRED); return@execute }
                    if (output == null || !withinBudget()) { note(RecognitionStageReason.SAM_GROUP_BUDGET); return@execute }
                    val installed = synchronized(lock) {
                        if (revision != id || (latest?.capturedNs ?: -1L) > token.capturedElapsedNs) false
                        else {
                            latest = Publication(panel, token.capturedElapsedNs, token.cameraTimestampNs, current, output, note)
                            true
                        }
                    }
                    note(if (installed) RecognitionStageReason.SAM_GROUP_COMPLETED else RecognitionStageReason.SAM_GROUP_RETIRED)
                } catch (_: RuntimeException) {
                    note(RecognitionStageReason.SAM_GROUP_FAILURE)
                } finally { inFlight.set(false) }
            }
        } catch (_: RuntimeException) {
            inFlight.set(false)
            note(RecognitionStageReason.SAM_GROUP_FAILURE)
        }
    }

    private fun revisionIsCurrent(id: Long) = synchronized(lock) { revision == id }
    private fun fresh(capturedNs: Long) = nowNs() - capturedNs in 0L..MAX_CAPTURE_AGE_MS * 1_000_000L

    companion object {
        const val MAX_CAPTURE_AGE_MS = 2_000L
        private const val WORK_NS = 100_000_000L
        private val inFlight = AtomicBoolean(false)
        private val worker = Executors.newSingleThreadExecutor { work ->
            Thread(work, "walksafe-grouped-SAM-display").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }
    }
}

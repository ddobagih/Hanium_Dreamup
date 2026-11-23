package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class GroupedSamPanel(val id: Long, val current: () -> Boolean)

/** No queue behind an active flight; no camera, inference, warning or feedback ports. */
internal class GroupedSamLane(private val nowNs: () -> Long, private val executor: Executor = worker) {
    private class Publication(val panel: Long, val captured: Long, val cameraNs: Long,
        val current: () -> Boolean, val result: GroupedSamDisplay)
    private val lock = Any()
    private var revision = 0L
    @Volatile private var latest: Publication? = null

    fun clear() = synchronized(lock) { revision++; latest = null }

    fun display(panel: Long, cameraTimestampNs: Long): GroupedSamDisplay? {
        val p = latest ?: return null
        if (p.panel != panel || p.cameraNs > cameraTimestampNs || !fresh(p.captured)) return null
        return p.result.takeIf { runCatching(p.current).getOrDefault(false) && latest === p && fresh(p.captured) }
    }

    fun offer(panel: Long, input: GroupedSamInput, current: () -> Boolean) {
        val token = input.frozen.token
        val id = synchronized(lock) {
            if (!fresh(token.capturedElapsedNs) || !inFlight.compareAndSet(false, true)) return
            revision
        }
        try {
            executor.execute {
                try {
                    val start = nowNs()
                    fun withinBudget() = fresh(token.capturedElapsedNs) && nowNs() - start in 0L..WORK_NS
                    if (!withinBudget() || !current()) return@execute
                    val output = GroupedSamAdapter.display(input, ::withinBudget) ?: return@execute
                    if (!withinBudget() || !current()) return@execute
                    synchronized(lock) {
                        if (revision == id && withinBudget() && (latest?.captured ?: -1L) <= token.capturedElapsedNs) {
                            latest = Publication(panel, token.capturedElapsedNs, token.cameraTimestampNs, current, output)
                        }
                    }
                } catch (_: RuntimeException) {
                    // Optional display failure never enters primary/SAM error handling.
                } finally { inFlight.set(false) }
            }
        } catch (_: RuntimeException) { inFlight.set(false) }
    }

    private fun fresh(capturedNs: Long) = nowNs() - capturedNs in 0L..MAX_AGE_NS

    companion object {
        const val MAX_CAPTURE_AGE_MS = 2_000L
        // Logical deadline; input caps also bound the synchronous donor grouping call.
        private const val MAX_AGE_NS = MAX_CAPTURE_AGE_MS * 1_000_000L
        private const val WORK_NS = 100_000_000L
        private val inFlight = AtomicBoolean(false)
        private val worker = Executors.newSingleThreadExecutor { work ->
            Thread(work, "E7-grouped-SAM-display").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }
    }
}

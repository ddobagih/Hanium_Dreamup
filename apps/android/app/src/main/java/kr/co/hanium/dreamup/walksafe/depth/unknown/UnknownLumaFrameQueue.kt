package kr.co.hanium.dreamup.walksafe.depth.unknown

import java.util.concurrent.RejectedExecutionException

/** A short-lock queue. Processing, producer monitors and discard callbacks run outside it. */
internal class UnknownLumaFrameQueue<T>(private val maximumFrames: Int) {
    private val lock = Any()
    private val pending = ArrayDeque<T>()
    private var accepting = true
    private var drainScheduled = false

    init { require(maximumFrames in 1..32) }
    val isAccepting: Boolean get() = synchronized(lock) { accepting }
    val pendingCount: Int get() = synchronized(lock) { pending.size }

    /** [schedule] posts to the tail of the shared owner lane; it must not run inline. */
    fun enqueue(frame: T, schedule: (() -> Unit) -> Unit,
        process: (T) -> Unit, discard: (T) -> Unit): Boolean {
        var startDrain = false
        val evicted = synchronized(lock) {
            if (!accepting) return false
            val old = if (pending.size == maximumFrames) pending.removeFirst() else null
            pending.addLast(frame)
            if (!drainScheduled) { drainScheduled = true; startDrain = true }
            old
        }
        evicted?.let(discard)
        if (startDrain) postDrain(schedule, process, discard)
        return true
    }

    fun invalidate(discard: (T) -> Unit) {
        val old = synchronized(lock) {
            accepting = false
            pending.toList().also { pending.clear() }
        }
        old.forEach(discard)
    }

    private fun postDrain(schedule: (() -> Unit) -> Unit, process: (T) -> Unit, discard: (T) -> Unit,
        continuation: Boolean = false) {
        try {
            schedule { drainOne(schedule, process, discard) }
        } catch (error: RuntimeException) {
            invalidate(discard)
            // A shut-down lane can reject the repost after drainOne decided more work was pending.
            // The producer handles initial submission failures, but is no longer on this stack.
            if (continuation && error is RejectedExecutionException) {
                synchronized(lock) { drainScheduled = false }
                return
            }
            throw error
        }
    }

    private fun drainOne(schedule: (() -> Unit) -> Unit, process: (T) -> Unit, discard: (T) -> Unit) {
        val frame = synchronized(lock) {
            if (!accepting || pending.isEmpty()) { drainScheduled = false; return }
            pending.removeFirst()
        }
        try { process(frame) } catch (error: RuntimeException) {
            discard(frame)
            invalidate(discard)
            synchronized(lock) { drainScheduled = false }
            throw error
        }
        val more = synchronized(lock) {
            (accepting && pending.isNotEmpty()).also { if (!it) drainScheduled = false }
        }
        // Keep this queue's one reservation across turns, but let already queued named work run.
        if (more) postDrain(schedule, process, discard, continuation = true)
    }
}

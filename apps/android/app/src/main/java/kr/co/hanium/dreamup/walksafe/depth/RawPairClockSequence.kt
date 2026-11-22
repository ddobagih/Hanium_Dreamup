package kr.co.hanium.dreamup.walksafe.depth

import java.util.concurrent.atomic.AtomicLongArray

/** Debug-only RawPair transition recorder, serialized by the provider monitor. */
internal class RawPairClockSequence {
    // Header: schema, commit, seen, matched, rejected, raw missing, confidence missing,
    // skipped frame, retained rows, sealed, first timestamp-reject ordinal, pre evictions, pre rows.
    // The sealed cut is immutable; counts are as of that cut, not lifetime totals.
    private val words = AtomicLongArray(HEADER + (PRE + AFTER) * ROW).apply { set(0, 2L) }
    private var frame = 0L
    private var cpu = 0L
    private var previousRaw = 0L
    private var previousConfidence = 0L
    private var previousFrame = 0L
    private var previousCpu = 0L
    private var cursor = 0
    private var afterRows = 0

    fun begin(frameTime: Long, cpuTime: Long?): Boolean {
        if (afterRows == AFTER) return false
        words.incrementAndGet(1)
        if (frameTime <= 0L || frameTime == frame) {
            words.incrementAndGet(7)
            end()
            return false
        }
        frame = frameTime
        cpu = cpuTime ?: 0L
        words.incrementAndGet(2)
        return true
    }

    fun missingRaw() { words.incrementAndGet(5) }
    fun missingConfidence() { words.incrementAndGet(6) }
    fun end() { words.incrementAndGet(1) }

    fun compared(raw: Long, confidence: Long, rw: Int, rh: Int, cw: Int, ch: Int, matches: Boolean) {
        words.incrementAndGet(if (matches) 3 else 4)
        val ordinal = words.get(2)
        // The result comes from the unchanged comparator. These are its first two predicates;
        // shape-only rejects belong in the context but must not start the timestamp window.
        if (words.get(10) == 0L && !matches && (raw <= 0L || confidence != raw)) words.set(10, ordinal)
        val slot = if (words.get(10) != 0L) {
            PRE + afterRows++
        } else {
            if (words.get(12) < PRE) words.incrementAndGet(12) else words.incrementAndGet(11)
            cursor.also { cursor = (cursor + 1) % PRE }
        }
        val start = HEADER + slot * ROW
        val flags = bit(rw > 0, 0) or bit(rh > 0, 1) or bit(rw == cw, 2) or bit(rh == ch, 3) or
            bit(matches, 4) or bit(raw > 0L, 5) or bit(confidence > 0L, 6) or bit(cpu > 0L, 7) or
            bit(raw == frame, 8) or bit(confidence == frame, 9) or bit(cpu > 0L && confidence == cpu, 10) or
            bit(cpu > 0L && raw == cpu, 11) or bit(cpu > 0L && frame == cpu, 12)
        words.set(start, ordinal)
        words.set(start + 1, difference(confidence, raw))
        words.set(start + 2, difference(raw, previousRaw))
        words.set(start + 3, difference(confidence, previousConfidence))
        words.set(start + 4, difference(frame, previousFrame))
        words.set(start + 5, difference(cpu, previousCpu))
        words.set(start + 6, flags)
        previousRaw = raw
        previousConfidence = confidence
        previousFrame = frame
        previousCpu = cpu
        words.set(8, words.get(12) + afterRows)
        if (afterRows == AFTER) words.set(9, 1L)
    }

    private fun bit(value: Boolean, shift: Int): Long = if (value) 1L shl shift else 0L
    private fun difference(current: Long, previous: Long): Long =
        if (current > 0L && previous > 0L) current - previous else Long.MIN_VALUE

    private companion object {
        const val HEADER = 13
        const val PRE = 8
        const val AFTER = 24 // trigger and 23 subsequent executed comparisons
        const val ROW = 7
    }
}

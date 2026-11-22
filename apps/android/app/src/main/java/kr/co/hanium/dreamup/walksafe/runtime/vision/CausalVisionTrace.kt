package kr.co.hanium.dreamup.walksafe.runtime.vision

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

internal enum class VisionCause {
    SAM_CONTEXT_CREATED, SAM_CONTEXT_CLEARED, SAM_SUBMIT, SAM_ADMISSION, SAM_COMPLETION,
    YOLO_ATTEMPT, YOLO_GENERATION, YOLO_NATIVE_BLOCKED, YOLO_GEOMETRY, YOLO_EPOCH, YOLO_CAMERA,
    YOLO_AUTHORITY, YOLO_INSTALLED, YOLO_SOURCE_REJECTED,
    LEASE_RESERVED, LEASE_CLEARED, LEASE_EXPIRED, LEASE_EVICTED, LEASE_RELEASED,
    LEASE_MISSING, LEASE_WRONG_KEY, LEASE_NO_HISTORY, LEASE_NOT_PENDING, LEASE_SOURCE_ABSENT,
    LEASE_AGE, LEASE_NEWER_SOURCE, LEASE_PUBLISHED,
    RESET_BEGIN, RESET_GEOMETRY, DISPLAY_GEOMETRY_APPLIED, DISPLAY_GEOMETRY_SKIPPED,
}

/** Exact-Activity field export. Fixed primitive records; no app-side drain, I/O, or task. */
internal class CausalVisionTrace(private val clock: () -> Long, capacity: Int) {
    private val writer = ReentrantLock()
    private val ids = AtomicLong()
    private val contentionDrops = AtomicLong()
    private val observerDrops = AtomicLong()
    @Volatile private var overwritten = 0L
    @Volatile private var committed = 0L
    private val slots = Array(capacity.coerceIn(1, 4096)) { Slot() }

    private class Slot {
        @Volatile var start = 0L
        @Volatile var end = 0L
        var elapsedMs = 0L
        var kind = 0
        var id = 0L
        var generation = 0L
        var arGeneration = 0L
        var a = 0L
        var b = 0L
        var c = 0L
        var d = 0L
    }

    fun nextId(): Long = ids.incrementAndGet()

    fun record(kind: VisionCause, id: Long = 0, generation: Long = -1, arGeneration: Long = -1,
               a: Long = 0, b: Long = 0, c: Long = 0, d: Long = 0) {
        if (!writer.tryLock()) { contentionDrops.incrementAndGet(); return }
        try {
            val now = clock()
            val seq = committed + 1
            val slot = slots[((seq - 1) % slots.size).toInt()]
            slot.start = seq
            slot.end = 0
            slot.elapsedMs = now
            slot.kind = kind.ordinal
            slot.id = id
            slot.generation = generation
            slot.arGeneration = arGeneration
            slot.a = a; slot.b = b; slot.c = c; slot.d = d
            slot.end = seq
            if (seq > slots.size) overwritten++
            committed = seq
        } catch (_: RuntimeException) {
            observerDrops.incrementAndGet()
        } finally {
            writer.unlock()
        }
    }
}

internal enum class VisionResetOrigin { OTHER_CLEANUP, AR_CALLBACK, SURFACE, PAUSE, MOUNTING, AUXILIARY_OWNER, CONTEXT_REBIND, RUNTIME_CLEANUP }

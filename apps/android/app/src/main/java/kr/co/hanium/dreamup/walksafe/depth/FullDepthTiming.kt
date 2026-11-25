package kr.co.hanium.dreamup.walksafe.depth

import java.io.Closeable
import kr.co.hanium.dreamup.walksafe.device.RuntimeMetricPreflightPolicy.MAX_VALID_DISTANCE_METERS
import kr.co.hanium.dreamup.walksafe.device.RuntimeMetricPreflightPolicy.MIN_VALID_DISTANCE_METERS

/** The branch requesting Full Depth; this does not claim any object's need for Full pixels. */
enum class FullDepthRequestPurpose {
    RAW_UNAVAILABLE_FALLBACK,
    RAW_AVAILABLE_SUPPLEMENT,
    RAW_UNUSABLE_FALLBACK,
    PREFLIGHT_PRIMARY,
}

/** Durations only, never frame/CPU/capture timestamps. Null means that phase was not measured. */
data class FullDepthTiming(
    val purpose: FullDepthRequestPurpose,
    val acquisitionDurationNs: Long?,
    val acquisitionSucceeded: Boolean,
    val conversionDurationNs: Long?,
    val conversionSucceeded: Boolean?,
    val closeDurationNs: Long?,
    val closeSucceeded: Boolean?,
) {
    val conversionAndCloseDurationNs: Long?
        get() = conversionDurationNs?.let { conversion -> closeDurationNs?.let { conversion + it } }
}

/** Sampled debug telemetry only. Pixel-range counts do not imply a current or object-level measurement. */
internal fun DepthFrameSnapshot.fullDepthDiagnostic(timing: FullDepthTiming?): String {
    val full = fullDepth
    val count = if (full == null) 0 else full.width * full.height
    var zero = 0
    var inRange = 0
    var min = Int.MAX_VALUE
    var max = 0
    if (full != null) {
        for (i in 0 until count) {
            val mm = full.millimeters[i]
            if (mm == 0) zero++
            if (mm > 0) min = minOf(min, mm)
            max = maxOf(max, mm)
            if (mm / 1_000.0 in MIN_VALID_DISTANCE_METERS..MAX_VALID_DISTANCE_METERS) inRange++
        }
    }
    val state = when {
        timing == null -> "NOT_REQUESTED"
        !timing.acquisitionSucceeded -> "ACQUIRE_FAILED"
        full == null -> "COPY_FAILED"
        !hasFreshFullDepth -> "UNALIGNED"
        zero == count -> "ALL_ZERO"
        inRange == 0 -> "OUT_OF_RANGE"
        else -> "IN_RANGE"
    }
    val pixels = if (full == null) "MISSING"
        else "count:$count,zero:$zero,min_mm:${if (min == Int.MAX_VALUE) 0 else min},max_mm:$max"
    return "full_request=${timing?.purpose?.name ?: "NONE"} full_acquired=${timing?.acquisitionSucceeded == true} " +
        "full_state=$state full_in_range_samples=$inRange full_pixels=$pixels"
}

/** One optional Full attempt. Observer/clock failures cannot change acquisition or ownership. */
internal class FullDepthTimingCapture(
    private val purpose: FullDepthRequestPurpose,
    private val clockNs: () -> Long,
    private val observer: (FullDepthTiming) -> Unit,
) {
    private var acquisitionDurationNs: Long? = null
    private var acquisitionSucceeded = false
    private var conversionDurationNs: Long? = null
    private var conversionSucceeded: Boolean? = null
    private var closeDurationNs: Long? = null
    private var closeSucceeded: Boolean? = null
    private var reported = false

    fun <T> acquire(block: () -> T): T {
        val started = readClock()
        try {
            return block().also { acquisitionSucceeded = true }
        } finally {
            acquisitionDurationNs = elapsedSince(started)
            if (!acquisitionSucceeded) report()
        }
    }

    fun <T> convert(block: () -> T): T {
        val started = readClock()
        conversionSucceeded = false
        try {
            return block().also { conversionSucceeded = true }
        } finally {
            conversionDurationNs = elapsedSince(started)
        }
    }

    fun close(block: () -> Unit) {
        val started = readClock()
        closeSucceeded = false
        try {
            block()
            closeSucceeded = true
        } finally {
            closeDurationNs = elapsedSince(started)
            report()
        }
    }

    /** Kotlin use preserves the original failure with a close failure suppressed. */
    fun <T : AutoCloseable, R> useAndClose(resource: T, block: (T) -> R): R =
        Closeable { close { resource.close() } }.use { block(resource) }

    private fun readClock(): Long? = runCatching { clockNs() }.getOrNull()

    private fun elapsedSince(started: Long?): Long? {
        val ended = readClock()
        return if (started == null || ended == null) null else (ended - started).takeIf { it >= 0L }
    }

    private fun report() {
        if (reported) return
        reported = true
        runCatching {
            observer(FullDepthTiming(purpose, acquisitionDurationNs, acquisitionSucceeded,
                conversionDurationNs, conversionSucceeded, closeDurationNs, closeSucceeded))
        }
    }
}

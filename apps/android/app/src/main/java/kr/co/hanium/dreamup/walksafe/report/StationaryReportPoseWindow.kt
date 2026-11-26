package kr.co.hanium.dreamup.walksafe.report

/** Capture only after a tracked AR camera has held the same position; never a walk-readiness grant. */
internal class StationaryReportPoseWindow {
    private var sinceNanos = 0L
    private var previousNanos = 0L
    private var x = 0f
    private var y = 0f
    private var z = 0f

    fun reset() { sinceNanos = 0L; previousNanos = 0L }

    fun observe(atNanos: Long, tx: Float, ty: Float, tz: Float): Boolean {
        if (atNanos <= 0L || !tx.isFinite() || !ty.isFinite() || !tz.isFinite()) {
            reset()
            return false
        }
        if (atNanos == previousNanos) return false
        val dx = tx - x
        val dy = ty - y
        val dz = tz - z
        if (sinceNanos == 0L || atNanos - previousNanos !in 1L..MAX_FRAME_GAP_NS ||
            dx * dx + dy * dy + dz * dz > MAX_DISPLACEMENT_SQUARED_M
        ) {
            sinceNanos = atNanos
            x = tx
            y = ty
            z = tz
        }
        previousNanos = atNanos
        return atNanos - sinceNanos >= MINIMUM_HOLD_NS
    }

    private companion object {
        const val MAX_FRAME_GAP_NS = 250_000_000L
        const val MINIMUM_HOLD_NS = 600_000_000L
        const val MAX_DISPLACEMENT_SQUARED_M = 0.01f // 10 cm
    }
}

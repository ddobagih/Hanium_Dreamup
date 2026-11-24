package kr.co.hanium.dreamup.walksafe

import kr.co.hanium.dreamup.walksafe.inference.AdaptiveInferencePacingPolicy
import kr.co.hanium.dreamup.walksafe.inference.InferenceLoadObservation
import kr.co.hanium.dreamup.walksafe.inference.InferencePacingReason
import kr.co.hanium.dreamup.walksafe.inference.InferencePacingSnapshot
import kr.co.hanium.dreamup.walksafe.inference.InferencePacingTicket

internal enum class CameraAuxiliaryAdmission {
    REGULAR, LOAD_RECOVERY, THERMAL_HOLD, PRIMARY_HOLD;

    val canSubmit: Boolean get() = this == REGULAR || this == LOAD_RECOVERY
}

/** A home no-check probe may share a congested lane; never bypass heat or stale primary work. */
internal fun cameraAuxiliaryAdmission(
    primary: InferencePacingSnapshot,
    noDeviceCheck: Boolean,
    thermalNow: Boolean?,
): CameraAuxiliaryAdmission {
    if (noDeviceCheck && (thermalNow == true || primary.thermalHoldActive)) return CameraAuxiliaryAdmission.THERMAL_HOLD
    if (!primary.auxiliaryHoldActive) return CameraAuxiliaryAdmission.REGULAR
    return if (noDeviceCheck && thermalNow == false && primary.overFreshnessBudget == false &&
        primary.reason != InferencePacingReason.INVALID_TIMING && primary.observedLoadPressure > 0.0
    ) CameraAuxiliaryAdmission.LOAD_RECOVERY else CameraAuxiliaryAdmission.PRIMARY_HOLD
}

/** A service's terminal callback can release only its own admitted frame, including after pause. */
internal class CameraAuxiliaryPacing {
    private val pacing = AdaptiveInferencePacingPolicy()
    private var epoch: Long? = null
    private var flight: Flight? = null
    private var lastStartedAtMs = -1L
    private data class Flight(val epoch: Long, val frame: Long, val ticket: InferencePacingTicket, val recovery: Boolean)

    @Synchronized fun begin(serviceEpoch: Long, intervalMs: Long? = null) {
        flight?.let { pacing.cancel(it.ticket) }
        epoch = serviceEpoch
        flight = null
        lastStartedAtMs = -1L
        pacing.reset()
        intervalMs?.let(pacing::configureMinimumInterval)
    }

    @Synchronized fun isDue(serviceEpoch: Long, nowMs: Long): Boolean =
        epoch == serviceEpoch && flight == null && pacing.isDue(nowMs)

    @Synchronized fun tryStart(serviceEpoch: Long, frameId: Long, capturedAtMs: Long,
        admission: CameraAuxiliaryAdmission = CameraAuxiliaryAdmission.REGULAR): Boolean {
        if (epoch != serviceEpoch || flight != null || !admission.canSubmit) return false
        val recovery = admission == CameraAuxiliaryAdmission.LOAD_RECOVERY
        if (recovery && lastStartedAtMs >= 0 && capturedAtMs - lastStartedAtMs < LOAD_RECOVERY_INTERVAL_MS) return false
        val ticket = pacing.tryStart(capturedAtMs) ?: return false
        flight = Flight(serviceEpoch, frameId, ticket, recovery)
        lastStartedAtMs = capturedAtMs
        return true
    }

    /** Owns the native lane until that recovery frame returns/discards; do not overlap it with YOLO. */
    @Synchronized fun holdsPrimaryForRecovery(): Boolean = flight?.recovery == true

    @Synchronized fun complete(serviceEpoch: Long, frameId: Long, nowMs: Long,
        inferenceMs: Long? = null, thermalThrottled: Boolean? = null,
        load: InferenceLoadObservation? = null): Boolean {
        val current = flight?.takeIf { it.epoch == serviceEpoch && it.frame == frameId } ?: return false
        flight = null
        return pacing.complete(current.ticket, nowMs, inferenceMs, thermalThrottled, load)
    }

    @Synchronized fun cancel(serviceEpoch: Long, frameId: Long): Boolean {
        val current = flight?.takeIf { it.epoch == serviceEpoch && it.frame == frameId } ?: return false
        flight = null
        pacing.cancel(current.ticket)
        return true
    }

    @Synchronized fun cancelService(serviceEpoch: Long) {
        if (epoch == serviceEpoch) reset()
    }

    @Synchronized fun reset() {
        flight?.let { pacing.cancel(it.ticket) }
        epoch = null
        flight = null
        lastStartedAtMs = -1L
        pacing.reset()
    }

    @Synchronized fun snapshot() = pacing.snapshot()

    private companion object {
        const val LOAD_RECOVERY_INTERVAL_MS = 3_000L
    }
}

package kr.co.hanium.dreamup.walksafe

import kr.co.hanium.dreamup.walksafe.inference.AdaptiveInferencePacingPolicy
import kr.co.hanium.dreamup.walksafe.inference.AUXILIARY_LOAD_RECOVERY_INTERVAL_MS
import kr.co.hanium.dreamup.walksafe.inference.AuxiliaryInferenceAdmission
import kr.co.hanium.dreamup.walksafe.inference.InferenceLoadObservation
import kr.co.hanium.dreamup.walksafe.inference.InferencePacingTicket

/** A service's terminal callback can release only its own admitted frame, including after pause. */
internal class CameraAuxiliaryPacing {
    private val pacing = AdaptiveInferencePacingPolicy()
    private var epoch: Long? = null
    private var flight: Flight? = null
    // Logical pacing resets must not reopen the lane while the old consumer still drains.
    private var recovery: Flight? = null
    private var lastStartedAtMs = -1L
    private data class Flight(val epoch: Long, val frame: Long, val ticket: InferencePacingTicket)

    @Synchronized fun begin(serviceEpoch: Long, intervalMs: Long? = null) {
        flight?.let { pacing.cancel(it.ticket) }
        epoch = serviceEpoch
        flight = null
        lastStartedAtMs = -1L
        pacing.reset()
        intervalMs?.let(pacing::configureMinimumInterval)
    }

    @Synchronized fun isDue(serviceEpoch: Long, nowMs: Long): Boolean =
        epoch == serviceEpoch && flight == null && recovery == null && pacing.isDue(nowMs)

    @Synchronized fun tryStart(serviceEpoch: Long, frameId: Long, capturedAtMs: Long,
        admission: AuxiliaryInferenceAdmission = AuxiliaryInferenceAdmission.REGULAR): Boolean {
        if (epoch != serviceEpoch || flight != null || recovery != null || !admission.canSubmit) return false
        val recovering = admission == AuxiliaryInferenceAdmission.LOAD_RECOVERY
        if (recovering && lastStartedAtMs >= 0L &&
            capturedAtMs - lastStartedAtMs < AUXILIARY_LOAD_RECOVERY_INTERVAL_MS) return false
        val ticket = pacing.tryStart(capturedAtMs) ?: return false
        val started = Flight(serviceEpoch, frameId, ticket)
        flight = started
        lastStartedAtMs = capturedAtMs
        if (recovering) recovery = started
        return true
    }

    @Synchronized fun holdsPrimaryForRecovery(): Boolean = recovery != null

    @Synchronized fun releaseRecovery(serviceEpoch: Long, frameId: Long) {
        if (recovery?.let { it.epoch == serviceEpoch && it.frame == frameId } == true) recovery = null
    }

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
}

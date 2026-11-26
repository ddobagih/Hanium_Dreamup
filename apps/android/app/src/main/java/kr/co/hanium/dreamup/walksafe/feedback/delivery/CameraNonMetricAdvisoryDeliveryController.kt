package kr.co.hanium.dreamup.walksafe.feedback.delivery

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.feedback.AdvisorySpeechReceipt
import kr.co.hanium.dreamup.walksafe.feedback.AndroidNonMetricObstacleAdvisoryPolicy
import kr.co.hanium.dreamup.walksafe.feedback.NonMetricAdvisoryGate
import kr.co.hanium.dreamup.walksafe.feedback.NonMetricObstacleAdvisoryAction
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

internal interface CameraAdvisorySpeech {
    fun speak(
        message: String,
        validUntilMs: Long,
        current: () -> Boolean,
        registered: (AdvisorySpeechReceipt) -> Unit,
        completed: () -> Unit,
        failed: () -> Unit,
    ): Boolean

    fun cancel(receipt: AdvisorySpeechReceipt)
}

/** Evaluates camera observations on their worker; only delivery and exact cancellation go to UI. */
internal class CameraNonMetricAdvisoryDeliveryController(
    private val sourceCurrent: (WalkRuntimeEpoch, Int, Int, Int) -> Boolean,
    private val outputAllowed: (WalkRuntimeEpoch, Long) -> Boolean,
    private val speech: () -> CameraAdvisorySpeech?,
    private val elapsedRealtimeMs: () -> Long,
    private val onUiThread: (() -> Unit) -> Unit,
) {
    private class Source(
        val epoch: WalkRuntimeEpoch,
        val cameraGeneration: Int,
        val feedbackGeneration: Int,
        val detectorGeneration: Int,
    )

    private class Delivery(val source: Source, val action: NonMetricObstacleAdvisoryAction) {
        var registration: Registration? = null
    }

    private class Registration(val speech: CameraAdvisorySpeech, val receipt: AdvisorySpeechReceipt)

    private val lock = Any()
    // Source, delivery, receipt and policy transitions share this lock.
    private val policy = AndroidNonMetricObstacleAdvisoryPolicy()
    private var source: Source? = null
    private var active: Delivery? = null

    fun onFrame(
        epoch: WalkRuntimeEpoch,
        cameraGeneration: Int,
        feedbackGeneration: Int,
        detectorGeneration: Int,
        detections: List<DetectionCandidate>,
        gate: NonMetricAdvisoryGate,
        frameId: Long,
        observedAtMs: Long,
    ) {
        var retired: Registration? = null
        val delivery = synchronized(lock) {
            // A late frame must not reset the new source's observations or terminal owner.
            if (!sourceCurrent(epoch, cameraGeneration, feedbackGeneration, detectorGeneration)) return
            val previous = source
            val owner = if (previous != null && previous.epoch == epoch &&
                previous.cameraGeneration == cameraGeneration && previous.feedbackGeneration == feedbackGeneration &&
                previous.detectorGeneration == detectorGeneration
            ) previous else {
                retired = retireLocked()
                Source(epoch, cameraGeneration, feedbackGeneration, detectorGeneration).also { source = it }
            }
            policy.evaluate(detections, gate, frameId, observedAtMs, elapsedRealtimeMs())?.let { Delivery(owner, it) }
        }
        retired?.let { cancel(it.speech, it.receipt) }
        if (delivery != null) onUiThread { submit(delivery) }
    }

    fun retire() {
        val retired = synchronized(lock) { retireLocked() }
        retired?.let { cancel(it.speech, it.receipt) }
    }

    private fun retireLocked(): Registration? {
        val retired = active?.registration
        active?.registration = null
        active = null
        source = null
        policy.reset()
        return retired
    }

    private fun sourceIsCurrentLocked(owner: Source): Boolean = source === owner &&
        sourceCurrent(owner.epoch, owner.cameraGeneration, owner.feedbackGeneration, owner.detectorGeneration)

    private fun startIsCurrentLocked(delivery: Delivery, nowMs: Long): Boolean =
        nowMs <= delivery.action.validUntilMs && sourceIsCurrentLocked(delivery.source) &&
            policy.isDeliveryCurrent(delivery.action)

    private fun startAllowed(delivery: Delivery): Boolean {
        val nowMs = elapsedRealtimeMs()
        if (!synchronized(lock) { startIsCurrentLocked(delivery, nowMs) }) return false
        if (!outputAllowed(delivery.source.epoch, nowMs)) return false
        return synchronized(lock) { startIsCurrentLocked(delivery, elapsedRealtimeMs()) }
    }

    private fun submit(delivery: Delivery) {
        val action = delivery.action
        synchronized(lock) {
            if (!startIsCurrentLocked(delivery, elapsedRealtimeMs()) || !policy.claimDelivery(action)) {
                if (source === delivery.source) policy.rejectDelivery(action)
                return
            }
            active = delivery
        }

        val output = speech()
        if (output == null || !startAllowed(delivery)) {
            finish(delivery, completed = false)
            return
        }
        val accepted = output.speak(
            message = action.message,
            validUntilMs = action.validUntilMs,
            current = { startAllowed(delivery) },
            registered = { register(delivery, output, it) },
            completed = { finish(delivery, completed = true) },
            failed = { finish(delivery, completed = false) },
        )
        if (!accepted) finish(delivery, completed = false)
    }

    private fun register(delivery: Delivery, output: CameraAdvisorySpeech, receipt: AdvisorySpeechReceipt) {
        val bound = synchronized(lock) {
            if (active !== delivery) false else {
                delivery.registration = Registration(output, receipt)
                true
            }
        }
        if (!bound) cancel(output, receipt)
    }

    private fun finish(delivery: Delivery, completed: Boolean) {
        synchronized(lock) {
            if (active !== delivery) return
            active = null
            delivery.registration = null
            // START expiry or disappearance of the object does not revoke an actual DONE.
            if (completed && sourceIsCurrentLocked(delivery.source)) {
                policy.confirmDelivery(delivery.action, elapsedRealtimeMs())
            } else {
                policy.rejectDelivery(delivery.action)
            }
        }
    }

    private fun cancel(output: CameraAdvisorySpeech, receipt: AdvisorySpeechReceipt) {
        onUiThread { output.cancel(receipt) }
    }
}

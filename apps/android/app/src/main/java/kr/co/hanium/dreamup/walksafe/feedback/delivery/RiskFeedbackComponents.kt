package kr.co.hanium.dreamup.walksafe.feedback.delivery

import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning
import kr.co.hanium.dreamup.walksafe.navigation.*

/** Composition owns one shared policy; it never exposes mutable policy state to Main. */
internal class RiskFeedbackComponents<Receipt>(
    frameStateLock: Any,
    phoneMountingObservationLock: Any,
    admission: RiskFeedbackAdmission,
    output: RiskFeedbackOutput,
    scheduler: RiskFeedbackScheduler,
    log: RiskFeedbackLog,
    frames: RiskFeedbackFrameDelivery<Receipt>,
    publishMeasuredWarningTarget: ((SelectedMeasuredWarning, Long) -> Unit)? = null,
    warningTrace: ((String) -> Unit)? = null,
) {
    private val policy = WalkSafeFeedbackPolicy(proximityOnly = true)
    fun noteObstacleSpeechStarted(nowMs: Long) = policy.noteObstacleSpeechStarted(nowMs)
    val delivery = RiskFeedbackDeliveryController(policy, frameStateLock, phoneMountingObservationLock,
        admission, output, scheduler, log, frames, publishMeasuredWarningTarget, warningTrace)
    val frameCoordinator = createProductionAndroidTactileFrameCoordinator(policy,
        TactileFrameFeedbackActuator { frames.deliver(it) })
        .also { it.warningSelectionTraceEnabled = warningTrace != null }
    val frozenReportFrameCoordinator by lazy {
        createProductionAndroidTactileFrameCoordinator(policy, TactileFrameFeedbackActuator { _ -> })
    }
}

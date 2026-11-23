package kr.co.hanium.dreamup.walksafe.feedback.delivery

import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackPolicyConfig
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
) {
    private val policy = WalkSafeFeedbackPolicy(
        config = FeedbackPolicyConfig(maxObservationAgeMs = UnknownObjectFeedbackPolicy.liveSourceMaxAgeMs(BuildConfig.NO_DEVICE_CHECK)),
        proximityOnly = BuildConfig.NO_DEVICE_CHECK,
    )
    fun noteObstacleSpeechStarted(nowMs: Long) = policy.noteObstacleSpeechStarted(nowMs)
    fun obstacleSpeechAllowed(nowMs: Long) = policy.obstacleSpeechAllowed(nowMs)
    val delivery = RiskFeedbackDeliveryController(policy, frameStateLock, phoneMountingObservationLock,
        admission, output, scheduler, log, frames, publishMeasuredWarningTarget)
    val frameCoordinator = createProductionAndroidTactileFrameCoordinator(policy,
        TactileFrameFeedbackActuator { frames.deliver(it) })
    val frozenReportFrameCoordinator by lazy {
        createProductionAndroidTactileFrameCoordinator(policy, TactileFrameFeedbackActuator { _ -> })
    }
}

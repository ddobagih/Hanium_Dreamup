package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.depth.DepthAgeBudget
import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthUse
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.MessagePolicyConfig
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.UserFacingDepth
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDecision
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDisposition
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyStopCause
import kr.co.hanium.dreamup.walksafe.inference.WalkMateClassPolicy
import kr.co.hanium.dreamup.walksafe.navigation.CrosswalkReferencePolicy
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

private val warningDistanceM = MessagePolicyConfig().warningDistanceM

internal const val DEMO_MEASURED_WARNING_MAX_AGE_MS = 2_000L
internal const val DEMO_MEASURED_WARNING_MIN_DEPTH_CONFIDENCE = 0.50f
internal const val DEMO_RECOGNITION_WARNING_MESSAGE = "주변에 물체가 보입니다. 주변을 확인하세요."

/** One eligible measured target, detached from detection lists, depth buffers and native frames. */
internal data class SelectedMeasuredWarning(
    val model: Model,
    val frameId: Long,
    val trackId: String,
    val bboxNorm: RectNorm,
    val observedAtMs: Long,
    val validUntilMs: Long,
) {
    enum class Model(val label: String) { YOLO("YOLO"), FASTSAM("FastSAM") }
}

/** Supplemental demo warning only: an active walk may have no approved shared safety profile. */
internal fun WalkRuntimeSafetyDecision.permitsDemoObstacleWarning(expectedEpoch: WalkRuntimeEpoch): Boolean =
    epoch == expectedEpoch && when (disposition) {
        WalkRuntimeSafetyDisposition.ALLOW_SAFETY_OUTPUT,
        WalkRuntimeSafetyDisposition.NOT_CONFIGURED -> true
        WalkRuntimeSafetyDisposition.AWAITING_EVIDENCE -> WalkRuntimeSafetyStopCause.INVALID_TIME !in causes
        WalkRuntimeSafetyDisposition.SAFE_STOP_LATCHED,
        WalkRuntimeSafetyDisposition.IGNORED_OBSERVATION -> false
    }

internal fun TrackedObjectDepth.confirmedDemoRange(nowMs: Long): Float? {
    val ageFrom = sourceObservedAtElapsedRealtimeMs ?: return null
    val deadline = sourceValidUntilElapsedRealtimeMs ?: return null
    if (!source.metric || depthAvailability != DepthAvailability.MEASURED ||
        nowMs !in ageFrom..deadline || nowMs - ageFrom > DEMO_MEASURED_WARNING_MAX_AGE_MS ||
        validSampleCount <= 0 || !DepthAgeBudget.admits(DepthUse.RISK_GUIDANCE, this, timestampMs)) return null
    return riskDistanceM?.takeIf { it.isFinite() && it > 0f }
}

internal fun Float.outsideDemoWarningRange(): Boolean = this > warningDistanceM

internal fun usesMeasuredProximity(className: String): Boolean =
    !WalkMateClassPolicy.isTactileClass(className) && !WalkMateClassPolicy.isTrafficLightClass(className) &&
        !CrosswalkReferencePolicy.isCrosswalkDetectorClass(className)

internal enum class MeasuredProximityRejection {
    REFERENCE_CLASS, DISTANCE_UNAVAILABLE, OUTSIDE_2_5M, DEPTH_UNRELIABLE, INDEPENDENT_MASK_DEPTH_UNAVAILABLE,
    CAPTURE_LEASE_MISSING, CAPTURE_EXPIRED, DEPTH_CAPTURE_MISMATCH,
    EXCLUDED_YOLO_CLASS,
    OUTSIDE_MEASURED_WALKING_CORRIDOR,
    CONFIRMED_FLOOR_ONLY,
}

internal fun TrackedObjectDepth.measuredProximityRejection(nowMs: Long): MeasuredProximityRejection? {
    val distance = riskDistanceM
    val observed = sourceObservedAtElapsedRealtimeMs
    val until = sourceValidUntilElapsedRealtimeMs
    return when {
        !usesMeasuredProximity(className) -> MeasuredProximityRejection.REFERENCE_CLASS
        rawYoloClassId in setOf(0, 1, 2, 3, 11, 12) -> MeasuredProximityRejection.EXCLUDED_YOLO_CLASS
        !source.metric || depthAvailability != DepthAvailability.MEASURED ||
            distance == null || !distance.isFinite() || distance <= 0f -> MeasuredProximityRejection.DISTANCE_UNAVAILABLE
        distance > warningDistanceM -> MeasuredProximityRejection.OUTSIDE_2_5M
        validSampleCount <= 0 || !confidence.finalScore.isFinite() ||
            confidence.finalScore < DEMO_MEASURED_WARNING_MIN_DEPTH_CONFIDENCE ->
            MeasuredProximityRejection.DEPTH_UNRELIABLE
        className == UnknownObjectFeedbackPolicy.CLASS_NAME && !walkingObstacleCandidate ->
            MeasuredProximityRejection.INDEPENDENT_MASK_DEPTH_UNAVAILABLE
        observed == null || until == null || until < observed -> MeasuredProximityRejection.CAPTURE_LEASE_MISSING
        nowMs !in observed..until || nowMs - observed > DEMO_MEASURED_WARNING_MAX_AGE_MS ->
            MeasuredProximityRejection.CAPTURE_EXPIRED
        !DepthAgeBudget.admits(DepthUse.RISK_GUIDANCE, this, timestampMs) -> MeasuredProximityRejection.DEPTH_CAPTURE_MISMATCH
        confirmedFloorOnly -> MeasuredProximityRejection.CONFIRMED_FLOOR_ONLY
        outsideMeasuredWalkingCorridor -> MeasuredProximityRejection.OUTSIDE_MEASURED_WALKING_CORRIDOR
        else -> null
    }
}

/** Source and capture lease remain unchanged. This only replaces the demo's message policy. */
internal fun TrackedObjectDepth.proximityFeedbackOutput(nowMs: Long): TrackedObjectDepth? {
    if (!usesMeasuredProximity(className)) return this
    if (measuredProximityRejection(nowMs) != null) return null
    return copy(userFacing = UserFacingDepth(null, MessageLevel.WARNING, PROXIMITY_WARNING_MESSAGE),
        timeToCollisionMs = null, approachSpeedMps = null)
}

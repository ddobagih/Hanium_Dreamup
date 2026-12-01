package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.DepthAgeBudget
import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.DepthUse
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.MessagePolicyConfig
import kr.co.hanium.dreamup.walksafe.depth.ObjectMotion
import kr.co.hanium.dreamup.walksafe.depth.ObjectMotionEstimate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.Trend
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.depth.UserFacingDepth
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDecision
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDisposition
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyStopCause
import kr.co.hanium.dreamup.walksafe.inference.WalkMateClassPolicy
import kr.co.hanium.dreamup.walksafe.navigation.CrosswalkReferencePolicy
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

private val warningDistanceM = MessagePolicyConfig().warningDistanceM
private val checkedRiskMinConfidence = FeedbackPolicyConfig().minConfidence

internal const val DEMO_MEASURED_WARNING_MAX_AGE_MS = 2_000L
private const val MIN_GENERAL_OBSTACLE_CONFIDENCE = 0.20f
private const val MIN_URGENT_OBSTACLE_CONFIDENCE = 0.30f
internal const val PROXIMITY_WARNING_MESSAGE = "주변에 장애물이 있습니다. 주변을 확인하세요."
internal const val MEASURED_PROXIMITY_WARNING_REASON = "fresh_metric_depth_alert"
internal const val EARLY_YOLO_WARNING_REASON = "fresh_metric_early_yolo_depth_alert"
internal const val EARLY_YOLO_WARNING_MAX_M = 4.0f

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

/** Only for proximity warnings with their own current camera, capture and depth evidence. */
internal fun WalkRuntimeSafetyDecision.permitsMeasuredProximityWarning(expectedEpoch: WalkRuntimeEpoch): Boolean =
    epoch == expectedEpoch && when (disposition) {
        WalkRuntimeSafetyDisposition.ALLOW_SAFETY_OUTPUT,
        WalkRuntimeSafetyDisposition.NOT_CONFIGURED -> true
        WalkRuntimeSafetyDisposition.AWAITING_EVIDENCE -> WalkRuntimeSafetyStopCause.INVALID_TIME !in causes
        WalkRuntimeSafetyDisposition.IGNORED_OBSERVATION,
        WalkRuntimeSafetyDisposition.SAFE_STOP_LATCHED -> false
    }

internal fun FeedbackAction.isMeasuredProximityWarning(): Boolean =
    level == MessageLevel.WARNING && message == PROXIMITY_WARNING_MESSAGE &&
        (reason == MEASURED_PROXIMITY_WARNING_REASON || reason == EARLY_YOLO_WARNING_REASON)

internal fun FeedbackAction.isEarlyMeasuredYoloWarning(): Boolean =
    reason == EARLY_YOLO_WARNING_REASON && isMeasuredProximityWarning()

internal fun TrackedObjectDepth.isMeasuredProximityWarning(): Boolean =
    userFacing.messageLevel == MessageLevel.WARNING && userFacing.message == PROXIMITY_WARNING_MESSAGE

internal fun isExcludedObstacleYoloClass(rawClassId: Int?): Boolean = when (rawClassId) {
    0, 1, 2, 3, 11, 12 -> true
    else -> false
}

internal fun Float.outsideDemoWarningRange(): Boolean = this > warningDistanceM

internal fun Float.inEarlyYoloWarningRange(): Boolean = this > warningDistanceM && this <= EARLY_YOLO_WARNING_MAX_M

internal fun TrackedObjectDepth.hasEarlyYoloCorridorEvidence(): Boolean =
    inMeasuredEarlyYoloCorridor && className != UnknownObjectFeedbackPolicy.CLASS_NAME &&
        !spatialCoverageLimited && !confirmedFloorOnly && !outsideMeasuredWalkingCorridor &&
        riskDistanceM?.inEarlyYoloWarningRange() == true

internal fun usesMeasuredProximity(className: String): Boolean =
    !WalkMateClassPolicy.isTactileClass(className) && !WalkMateClassPolicy.isTrafficLightClass(className) &&
        !CrosswalkReferencePolicy.isCrosswalkDetectorClass(className)

internal fun minimumMeasuredObstacleConfidence(generalWarning: Boolean): Float =
    if (generalWarning) MIN_GENERAL_OBSTACLE_CONFIDENCE else MIN_URGENT_OBSTACLE_CONFIDENCE

internal enum class MeasuredProximityRejection {
    REFERENCE_CLASS, DISTANCE_UNAVAILABLE, OUTSIDE_2_5M, DEPTH_UNRELIABLE, INDEPENDENT_MASK_DEPTH_UNAVAILABLE,
    CAPTURE_LEASE_MISSING, CAPTURE_EXPIRED, DEPTH_CAPTURE_MISMATCH,
    EXCLUDED_YOLO_CLASS,
    OUTSIDE_MEASURED_WALKING_CORRIDOR, CONFIRMED_FLOOR_ONLY,
}

/** Applies only to checked obstacle speech, not geometry, distance display, reports or reference cues. */
internal fun TrackedObjectDepth.checkedObstacleFeedbackAllowed(nowMs: Long): Boolean =
    !usesMeasuredProximity(className) ||
        measuredProximityRejection(nowMs, generalWarning = userFacing.messageLevel < MessageLevel.STOP,
            allowEarlyYolo = false) == null

internal fun TrackedObjectDepth.hasIndependentObstacleDepth(): Boolean =
    depthAvailability == DepthAvailability.MEASURED && validSampleCount > 0 &&
        !namedDisplayDepthContested && hasSameCaptureDepth() &&
        (className != UnknownObjectFeedbackPolicy.CLASS_NAME || walkingObstacleCandidate)

internal fun TrackedObjectDepth.measuredProximityRejection(
    nowMs: Long,
    generalWarning: Boolean = true,
    allowEarlyYolo: Boolean = true,
): MeasuredProximityRejection? {
    val distance = riskDistanceM
    val observed = sourceObservedAtElapsedRealtimeMs
    val until = sourceValidUntilElapsedRealtimeMs
    val budget = sourceMaxAgeMs
    return when {
        !usesMeasuredProximity(className) -> MeasuredProximityRejection.REFERENCE_CLASS
        isExcludedObstacleYoloClass(rawYoloClassId) -> MeasuredProximityRejection.EXCLUDED_YOLO_CLASS
        !source.metric || source == DepthSource.MONOCULAR_METRIC_DEPTH || depthAvailability != DepthAvailability.MEASURED ||
            distance == null || !distance.isFinite() || distance <= 0f -> MeasuredProximityRejection.DISTANCE_UNAVAILABLE
        distance.outsideDemoWarningRange() && !(generalWarning && allowEarlyYolo && hasEarlyYoloCorridorEvidence()) ->
            MeasuredProximityRejection.OUTSIDE_2_5M
        validSampleCount <= 0 || !confidence.finalScore.let {
            it.isFinite() && it >= minimumMeasuredObstacleConfidence(generalWarning)
        } -> MeasuredProximityRejection.DEPTH_UNRELIABLE
        className == UnknownObjectFeedbackPolicy.CLASS_NAME && !walkingObstacleCandidate ->
            MeasuredProximityRejection.INDEPENDENT_MASK_DEPTH_UNAVAILABLE
        observed == null || observed < 0L || until == null || until !in observed until Long.MAX_VALUE ||
            budget == null || budget !in 1L until Long.MAX_VALUE -> MeasuredProximityRejection.CAPTURE_LEASE_MISSING
        nowMs !in observed..until || nowMs - observed > minOf(budget, DEMO_MEASURED_WARNING_MAX_AGE_MS) ->
            MeasuredProximityRejection.CAPTURE_EXPIRED
        namedDisplayDepthContested || !hasSameCaptureDepth() -> MeasuredProximityRejection.DEPTH_CAPTURE_MISMATCH
        generalWarning && confirmedFloorOnly -> MeasuredProximityRejection.CONFIRMED_FLOOR_ONLY
        generalWarning && outsideMeasuredWalkingCorridor -> MeasuredProximityRejection.OUTSIDE_MEASURED_WALKING_CORRIDOR
        else -> null
    }
}

private fun TrackedObjectDepth.hasSameCaptureDepth(): Boolean =
    source != DepthSource.MONOCULAR_METRIC_DEPTH && frameId > 0L && frameId / 1_000_000L == timestampMs &&
        depthReprojected == false && depthObservedAtMs == timestampMs &&
        DepthAgeBudget.admits(DepthUse.RISK_GUIDANCE, this, timestampMs)

/** Supplement a measured capture without changing existing structured risk or extending its lease. */
internal fun TrackedObjectDepth.proximityFeedbackOutput(nowMs: Long, preferStructured: Boolean = true): TrackedObjectDepth? {
    if (!usesMeasuredProximity(className)) return this
    val structured = preferStructured && !hasEarlyYoloCorridorEvidence() && !isMeasuredProximityWarning() && userFacing.messageLevel >= MessageLevel.CAUTION &&
        !userFacing.message.isNullOrBlank() && confidence.finalScore >= checkedRiskMinConfidence
    val generalWarning = !(structured && userFacing.messageLevel == MessageLevel.STOP)
    if (measuredProximityRejection(nowMs, generalWarning) != null) return null
    if (structured) return this
    if (isMeasuredProximityWarning()) return this
    return copy(
        userFacing = UserFacingDepth(null, MessageLevel.WARNING, PROXIMITY_WARNING_MESSAGE),
        timeToCollisionMs = null, approachSpeedMps = null, objectMotion = ObjectMotion.UNKNOWN,
        motionEstimate = ObjectMotionEstimate(), trend = Trend.UNKNOWN,
    )
}

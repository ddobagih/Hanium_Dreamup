package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.feedback.NamedWarningProbe
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence

internal data class TactileSnapshotFrameResult(
    val matchedEvidence: DetectionFrameEvidence?,
    val depthDetections: List<DetectionCandidate>,
    val depthProcessingAttempted: Boolean,
    val guidance: TactileRouteGuidanceResult,
) {
    // These capabilities deliberately do not survive a generic data-class copy.
    internal var namedCapture: NamedWarningProbe.Capture? = null
    internal var namedReceipt: NamedWarningProbe.Receipt? = null
}


internal interface PreparedTactileFrameDispatch {
    val frame: TactileSnapshotFrameResult

    fun dispatchFeedback(
        stale: Boolean,
        deviceGateAllowsAlerts: Boolean,
        nowMs: Long,
    ): TactileFrameFeedbackDispatch
}

package kr.co.hanium.dreamup.walksafe.feedback

/** CameraX diagnostic inputs; none authorize obstacle speech without measured depth. */
data class NonMetricAdvisoryGate(
    val cameraPermissionGranted: Boolean,
    val cameraFallbackRunning: Boolean,
    val detectorAvailable: Boolean,
    val imuFresh: Boolean,
    val tmapRouteActive: Boolean,
)


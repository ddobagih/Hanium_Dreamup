package kr.co.hanium.dreamup.walksafe.feedback

/** CameraX availability and IMU evidence; not permission to claim a measured distance. */
data class NonMetricAdvisoryGate(
    val cameraPermissionGranted: Boolean,
    val cameraFallbackRunning: Boolean,
    val detectorAvailable: Boolean,
    val imuFresh: Boolean,
    val tmapRouteActive: Boolean,
)


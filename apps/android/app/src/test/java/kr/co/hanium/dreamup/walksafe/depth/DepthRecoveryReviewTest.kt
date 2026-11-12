package kr.co.hanium.dreamup.walksafe.depth

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DepthRecoveryReviewTest {
    private fun kinematics(rotating: Boolean, missingPose: Int? = null, noPose: Boolean = false): ApproachKinematics {
        val tracker = ObjectTracker()
        val geometry = MaskPolygonExtractor().extract(DetectionCandidate("car", .95f, RectNorm(.3f, .2f, .4f, .5f)))
        var latest: TrackState? = null
        for (i in 0..8) {
            val at = 1_000L + i * 200L
            val track = tracker.update(listOf(geometry), at).single()
            val angle = if (rotating) Math.toRadians(i * 2.0) else 0.0
            val pose = if (noPose || i == missingPose) null else CameraPoseEvidence(1L, at,
                0f, 0f, 0f, sin(angle).toFloat(), 0f, -cos(angle).toFloat(),
                CameraImageProjection(100, 100, 100f, 100f, 50f, 50f, 1f, 0f, 0f, 0f, 1f, 0f))
            assertTrue(tracker.recordDistance(track, 4f - i * .2f, DepthSource.ARCORE_RAW_DEPTH, .9f, at,
                cameraPoseEvidence = pose, depthObservationTimestampNs = at * 1_000_000L,
                requireIndependentDepthObservation = true))
            latest = track
        }
        return tracker.approachKinematics(latest!!, 2.4f, DepthSource.ARCORE_RAW_DEPTH)
    }

    @Test fun missingPoseCannotEraseOtherwiseObservedRotationAndInventTtc() {
        assertNull(kinematics(rotating = true).timeToCollisionMs)
        assertNull(kinematics(rotating = true, missingPose = 4).timeToCollisionMs)
    }
    @Test fun independentRuntimeDepthWithoutPoseKeepsDistanceButWithholdsTtc() {
        assertNull(kinematics(rotating = false, noPose = true).timeToCollisionMs)
    }
    @Test fun currentStablePoseHistoryStillProducesApproachTime() {
        assertNotNull(kinematics(rotating = false).timeToCollisionMs)
    }
}

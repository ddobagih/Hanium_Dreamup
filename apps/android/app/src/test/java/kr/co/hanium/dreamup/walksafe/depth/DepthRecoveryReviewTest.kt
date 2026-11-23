package kr.co.hanium.dreamup.walksafe.depth

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DepthRecoveryReviewTest {
    @Test fun disjointNearbyPersonCannotInheritPreviousPersonsDistance() {
        val tracker = ObjectTracker()
        fun person(x: Float) = MaskPolygonExtractor().extract(DetectionCandidate("person", .95f, RectNorm(x, .2f, .05f, .4f)))
        val old = tracker.update(listOf(person(.3f)), 1_000L).single()
        tracker.recordDistance(old, 1f, DepthSource.ARCORE_RAW_DEPTH, .9f, 1_000L)
        val replacement = tracker.update(listOf(person(.37f)), 1_200L).single { it.lastSeenAtMs == 1_200L }
        assertNotEquals(old.trackId, replacement.trackId)
        assertTrue(replacement.distanceHistory.isEmpty())
        assertEquals(1, replacement.ageFrames)
    }
    @Test fun overlappingOrdinaryMovementRetainsTheTrack() {
        val tracker = ObjectTracker()
        fun person(x: Float) = MaskPolygonExtractor().extract(DetectionCandidate("person", .95f, RectNorm(x, .2f, .1f, .4f)))
        val old = tracker.update(listOf(person(.3f)), 1_000L).single()
        val current = tracker.update(listOf(person(.32f)), 1_200L).single()
        assertEquals(old.trackId, current.trackId)
    }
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

package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.CameraImageProjection
import kr.co.hanium.dreamup.walksafe.depth.CameraPoseEvidence
import kr.co.hanium.dreamup.walksafe.depth.ConfidenceImage8
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.DepthImage16
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.ObjectDepthRuntimePipeline
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.RiskDistanceKind
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.navigation.AndroidTactileFrameCoordinator
import kr.co.hanium.dreamup.walksafe.navigation.AndroidTactileRouteGuidance
import kr.co.hanium.dreamup.walksafe.navigation.TactileFrameFeedbackActuator
import kr.co.hanium.dreamup.walksafe.navigation.TactileSnapshotFrameResult
import org.junit.Assert.*
import org.junit.Test

class WalkSafeFeedbackReservationUrgencyTest {
    private val carBox = RectNorm(.05f, .2f, .30f, .55f)
    private val personBox = RectNorm(.48f, .15f, .20f, .7f)
    private fun region(frameMs: Long, box: RectNorm) = FeedbackRiskRegion(frameMs * 1_000_000L, box, RiskDistanceKind.CAMERA_Z)
    private val first = FeedbackCandidate("car", "차량 정지 경고", MessageLevel.STOP,
        DepthSource.ARCORE_RAW_DEPTH, .95f, 51_000L, 10, 1_000L, false,
        validUntilMs = 1_800L, timeToCollisionMs = 2_000L, riskDistanceM = 1.1f,
        observedAtElapsedRealtimeMs = 1_000L, observationMaxAgeMs = 800L,
        capturedRiskRegion = region(51_000L, carBox))
    private val current = first.copy(timestampMs = 51_100L, observedAtElapsedRealtimeMs = 1_100L, validUntilMs = 1_900L,
        capturedRiskRegion = region(51_100L, carBox))
    private val emergency = current.copy(trackId = "person", message = "보행자 정지 경고",
        timeToCollisionMs = 250L, riskDistanceM = .7f, capturedRiskRegion = region(51_100L, personBox))

    @Test fun currentRawEmergencyPrecedesAnUnclaimedOrdinaryStopAsItWouldInTheSameInitialFrame() {
        val both = listOf(current, emergency)
        assertEquals("person", WalkSafeFeedbackPolicy().evaluateCandidates(both, true, 1_100L)?.trackId)
        for (capacity in listOf(1, 3)) verifyUrgentReservation(both, capacity)
    }

    private fun verifyUrgentReservation(both: List<FeedbackCandidate>, capacity: Int) {
        val policy = WalkSafeFeedbackPolicy(FeedbackPolicyConfig(pendingQueueCapacity = capacity))
        val old = requireNotNull(policy.evaluate(first, true, 1_000L))
        val next = requireNotNull(policy.evaluateCandidates(both, true, 1_100L)) {
            "A previously reserved but unclaimed STOP hid the current higher-priority Raw emergency"
        }
        assertEquals("person", next.trackId)
        assertFalse(policy.claimFeedbackDelivery(old, 1_000L, 1_100L))
        assertTrue(policy.claimFeedbackDelivery(next, 1_100L, 1_100L))
        assertFalse(policy.confirmFeedbackDelivery(old, 1_000L, 1_101L))
        assertTrue(policy.confirmFeedbackDelivery(next, 1_100L, 1_102L))
        assertNull(policy.evaluateCandidates(both, true, 1_103L))
    }

    @Test fun recentlyCompletedPeerCannotDisplaceAnUnheardStop() {
        val policy = WalkSafeFeedbackPolicy()
        val earlier = emergency.copy(timestampMs = 50_100L, validUntilMs = 900L,
            observedAtElapsedRealtimeMs = 100L, capturedRiskRegion = region(50_100L, personBox))
        val heard = requireNotNull(policy.evaluate(earlier, true, 100L))
        assertTrue(policy.claimFeedbackDelivery(heard, 100L, 100L))
        assertTrue(policy.confirmFeedbackDelivery(heard, 100L, 100L))
        val reserved = requireNotNull(policy.evaluate(first, true, 1_000L))
        assertNull(policy.evaluateCandidates(listOf(current, emergency), true, 1_100L))
        assertTrue(policy.claimFeedbackDelivery(reserved, 1_000L, 1_100L))
    }

    @Test fun ordinaryTiesAmbiguousImprovementAndUntrustedOrUnalignedEvidenceKeepTheReservation() {
        val cases = listOf(
            current to emergency.copy(riskDistanceM = .95f),
            current to emergency.copy(timeToCollisionMs = 600L),
            current to emergency.copy(confidence = .89f),
            current to emergency.copy(trackAgeFrames = 2, trackStableMs = 100L),
            current to emergency.copy(source = DepthSource.ARCORE_FULL_DEPTH),
            current to emergency.copy(timestampMs = 51_090L),
            current to emergency.copy(observedAtElapsedRealtimeMs = 1_090L),
            current to emergency.copy(stale = true),
            current to emergency.copy(validUntilMs = 1_300L),
            current to emergency.copy(capturedRiskRegion = null),
            current to emergency.copy(capturedRiskRegion = region(51_090L, personBox)),
            current to emergency.copy(capturedRiskRegion = region(51_100L, carBox)),
            current to emergency.copy(capturedRiskRegion = region(51_100L, RectNorm(Float.NaN, 0f, .2f, .2f))),
            current to emergency.copy(capturedRiskRegion = requireNotNull(emergency.capturedRiskRegion)
                .copy(distanceKind = RiskDistanceKind.HORIZONTAL_RANGE)),
            current.copy(timeToCollisionMs = null) to emergency,
            current.copy(riskDistanceM = .80f) to emergency,
            current.copy(timeToCollisionMs = 350L) to emergency,
            current.copy(riskDistanceM = .85f, timeToCollisionMs = 260L) to emergency,
            first to emergency.copy(timestampMs = first.timestampMs,
                observedAtElapsedRealtimeMs = first.observedAtElapsedRealtimeMs),
        )
        for ((oldFrame, contender) in cases) {
            val policy = WalkSafeFeedbackPolicy()
            val reserved = requireNotNull(policy.evaluate(first, true, 1_000L))
            assertNull("$oldFrame / $contender", policy.evaluateCandidates(listOf(oldFrame, contender), true, 1_100L))
            assertTrue(policy.claimFeedbackDelivery(reserved, 1_000L, 1_100L))
        }
    }

    @Test fun claimedStopStillCompletesAndItsLateCallbackCannotConfirmASecondObject() {
        val policy = WalkSafeFeedbackPolicy()
        val claimed = requireNotNull(policy.evaluate(first, true, 1_000L))
        assertTrue(policy.claimFeedbackDelivery(claimed, 1_000L, 1_000L))
        assertNull(policy.evaluateCandidates(listOf(current, emergency), true, 1_100L))
        assertNull(policy.evaluate(current, true, 1_150L))
        assertTrue(policy.confirmFeedbackDelivery(claimed, 1_000L, 1_200L))
        assertFalse(policy.confirmFeedbackDelivery(claimed, 1_000L, 1_201L))
        val carOnly = current.copy(timestampMs = 51_900L, observedAtElapsedRealtimeMs = 1_900L, validUntilMs = 2_700L,
            capturedRiskRegion = region(51_900L, carBox))
        // The other object's STOP lasted one observed frame. It cannot speak from an old queue entry.
        assertNull(policy.evaluate(carOnly, true, 1_900L))
    }

    @Test fun independentMovingRawDepthPatchesProduceComparableStopsThroughTheRuntimeMapper() {
        val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        val detections = listOf(DetectionCandidate("passenger_car", .99f, carBox), DetectionCandidate("person", .99f, personBox))
        val frames = (0..12).map { index ->
            val cameraMs = 1_000L + 100L * index
            val frameId = cameraMs * 1_000_000L
            val size = 64
            val carMm = 1_760 - index * 55
            val personMm = 4_060 - index * 280
            val depth = DepthImage16(size, size, IntArray(size * size) { if (it % size < 26) carMm else personMm })
            val pose = CameraPoseEvidence(1L, cameraMs, 0f, 0f, 0f, 0f, 0f, -1f,
                CameraImageProjection(size, size, 48f, 48f, 32f, 32f, 1f, 0f, 0f, 0f, 1f, 0f))
            val snapshot = DepthFrameSnapshot(frameId, depth, ConfidenceImage8(size, size, ByteArray(size * size) { -1 }), null,
                rawDepthTimestampNs = frameId, cameraImageTimestampNs = frameId, rawConfidenceTimestampNs = frameId,
                cameraPoseEvidence = pose)
            pipeline.processPrealignedForTest(snapshot, frameId, cameraMs, detections,
                capturedAtElapsedRealtimeMs = cameraMs + 50_000L)
        }
        val car = requireNotNull(frames.last().single { it.className == "passenger_car" }.toFeedbackCandidate())
        val person = requireNotNull(frames.last().single { it.className == "person" }.toFeedbackCandidate())
        assertEquals(MessageLevel.STOP, car.level)
        assertEquals(MessageLevel.STOP, person.level)
        assertTrue(requireNotNull(car.capturedRiskRegion).isDisjointFrom(requireNotNull(person.capturedRiskRegion)))
        val policy = WalkSafeFeedbackPolicy()
        val guidance = AndroidTactileRouteGuidance()
        val coordinator = AndroidTactileFrameCoordinator(guidance, policy, TactileFrameFeedbackActuator { })
        fun dispatch(outputs: List<TrackedObjectDepth>) = coordinator.dispatchFeedback(
            TactileSnapshotFrameResult(null, emptyList(), true,
                guidance.apply(outputs, context = null, navigationActive = false, tmapOnRoute = false)),
            stale = false, deviceGateAllowsAlerts = true, nowMs = requireNotNull(outputs.first().sourceObservedAtElapsedRealtimeMs),
        )
        val previous = dispatch(frames[11].filter { it.className == "passenger_car" })
        val next = dispatch(frames.last())
        val oldStop = requireNotNull(previous.action)
        val newStop = requireNotNull(next.action)
        assertEquals(car.trackId, oldStop.trackId)
        assertEquals("car=$car person=$person", person.trackId, newStop.trackId)
        assertFalse(policy.claimFeedbackDelivery(oldStop, previous.policyEvaluatedAtMs, next.policyEvaluatedAtMs))
        assertTrue(policy.claimFeedbackDelivery(newStop, next.policyEvaluatedAtMs, next.policyEvaluatedAtMs))
    }
}

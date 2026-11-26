package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidNonMetricObstacleAdvisoryPolicyTest {
    private val policy = AndroidNonMetricObstacleAdvisoryPolicy()
    private val gate = NonMetricAdvisoryGate(true, true, true, true, tmapRouteActive = false)
    private val person = DetectionCandidate("person", .70f, RectNorm(.69f, .35f, .2f, .4f))

    @Test fun requiresUniqueFramesAndActualCaptureSpanWithoutARoute() {
        assertNull(frame(1, 1_000))
        assertNull(frame(1, 1_700))
        assertNull(frame(2, 1_350))
        assertNull(frame(3, 1_699))
        val action = requireNotNull(frame(4, 1_700, now = 3_000))
        assertEquals(3_200L, action.validUntilMs)
        assertEquals("카메라 참고 안내입니다. 화면 오른쪽에 사람이 감지됐습니다. 거리는 확인할 수 없습니다.", action.message)
    }

    @Test fun rejectsLowConfidenceAndIneligibleClassAndGeometry() {
        val rejected = listOf(
            person.copy(detectionConfidence = .69f),
            person.copy(detectionConfidence = Float.NaN),
            person.copy(className = "crosswalk"),
            person.copy(bboxNorm = RectNorm(.6f, .25f, .2f, .2f)),
            person.copy(bboxNorm = RectNorm(.6f, .5f, .05f, .1f)),
            person.copy(bboxNorm = RectNorm(.9f, .45f, .2f, .3f)),
            person.copy(bboxNorm = RectNorm(.6f, Float.NaN, .2f, .3f)),
        )
        for (candidate in rejected) {
            policy.reset()
            assertNull(frame(1, 1_000, candidate))
            assertNull(frame(2, 1_350, candidate))
            assertNull(frame(3, 1_700, candidate))
        }
    }

    @Test fun captureGapRestartsStability() {
        assertNull(frame(1, 1_000))
        assertNull(frame(2, 1_350))
        assertNull(frame(3, 2_951))
        assertNull(frame(4, 3_301))
        requireNotNull(frame(5, 3_651))
    }

    @Test fun discontinuousAndAmbiguousBoxesCannotBorrowStability() {
        val other = person.copy(bboxNorm = RectNorm(.15f, .35f, .2f, .4f))
        assertNull(frame(1, 1_000))
        assertNull(frame(2, 1_350, other))
        assertNull(frame(3, 1_700))
        assertNull(policy.evaluate(listOf(person, person), gate, 4, 2_050, 2_050))
        assertNull(frame(5, 2_400))
        assertNull(frame(6, 2_750))
        requireNotNull(frame(7, 3_100))
    }

    @Test fun staleObservationCannotQualifyAndExpiredReservationCannotBeClaimed() {
        assertNull(frame(1, 1_000))
        assertNull(frame(2, 1_350))
        assertNull(frame(3, 1_700, now = 3_201))
        assertNull(frame(4, 3_200))
        assertNull(frame(5, 3_550))
        val first = requireNotNull(frame(6, 3_900))
        assertFalse(policy.confirmDelivery(first, 4_000))
        assertNull(frame(6, 3_900, now = 5_401))
        assertFalse(policy.claimDelivery(first))
        assertFalse(policy.isDeliveryCurrent(first))
        val replacement = requireNotNull(frame(7, 5_401))
        assertFalse(policy.rejectDelivery(first))
        assertTrue(policy.claimDelivery(replacement))
        assertFalse(policy.claimDelivery(replacement))
    }

    @Test fun differentDetectionIrreversiblyRevokesStartButActualLateDoneCounts() {
        val first = stablePerson()
        assertTrue(policy.claimDelivery(first))
        val other = person.copy(bboxNorm = RectNorm(.15f, .35f, .2f, .4f))
        assertNull(frame(4, 1_800, other))
        assertFalse(policy.isDeliveryCurrent(first))
        assertNull(frame(5, 2_000))
        assertNull(frame(6, 2_350))
        assertNull(frame(7, 2_700))
        assertFalse(policy.isDeliveryCurrent(first))
        assertTrue(policy.confirmDelivery(first, 5_000))
        assertFalse(policy.confirmDelivery(first, 5_001))
    }

    @Test fun doneAppliesGlobalAndSameObjectIntervalsEvenAcrossAbsence() {
        val first = stablePerson()
        assertTrue(policy.claimDelivery(first))
        assertNull(policy.evaluate(emptyList(), gate, 4, 1_800, 1_800))
        assertTrue(policy.confirmDelivery(first, 2_000))
        val other = person.copy(bboxNorm = RectNorm(.93f, .35f, .06f, .4f))
        assertNull(frame(5, 5_299, other))
        assertNull(frame(6, 5_649, other))
        assertNull(frame(7, 5_999, other))
        val second = requireNotNull(frame(8, 6_000, other))
        assertTrue(policy.rejectDelivery(second))
        assertNull(frame(9, 8_700))
        assertNull(frame(10, 9_050))
        assertNull(frame(11, 9_999))
        requireNotNull(frame(12, 10_000))
    }

    @Test fun everyGateRevokesStartEvenOnARepeatedFrame() {
        val disabled = listOf(
            gate.copy(cameraPermissionGranted = false),
            gate.copy(cameraFallbackRunning = false),
            gate.copy(detectorAvailable = false),
            gate.copy(imuFresh = false),
        )
        for (closed in disabled) {
            policy.reset()
            val first = stablePerson()
            assertNull(policy.evaluate(listOf(person), closed, 3, 1_700, 1_800))
            assertFalse(policy.isDeliveryCurrent(first))
            assertFalse(policy.claimDelivery(first))
            assertNull(frame(4, 1_900))
            assertNull(frame(5, 2_250))
            requireNotNull(frame(6, 2_600))
        }
    }

    @Test fun claimedGateLossRetainsTerminalOwnershipButResetDoesNot() {
        val first = stablePerson()
        assertTrue(policy.claimDelivery(first))
        assertNull(policy.evaluate(emptyList(), gate.copy(imuFresh = false), 4, 1_800, 1_800))
        assertFalse(policy.isDeliveryCurrent(first))
        assertTrue(policy.confirmDelivery(first, 3_500))
        policy.reset()
        val second = stablePerson()
        assertTrue(policy.claimDelivery(second))
        policy.reset()
        assertFalse(policy.confirmDelivery(second, 3_500))
    }

    @Test fun anObjectChangingSidesInvalidatesThePreparedDirection() {
        val old = stablePerson()
        assertTrue(policy.claimDelivery(old))

        assertNull(frame(4, 1_800, person.copy(bboxNorm = RectNorm(.45f, .35f, .32f, .4f))))

        assertFalse(policy.isDeliveryCurrent(old))
    }

    private fun stablePerson(): NonMetricObstacleAdvisoryAction {
        assertNull(frame(1, 1_000))
        assertNull(frame(2, 1_350))
        return requireNotNull(frame(3, 1_700))
    }

    private fun frame(id: Long, observed: Long, candidate: DetectionCandidate = person, now: Long = observed) =
        policy.evaluate(listOf(candidate), gate, id, observed, now)
}

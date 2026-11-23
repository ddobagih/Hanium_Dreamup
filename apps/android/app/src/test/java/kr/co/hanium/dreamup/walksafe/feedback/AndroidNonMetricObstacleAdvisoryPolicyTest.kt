package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidNonMetricObstacleAdvisoryPolicyTest {

    @Test fun deliveredIdentityKeepsItsCooldownAcrossMissingFramesAndLateDone() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(NonMetricObstacleAdvisoryConfig(minStableFrames = 1, minStableMs = 0L))
        val candidate = detection(centerX = .5f, className = "person")
        val first = requireNotNull(policy.evaluate(listOf(candidate), gate, 1L, 1_000L))
        assertTrue(policy.claimDelivery(first))
        assertNull(policy.evaluate(emptyList(), gate, 2L, 1_100L))
        assertNull(policy.evaluate(emptyList(), gate, 3L, 1_200L))
        assertFalse(policy.isDeliveryCurrent(first))
        assertTrue(policy.confirmDelivery(first, 5_000L))
        assertNull(policy.evaluate(listOf(candidate), gate, 4L, 5_000L))
        assertNull(policy.evaluate(listOf(candidate), gate, 5L, 12_999L))
        val next = requireNotNull(policy.evaluate(listOf(candidate), gate, 6L, 13_000L))
        assertEquals(first.key, next.key)
        assertFalse(policy.confirmDelivery(first, 13_001L))
        assertTrue(policy.isDeliveryCurrent(next))
    }

    @Test fun absentDeliveredIdentityCannotBecomeAQueuedSourceAfterCooldown() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(NonMetricObstacleAdvisoryConfig(minStableFrames = 1, minStableMs = 0L, globalIntervalMs = 0L))
        val first = requireNotNull(policy.evaluate(listOf(detection(centerX = .5f)), gate, 1L, 1_000L))
        assertTrue(policy.claimDelivery(first)); assertTrue(policy.confirmDelivery(first, 1_000L))
        assertNull(policy.evaluate(emptyList(), gate, 2L, 9_000L))
        assertNull(policy.evaluate(emptyList(), gate, 3L, 9_001L))
    }

    @Test fun anotherObjectInTheSameZoneDoesNotInheritTheMissingObjectsCooldown() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(NonMetricObstacleAdvisoryConfig(minStableFrames = 1, minStableMs = 0L, globalIntervalMs = 0L))
        val left = DetectionCandidate("person", .9f, RectNorm(.38f, .3f, .1f, .6f))
        val right = DetectionCandidate("person", .9f, RectNorm(.52f, .3f, .1f, .6f))
        val first = requireNotNull(policy.evaluate(listOf(left), gate, 1L, 1_000L))
        assertTrue(policy.claimDelivery(first)); assertTrue(policy.confirmDelivery(first, 1_000L))
        assertNull(policy.evaluate(emptyList(), gate, 2L, 1_100L))
        val second = requireNotNull(policy.evaluate(listOf(right), gate, 3L, 1_200L))
        assertEquals(first.direction, second.direction)
        assertNotEquals(first.key, second.key)
    }

    @Test fun returningIdentityRestartsConfirmationAndCannotReviveTheOldClaim() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        val candidate = detection(centerX = .5f)
        assertNull(policy.evaluate(listOf(candidate), gate, 1L, 1_000L))
        assertNull(policy.evaluate(listOf(candidate), gate, 2L, 1_400L))
        val first = requireNotNull(policy.evaluate(listOf(candidate), gate, 3L, 1_800L))
        assertTrue(policy.claimDelivery(first))
        assertNull(policy.evaluate(emptyList(), gate, 4L, 1_900L))
        assertNull(policy.evaluate(listOf(candidate), gate, 5L, 2_000L))
        assertFalse(policy.isDeliveryCurrent(first))
        assertNull(policy.evaluate(listOf(candidate), gate, 6L, 2_400L))
        assertTrue(policy.rejectDelivery(first))
        val next = requireNotNull(policy.evaluate(listOf(candidate), gate, 7L, 2_800L))
        assertEquals(first.key, next.key)
        assertFalse(policy.claimDelivery(first))
        assertTrue(policy.claimDelivery(next))
    }

    @Test fun gateGapPreservesDeliveredIdentityButNotItsStartPermission() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(NonMetricObstacleAdvisoryConfig(minStableFrames = 1, minStableMs = 0L, globalIntervalMs = 0L))
        val candidate = detection(centerX = .5f)
        val first = requireNotNull(policy.evaluate(listOf(candidate), gate, 1L, 1_000L))
        assertTrue(policy.claimDelivery(first)); assertTrue(policy.confirmDelivery(first, 1_000L))
        assertNull(policy.evaluate(emptyList(), gate.copy(imuFresh = false), 2L, 6_000L))
        assertFalse(policy.isDeliveryCurrent(first))
        assertNull(policy.evaluate(listOf(candidate), gate, 3L, 6_100L))
        val next = requireNotNull(policy.evaluate(listOf(candidate), gate, 4L, 9_000L))
        assertEquals(first.key, next.key)
    }

    @Test fun expiredUnobservedIdentityCannotBeReissuedAsTheOldSource() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(NonMetricObstacleAdvisoryConfig(minStableFrames = 1, minStableMs = 0L, globalIntervalMs = 0L))
        val candidate = detection(centerX = .5f)
        val first = requireNotNull(policy.evaluate(listOf(candidate), gate, 1L, 1_000L))
        assertTrue(policy.claimDelivery(first)); assertTrue(policy.confirmDelivery(first, 1_000L))
        assertNull(policy.evaluate(emptyList(), gate, 2L, 1_100L))
        val next = requireNotNull(policy.evaluate(listOf(candidate), gate, 3L, 11_000L))
        assertNotEquals(first.key, next.key)
    }


    @Test fun blockedGateRevokesUnstartedDeliveryEvenWithARepeatedOrOlderFrame() {
        val blocked = listOf(gate.copy(cameraPermissionGranted = false), gate.copy(cameraFallbackRunning = false),
            gate.copy(detectorAvailable = false), gate.copy(imuFresh = false))
        for (frameId in listOf(9L, 10L)) for (closedGate in blocked) {
            val policy = immediatePolicy()
            val action = requireNotNull(policy.evaluate(listOf(detection(centerX = .5f)), gate, 10L, 1_000L))
            assertNull(policy.evaluate(emptyList(), closedGate, frameId, 1_001L))
            assertFalse(policy.isDeliveryCurrent(action))
            assertFalse(policy.claimDelivery(action))
            val current = requireNotNull(policy.evaluate(listOf(detection(centerX = .5f)), gate, 11L, 1_002L))
            assertFalse(policy.rejectDelivery(action))
            assertTrue(policy.claimDelivery(current))
        }
    }

    @Test fun blockedGateRevokesClaimedOwnershipEvenWithARepeatedOrOlderFrame() {
        for (frameId in listOf(9L, 10L)) {
            val policy = immediatePolicy()
            val action = requireNotNull(policy.evaluate(listOf(detection(centerX = .5f)), gate, 10L, 1_000L))
            assertTrue(policy.claimDelivery(action))
            assertNull(policy.evaluate(emptyList(), gate.copy(imuFresh = false), frameId, 1_001L))
            assertFalse(policy.isDeliveryCurrent(action))
            assertFalse(policy.hasClaimedDelivery(action))
            assertFalse(policy.confirmDelivery(action, 1_002L))
        }
    }

    @Test fun blockedOlderFrameCannotRewindTheAcceptedFrameWatermark() {
        val policy = immediatePolicy()
        val candidate = detection(centerX = .5f)
        requireNotNull(policy.evaluate(listOf(candidate), gate, 10L, 1_000L))
        assertNull(policy.evaluate(emptyList(), gate.copy(imuFresh = false), 9L, 1_001L))
        assertNull(policy.evaluate(listOf(candidate), gate, 9L, 1_002L))
        assertNull(policy.evaluate(listOf(candidate), gate, 10L, 1_003L))
        assertNotNull(policy.evaluate(listOf(candidate), gate, 11L, 1_004L))
    }

    @Test fun directionBoundaryDoesNotRestartTheSameOverlappingObjectsConfirmation() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        assertNull(policy.evaluate(listOf(detection(centerX = .37f)), gate, 1L, 1_000L))
        assertNull(policy.evaluate(listOf(detection(centerX = .39f)), gate, 2L, 1_400L))
        assertNotNull(policy.evaluate(listOf(detection(centerX = .37f)), gate, 3L, 1_800L))
    }
    @Test fun twoSameClassObjectsInTheSameZoneSurviveChangingVisualPriority() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(NonMetricObstacleAdvisoryConfig(globalIntervalMs = 0L))
        val delivered = mutableListOf<String>()
        for (i in 0..5) {
            val candidates = listOf(.41f, .59f).mapIndexed { index, center ->
                detection(centerX = center, className = "person").copy(
                    bboxNorm = kr.co.hanium.dreamup.walksafe.depth.RectNorm(center - .07f, .3f, .14f, .6f),
                    detectionConfidence = if (index == i % 2) .99f else .90f)
            }
            policy.evaluate(candidates, gate, i + 1L, 1_000L + i * 400L)?.let { action ->
                delivered += action.key
                assertTrue(policy.claimDelivery(action)); assertTrue(policy.confirmDelivery(action))
            }
        }
        assertEquals(2, delivered.distinct().size)
    }
    @Test fun briefImuGapRetiresStartPermissionButKeepsDeliveredCooldowns() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(NonMetricObstacleAdvisoryConfig(minStableFrames = 1, minStableMs = 0L))
        val candidate = detection(centerX = .5f)
        val action = requireNotNull(policy.evaluate(listOf(candidate), gate, 1L, 1_000L))
        assertTrue(policy.claimDelivery(action)); assertTrue(policy.confirmDelivery(action))
        assertNull(policy.evaluate(emptyList(), gate.copy(imuFresh = false), 2L, 1_001L))
        for (i in 0..5) assertNull(policy.evaluate(listOf(candidate), gate, i + 3L, 1_200L + i * 800L))
        assertNull(policy.evaluate(listOf(candidate), gate, 10L, 6_000L))
    }
    private val gate = NonMetricAdvisoryGate(
        cameraPermissionGranted = true,
        cameraFallbackRunning = true,
        detectorAvailable = true,
        imuFresh = true,
        tmapRouteActive = false,
    )

    @Test
    fun requiresThreeFreshFramesAndKeepsDirectionOnlyInMetadata() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        val candidate = detection(centerX = 0.18f)

        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 1L, nowMs = 1_000L))
        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 2L, nowMs = 1_400L))
        val action = policy.evaluate(listOf(candidate), gate, frameId = 3L, nowMs = 1_700L)

        requireNotNull(action)
        assertEquals(NonMetricObstacleDirection.LEFT, action.direction)
        assertEquals("카메라 보조 안내입니다. 킥보드로 보이는 대상이 있습니다. 주변을 확인하세요.", action.message)
        assertTrue(action.message.contains("킥보드"))
        assertFalse(action.message.contains("TMAP", ignoreCase = true))
        assertTrue(action.validUntilMs > action.observedAtMs)
        listOf(
            "미터",
            "왼쪽",
            "가운데",
            "오른쪽",
            "정면",
            "m 앞",
            "걸음",
            "STOP",
            "HIGH",
            "조향",
            "따라",
            "신고",
            "진동",
            "안전",
        ).forEach { forbidden ->
            assertFalse(action.message.contains(forbidden, ignoreCase = true))
        }
    }

    @Test
    fun routeStateDoesNotGateOrResetThreeFrameStability() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        val candidate = detection(centerX = 0.5f)

        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 1L, nowMs = 1_000L))
        assertNull(
            policy.evaluate(
                listOf(candidate),
                gate.copy(tmapRouteActive = true),
                frameId = 2L,
                nowMs = 1_400L,
            ),
        )
        val action = policy.evaluate(listOf(candidate), gate, frameId = 3L, nowMs = 1_700L)

        requireNotNull(action)
        assertEquals(NonMetricObstacleDirection.CENTER, action.direction)
    }

    @Test
    fun missingFrameResetsStabilityAndNormalTactileBlockStaysInformational() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        val tactile = detection(centerX = 0.5f, className = "normal_tactile_block")

        assertNull(policy.evaluate(listOf(tactile), gate, 1L, 1_000L))
        assertNull(policy.evaluate(emptyList(), gate, 2L, 1_300L))
        assertNull(policy.evaluate(listOf(tactile), gate, 3L, 1_600L))
        assertNull(policy.evaluate(listOf(tactile), gate, 4L, 2_000L))
        val action = policy.evaluate(listOf(tactile), gate, 5L, 2_300L)

        requireNotNull(action)
        assertTrue(action.message.contains("점자블록으로 보이는 대상"))
        assertFalse(action.message.contains("따라"))
    }

    @Test
    fun sameClassAndDirectionStillRequiresSpatialContinuity() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        val first = detection(centerX = 0.41f, width = 0.10f)
        val moved = detection(centerX = 0.59f, width = 0.10f)

        assertNull(policy.evaluate(listOf(first), gate, 1L, 1_000L))
        assertNull(policy.evaluate(listOf(moved), gate, 2L, 1_400L))
        assertNull(policy.evaluate(listOf(moved), gate, 3L, 1_800L))
        assertEquals(
            NonMetricObstacleDirection.CENTER,
            policy.evaluate(listOf(moved), gate, 4L, 2_100L)?.direction,
        )
    }

    @Test
    fun repeatedFrameIdDoesNotCountAsThreeDistinctFrames() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        val candidate = detection(centerX = 0.5f)

        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 1L, nowMs = 1_000L))
        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 1L, nowMs = 1_400L))
        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 1L, nowMs = 1_800L))
        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 2L, nowMs = 2_100L))
        assertEquals(
            NonMetricObstacleDirection.CENTER,
            policy.evaluate(listOf(candidate), gate, frameId = 3L, nowMs = 2_400L)?.direction,
        )
    }

    @Test
    fun repeatedFrameIdDoesNotRefreshObservationOrWarnAfterCooldown() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        val candidate = detection(centerX = 0.5f)

        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 1L, nowMs = 1_000L))
        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 2L, nowMs = 1_400L))
        val first = policy.evaluate(listOf(candidate), gate, frameId = 3L, nowMs = 1_700L)
        requireNotNull(first)
        assertTrue(policy.claimDelivery(first))
        assertTrue(policy.confirmDelivery(first, 1_700L))

        listOf(3_000L, 4_500L, 6_000L, 7_500L, 9_000L, 9_700L).forEach { nowMs ->
            assertNull(policy.evaluate(listOf(candidate), gate, frameId = 3L, nowMs = nowMs))
        }

        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 4L, nowMs = 9_800L))
        assertNull(policy.evaluate(listOf(candidate), gate, frameId = 5L, nowMs = 10_200L))
        val fresh = policy.evaluate(listOf(candidate), gate, frameId = 6L, nowMs = 10_500L)
        requireNotNull(fresh)
        assertNotEquals(first.key, fresh.key)
        assertEquals(10_500L, fresh.observedAtMs)
    }

    @Test
    fun olderFramesCannotStabilizeAnotherCandidateKey() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(
            NonMetricObstacleAdvisoryConfig(globalIntervalMs = 0L, perKeyIntervalMs = 0L),
        )
        val current = detection(centerX = 0.5f)
        val older = detection(centerX = 0.18f, className = "person")

        assertNull(policy.evaluate(listOf(current), gate, 10L, 1_000L))
        assertNull(policy.evaluate(listOf(current), gate, 11L, 1_400L))
        val first = policy.evaluate(listOf(current), gate, 12L, 1_700L)
        requireNotNull(first)
        assertTrue(policy.claimDelivery(first))
        assertTrue(policy.confirmDelivery(first, 1_700L))

        assertNull(policy.evaluate(listOf(older), gate, 1L, 2_000L))
        assertNull(policy.evaluate(listOf(older), gate, 2L, 2_400L))
        assertNull(policy.evaluate(listOf(older), gate, 3L, 2_700L))
        assertNull(policy.evaluate(listOf(older), gate, 13L, 3_000L))
        assertNull(policy.evaluate(listOf(older), gate, 14L, 3_400L))
        val fresh = policy.evaluate(listOf(older), gate, 15L, 3_700L)
        requireNotNull(fresh)
        assertEquals("person|LEFT", fresh.key.substringBefore('#'))
    }

    @Test
    fun olderEmptyFrameCannotCancelCurrentDelivery() {
        val policy = immediatePolicy()
        val candidate = detection(centerX = 0.5f)
        val current = policy.evaluate(listOf(candidate), gate, 10L, 1_000L)
        requireNotNull(current)
        assertTrue(policy.claimDelivery(current))

        assertNull(policy.evaluate(emptyList(), gate, 9L, 1_001L))
        assertTrue(policy.isDeliveryCurrent(current))
        assertTrue(policy.confirmDelivery(current, 1_002L))
    }

    @Test
    fun duplicateFrameCanExpireReservationButCannotCreateItsReplacement() {
        val policy = immediatePolicy(actionTtlMs = 1_500L)
        val candidate = detection(centerX = 0.5f)
        val expired = policy.evaluate(listOf(candidate), gate, 1L, 1_700L)
        requireNotNull(expired)

        assertNull(policy.evaluate(listOf(candidate), gate, 1L, 3_201L))
        assertFalse(policy.isDeliveryCurrent(expired))
        assertFalse(policy.claimDelivery(expired))
        assertNull(policy.evaluate(listOf(candidate), gate, 1L, 3_300L))

        val fresh = policy.evaluate(listOf(candidate), gate, 2L, 3_301L)
        requireNotNull(fresh)
        assertEquals(3_301L, fresh.observedAtMs)
    }

    @Test
    fun rejectsMissingCapabilityDistantBoxesAndNonObstacleClasses() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy()
        val closeObstacle = detection(centerX = 0.5f)

        assertNull(policy.evaluate(listOf(closeObstacle), gate.copy(imuFresh = false), 1L, 1_000L))
        assertNull(policy.evaluate(listOf(closeObstacle), gate.copy(cameraFallbackRunning = false), 2L, 1_400L))
        assertNull(policy.evaluate(listOf(closeObstacle), gate.copy(cameraPermissionGranted = false), 31L, 1_900L))
        assertNull(policy.evaluate(listOf(closeObstacle), gate.copy(detectorAvailable = false), 32L, 2_000L))
        assertNull(
            policy.evaluate(
                listOf(detection(centerX = 0.5f, y = 0.05f, height = 0.2f)),
                gate,
                4L,
                2_200L,
            ),
        )
        assertNull(
            policy.evaluate(
                listOf(detection(centerX = 0.5f, className = "damaged_tactile_block")),
                gate,
                5L,
                2_600L,
            ),
        )
        assertNull(
            policy.evaluate(
                listOf(detection(centerX = 0.5f, className = "tactile_damage_area")),
                gate,
                6L,
                3_000L,
            ),
        )
    }

    @Test
    fun supportedObstacleClassesUseShortKoreanCategoryLabels() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(
            NonMetricObstacleAdvisoryConfig(
                minStableFrames = 1,
                minStableMs = 0L,
                globalIntervalMs = 0L,
                perKeyIntervalMs = 0L,
            ),
        )
        // The current model shares short vehicle/scooter labels across metric and camera-only speech.
        val expectedLabels = mapOf(
            "person" to "사람으로",
            "traffic_cone" to "안전 고깔로",
            "bicycle" to "자전거로",
            "car" to "차량으로",
            "motorcycle" to "차량으로",
            "bus" to "차량으로",
            "truck" to "차량으로",
            "curb_step" to "턱으로",
            "uneven_sidewalk" to "고르지 않은 보도로",
            "e_scooter_obstruction" to "킥보드로",
        )

        expectedLabels.forEach { (className, label) ->
            policy.reset()
            val action = policy.evaluate(
                detections = listOf(detection(centerX = 0.5f, className = className)),
                gate = gate,
                frameId = 1L,
                nowMs = 1_000L,
            )
            requireNotNull(action)
            assertEquals("카메라 보조 안내입니다. $label 보이는 대상이 있습니다. 주변을 확인하세요.", action.message)
        }
    }

    @Test
    fun usesBoundedGlobalAndPerDirectionCooldowns() {
        val policy = AndroidNonMetricObstacleAdvisoryPolicy(
            NonMetricObstacleAdvisoryConfig(
                minStableFrames = 3,
                minStableMs = 700L,
                globalIntervalMs = 2_000L,
                perKeyIntervalMs = 5_000L,
                actionTtlMs = 1_200L,
            ),
        )
        val center = detection(centerX = 0.5f)
        val right = detection(centerX = 0.82f, className = "person")

        assertNull(policy.evaluate(listOf(center), gate, 1L, 1_000L))
        assertNull(policy.evaluate(listOf(center), gate, 2L, 1_400L))
        val first = policy.evaluate(listOf(center), gate, 3L, 1_700L)
        requireNotNull(first)
        assertEquals(NonMetricObstacleDirection.CENTER, first.direction)
        assertTrue(policy.claimDelivery(first))
        assertTrue(policy.confirmDelivery(first, 1_700L))
        assertNull(policy.evaluate(listOf(right), gate, 4L, 2_000L))
        assertNull(policy.evaluate(listOf(right), gate, 5L, 2_400L))
        assertNull(policy.evaluate(listOf(right), gate, 6L, 2_700L))
        val second = policy.evaluate(listOf(right), gate, 7L, 3_800L)
        requireNotNull(second)
        assertEquals(NonMetricObstacleDirection.RIGHT, second.direction)
        assertTrue(policy.claimDelivery(second))
        assertTrue(policy.confirmDelivery(second, 3_800L))
        assertNull(policy.evaluate(listOf(center), gate, 8L, 5_000L))
        assertNull(policy.evaluate(listOf(center), gate, 9L, 5_400L))
        assertNull(policy.evaluate(listOf(center), gate, 10L, 5_700L))
        val third = policy.evaluate(listOf(center), gate, 11L, 6_800L)
        requireNotNull(third)
        assertEquals(NonMetricObstacleDirection.CENTER, third.direction)
        assertTrue(policy.claimDelivery(third))
        assertTrue(policy.confirmDelivery(third, 6_800L))
    }

    @Test
    fun equalSeverityAdvisoriesUseBoundedFifoIncludingTheActiveDelivery() {
        val policy = immediatePolicy()
        val detections = listOf(
            detection(centerX = 0.5f, className = "e_scooter_obstruction"),
            detection(centerX = 0.5f, className = "person"),
            detection(centerX = 0.5f, className = "bicycle"),
            detection(centerX = 0.5f, className = "car"),
        )

        val first = policy.evaluate(detections, gate, 1L, 1_000L)
        requireNotNull(first)
        assertEquals("e_scooter_obstruction|CENTER", first.key.substringBefore('#'))
        assertTrue(policy.claimDelivery(first))
        assertNull(policy.evaluate(detections, gate, 2L, 1_001L))

        assertTrue(policy.confirmDelivery(first, 1_002L))
        val second = policy.evaluate(detections.drop(1), gate, 3L, 1_003L)
        requireNotNull(second)
        assertEquals("person|CENTER", second.key.substringBefore('#'))
        assertTrue(policy.claimDelivery(second))
        assertTrue(policy.confirmDelivery(second, 1_004L))
        val third = policy.evaluate(detections.drop(2), gate, 4L, 1_005L)
        requireNotNull(third)
        assertEquals("bicycle|CENTER", third.key.substringBefore('#'))
    }

    @Test
    fun failedDeliveryDoesNotConsumeCooldown() {
        val policy = immediatePolicy(globalIntervalMs = 4_000L, perKeyIntervalMs = 8_000L)
        val candidate = detection(centerX = 0.5f)
        val failed = policy.evaluate(listOf(candidate), gate, 1L, 1_000L)
        requireNotNull(failed)

        assertTrue(policy.claimDelivery(failed))
        assertTrue(policy.rejectDelivery(failed))
        val retry = policy.evaluate(listOf(candidate), gate, 2L, 1_001L)

        requireNotNull(retry)
        assertEquals(failed.key, retry.key)
        assertFalse(policy.confirmDelivery(failed, 1_001L))
    }

    @Test
    fun gateLossDropsTheActiveReservationAndQueue() {
        val policy = immediatePolicy()
        val first = policy.evaluate(
            listOf(detection(centerX = 0.5f), detection(centerX = 0.5f, className = "person")),
            gate,
            1L,
            1_000L,
        )
        requireNotNull(first)
        assertTrue(policy.claimDelivery(first))

        assertNull(policy.evaluate(emptyList(), gate.copy(imuFresh = false), 2L, 1_001L))
        assertFalse(policy.confirmDelivery(first, 1_002L))
    }

    @Test
    fun candidateLossRevokesStartButRetainsTheClaimedCompletionReceipt() {
        val policy = immediatePolicy()
        val candidate = detection(centerX = 0.5f)
        val first = policy.evaluate(listOf(candidate), gate, 1L, 1_000L)
        requireNotNull(first)
        assertTrue(policy.claimDelivery(first))
        assertTrue(policy.isDeliveryCurrent(first))

        assertNull(policy.evaluate(emptyList(), gate, 2L, 1_001L))
        assertFalse(policy.isDeliveryCurrent(first))
        assertTrue(policy.hasClaimedDelivery(first))
        assertTrue(policy.confirmDelivery(first, 1_002L))
        assertFalse(policy.hasClaimedDelivery(first))
    }

    @Test
    fun equalValuedReplacementCannotBeClaimedConfirmedOrRejectedByTheOldReceipt() {
        val policy = immediatePolicy()
        val candidate = detection(centerX = 0.5f)
        val first = requireNotNull(policy.evaluate(listOf(candidate), gate, 1L, 1_000L))
        assertTrue(policy.claimDelivery(first))
        policy.reset()
        val replacement = requireNotNull(policy.evaluate(listOf(candidate), gate, 1L, 1_000L))
        assertEquals(first, replacement)

        assertFalse(policy.claimDelivery(first))
        assertTrue(policy.claimDelivery(replacement))
        assertFalse(policy.hasClaimedDelivery(first))
        assertFalse(policy.confirmDelivery(first, 1_001L))
        assertFalse(policy.rejectDelivery(first))
        assertTrue(policy.hasClaimedDelivery(replacement))
        assertTrue(policy.confirmDelivery(replacement, 1_001L))
    }

    @Test
    fun candidateLossBeforeClaimInvalidatesTheReservation() {
        val policy = immediatePolicy()
        val candidate = detection(centerX = 0.5f)
        val reserved = policy.evaluate(listOf(candidate), gate, 1L, 1_000L)
        requireNotNull(reserved)
        assertTrue(policy.isDeliveryCurrent(reserved))

        assertNull(policy.evaluate(emptyList(), gate, 2L, 1_001L))

        assertFalse(policy.isDeliveryCurrent(reserved))
        assertFalse(policy.claimDelivery(reserved))
    }

    @Test
    fun reservationExpiredBeforeClaimIsDropped() {
        val policy = immediatePolicy(actionTtlMs = 100L)
        val candidate = detection(centerX = 0.5f)
        val expired = policy.evaluate(listOf(candidate), gate, 1L, 1_000L)
        requireNotNull(expired)

        val replacement = policy.evaluate(listOf(candidate), gate, 2L, 1_101L)

        requireNotNull(replacement)
        assertFalse(policy.claimDelivery(expired))
        assertEquals(1_101L, replacement.observedAtMs)
        assertTrue(policy.claimDelivery(replacement))
        assertTrue(policy.confirmDelivery(replacement, 1_102L))
    }

    private fun immediatePolicy(
        globalIntervalMs: Long = 0L,
        perKeyIntervalMs: Long = 10_000L,
        actionTtlMs: Long = 1_500L,
    ): AndroidNonMetricObstacleAdvisoryPolicy = AndroidNonMetricObstacleAdvisoryPolicy(
        NonMetricObstacleAdvisoryConfig(
            minStableFrames = 1,
            minStableMs = 0L,
            globalIntervalMs = globalIntervalMs,
            perKeyIntervalMs = perKeyIntervalMs,
            actionTtlMs = actionTtlMs,
            pendingQueueCapacity = 3,
        ),
    )

    private fun detection(
        centerX: Float,
        className: String = "e_scooter_obstruction",
        y: Float = 0.42f,
        width: Float = 0.24f,
        height: Float = 0.48f,
    ): DetectionCandidate = DetectionCandidate(
        className = className,
        detectionConfidence = 0.86f,
        bboxNorm = RectNorm(
            x = centerX - width / 2f,
            y = y,
            width = width,
            height = height,
        ),
    )
}


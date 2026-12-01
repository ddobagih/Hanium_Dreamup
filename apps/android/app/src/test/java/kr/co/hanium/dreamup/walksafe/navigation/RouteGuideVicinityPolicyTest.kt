package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.FilteredRoutePosition
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteCorridorMatcher
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteCorridorMatcherConfig
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteHeadingEstimate
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchQuality
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteGuideVicinityPolicyTest {
    @Test fun admitsUnambiguousLowAsProgressRatherThanDirectionOnly() {
        for (enabled in listOf(false, true)) {
            val nav = navigator(cornerRoute(), enabled)
            val update = update(nav, point(5.0), heading = 0.0)
            assertEquals(RouteMatchReason.LOW_CONFIDENCE, nav.currentRouteMatch()?.reason)
            assertEquals(RouteMatchQuality.LOW, nav.currentRouteMatch()?.quality)
            if (enabled) {
                assertNotNull(nav.currentAcceptedRouteMatchFor(1_000L))
                assertFalse(update.directionOnly)
                assertEquals(0, update.guideIndex)
                assertNotNull(update.instruction)
                assertFalse(update.instruction.orEmpty().contains("꺾으세요"))
            } else {
                assertNull(nav.currentAcceptedRouteMatchFor(1_000L))
            }
        }
    }

    @Test fun ambiguousAndMalformedLowResultsAreNotAdmitted() {
        val route = cornerRoute()
        val position = FilteredRoutePosition(point(75.0), 3.0, 1_000L, heading = RouteHeadingEstimate(0.0, 8.0))
        val match = RouteCorridorMatcher(RouteCorridorMatcherConfig(allowReverseTravel = true))
            .match("route", route.polyline, position, evaluatedAtElapsedRealtimeMs = 1_000L)
        assertEquals(RouteMatchQuality.LOW, match.quality)
        assertTrue(match.usableForNavigation(true))
        for (reason in RouteMatchReason.entries - setOf(RouteMatchReason.LOW_CONFIDENCE, RouteMatchReason.MATCHED)) {
            assertFalse(reason.name, match.copy(reason = reason).usableForNavigation(true))
        }
        for (malformed in listOf(
            match.copy(segmentIndex = null),
            match.copy(segmentIndex = -1),
            match.copy(matchedPoint = null),
            match.copy(matchedPoint = RoutePoint(Double.NaN, 0.0)),
            match.copy(geometricProgressM = Double.POSITIVE_INFINITY),
            match.copy(crossTrackDistanceM = -1.0),
            match.copy(segmentFraction = 1.1),
            match.copy(bearingDeg = Float.NaN),
        )) assertFalse(malformed.toString(), malformed.usableForNavigation(true))
        val alignment = RouteAlignmentSelector(true).select(route, position, match, 1_000L, 35.0)
        assertEquals(RouteAlignmentReason.CURRENT_SEGMENT, alignment.diagnostic.reason)
        assertEquals(match.segmentIndex, alignment.diagnostic.segmentIndex)
        val ambiguous = RouteAlignmentSelector(true).select(route, position,
            match.copy(reason = RouteMatchReason.AMBIGUOUS_CANDIDATES), 1_000L, 35.0)
        assertEquals(RouteAlignmentReason.BRANCH_AMBIGUOUS, ambiguous.diagnostic.reason)
        assertNull(ambiguous.bearingDegrees)
    }

    @Test fun bothCoordinatesAndRouteProgressMustBeWithinTenMeters() {
        val ordinary = straightRoute(guide(80, 11), guide(85, 11))
        assertEquals(0, update(navigator(ordinary), point(69.99)).guideIndex)
        assertEquals(1, update(navigator(ordinary), point(70.0)).guideIndex)
        assertEquals(0, update(navigator(ordinary), point(69.99), filtered = point(75.0)).guideIndex)
        assertEquals(0, update(navigator(ordinary), point(75.0), filtered = point(75.0, 10.0),
            filteredAccuracyM = 5.0).guideIndex)
        val scaled = ordinary.copy(summary = WalkingRouteSummary(320, 160), guidePoints = listOf(
            guide(80, 11).copy(distanceFromStartM = 160), guide(85, 11).copy(distanceFromStartM = 170),
        ))
        assertEquals(0, update(navigator(scaled), point(73.0)).guideIndex)
        assertEquals(1, update(navigator(scaled), point(75.0)).guideIndex)
    }

    @Test fun onlyOneOrdinaryGuideAdvancesPerFreshRawAndFilteredFix() {
        val nav = navigator(straightRoute(guide(80, 11), guide(85, 11), guide(90, 11)))
        assertEquals(1, update(nav, point(75.0)).guideIndex)
        update(nav, point(75.0), nowMs = 1_500L, rawAtMs = 1_000L, filteredAtMs = 1_000L)
        assertEquals(1, update(nav, point(75.0), nowMs = 2_000L, rawAtMs = 1_000L).guideIndex)
        assertEquals(2, update(nav, point(75.0), nowMs = 3_000L).guideIndex)
    }

    @Test fun activeTurnStartsAtEightRouteMetersRatherThanAtNine() {
        val route = cornerRoute()
        val early = update(navigator(route), point(71.0))
        assertFalse(early.speechCueToken?.isVerifiedTurnApproach == true)
        val near = update(navigator(route), point(72.0))
        assertTrue(near.speechCueToken?.isVerifiedTurnApproach == true)
        assertTrue(near.instruction.orEmpty(), near.instruction.orEmpty().contains("3시 방향으로 꺾으세요"))
    }

    @Test fun straightProjectionDoesNotConsumeTurnInVicinityButOutsidePassageStillWorks() {
        val nav = navigator(straightRoute(guide(80, 13), guide(85, 12)))
        for ((index, east) in listOf(72.0, 80.0, 84.0, 84.0, 88.0).withIndex()) {
            val result = update(nav, point(east), nowMs = 1_000L + index * 2_000L)
            assertEquals("east=$east", 0, result.guideIndex)
            val instruction = result.instruction.orEmpty()
            assertTrue(instruction, instruction.contains("안내 지점 부근"))
            assertTrue(instruction, instruction.contains("3시 방향으로 꺾으세요"))
            assertFalse(instruction.contains("통과 여부"))
        }
        val outsideSpeechWindow = update(navigator(straightRoute(guide(80, 13))), point(89.0))
        assertEquals(0, outsideSpeechWindow.guideIndex)
        assertFalse(outsideSpeechWindow.speechCueToken?.isVerifiedTurnApproach == true)
        assertEquals(1, update(nav, point(91.0), nowMs = 11_000L).guideIndex)
        assertEquals(1, update(nav, point(91.0), nowMs = 13_000L).guideIndex)
    }

    @Test fun outgoingTurnNeedsBothObservationsBeyondVertexErrorRadii() {
        val nav = navigator(cornerRoute())
        val vertex = point(80.0)
        val outgoing = point(80.0, -7.0)
        assertEquals(0, update(nav, vertex).guideIndex)
        assertEquals(0, update(nav, vertex, nowMs = 4_000L, filtered = outgoing, heading = 180.0).guideIndex)
        assertEquals(0, update(nav, outgoing, nowMs = 7_000L, rawAccuracyM = 8f, heading = 180.0).guideIndex)
        assertNull(update(nav, outgoing, nowMs = 10_000L, heading = 180.0).guideIndex)
    }

    @Test fun kakaoWithoutCompassSpeaksOneTurnAndOnlyContinuesAfterPairedOutgoingFix() {
        val route = cornerRoute().copy(provider = KAKAO_WALKING_PROVIDER)
        val nav = navigator(route)
        fun observe(at: Long, raw: RoutePoint, filtered: RoutePoint = raw): RouteNavigatorUpdate =
            nav.update(fix(raw, at, 2f), at, false, FilteredRoutePosition(filtered, 2.0, at),
                facingUnavailableReason = RouteCompassHeadingReason.SENSOR_STALLED)

        val approach = observe(1_000L, point(70.0))
        assertFalse(approach.instruction.orEmpty().contains("꺾으세요"))
        val turn = observe(4_000L, point(75.0))
        assertEquals("걸어오던 방향 기준, 3시 방향으로 꺾으세요.", turn.instruction)
        assertTrue(nav.reserveInstruction(turn))
        assertTrue(nav.isInstructionCurrent(turn, 4_000L, null))
        nav.acknowledgeInstruction(turn, 4_000L)

        for (time in 5_000L..9_000L step 1_000L) {
            val stationary = observe(time, point(75.0))
            assertEquals(0, stationary.guideIndex)
            assertNull(stationary.instruction)
        }
        val mismatched = observe(12_000L, point(80.0), point(80.0, -4.0))
        assertEquals(0, mismatched.guideIndex)
        assertNull(mismatched.instruction)
        val moving = observe(15_000L, point(80.0, -7.0))
        assertEquals("compassless_turn_exit", moving.reason)
        assertEquals("가던 방향으로 계속 가세요.", moving.instruction)
        assertTrue(nav.reserveInstruction(moving))
        assertTrue(nav.isInstructionStartContextCurrent(moving, 15_000L))
        assertTrue(nav.isInstructionCurrent(moving, 15_000L, null))
        nav.acknowledgeInstruction(moving, 15_000L)
        assertNull(observe(17_000L, point(80.0, -9.0)).instruction)
    }

    @Test fun completedClockTurnDoesNotRepeatAndSplitOutgoingLegAdvancesByMeasurement() {
        val route = cornerRoute().copy(
            polyline = listOf(point(0.0), point(80.0), point(80.0, -2.0), point(80.0, -80.0)),
            guidePoints = listOf(guide(77, 13),
                WalkingRouteGuidePoint(1, point(80.0, -40.0), null, 120, 40, turnType = 11)),
        )
        val nav = navigator(route)
        val approach = update(nav, point(60.0))
        assertFalse(approach.instruction.orEmpty().contains("꺾으세요"))
        val vertex = update(nav, point(80.0), nowMs = 3_000L)
        assertTrue(vertex.instruction, vertex.instruction.orEmpty().contains("3시 방향으로 꺾으세요"))
        nav.reserveInstruction(vertex)
        nav.acknowledgeInstruction(vertex, 3_100L)

        // Turning in place must not consume the guide or trigger the old periodic turn cue.
        val rotated = update(nav, point(80.0), nowMs = 16_000L, heading = 180.0)
        assertNull(rotated.instruction)
        assertEquals("guidance_already_completed", rotated.reason)
        fun heading(atMs: Long, degrees: Double) = RouteFacingObservation(degrees, 5.0, atMs)
        assertNull(nav.retryGuidance(16_200L, heading(16_200L, 211.0))?.instruction)
        assertNull(nav.retryGuidance(16_400L, heading(16_400L, 205.0))?.instruction)
        assertNull(nav.retryGuidance(16_600L, heading(16_400L, 205.0))?.instruction)
        val aligned = requireNotNull(nav.retryGuidance(16_650L, heading(16_650L, 205.0)))
        assertEquals(0, aligned.guideIndex)
        assertEquals("방향이 맞았습니다. 12시 방향으로 가세요.", aligned.instruction)
        assertTrue(nav.reserveInstruction(aligned))
        assertFalse(nav.isInstructionCurrent(aligned, 16_700L, heading(16_700L, 211.0)))
        assertTrue(nav.isInstructionCurrent(aligned, 16_750L, heading(16_750L, 205.0)))
        assertTrue(nav.isInstructionStartContextCurrent(aligned, 16_750L))
        // A fix on the second piece passes the old guide while the straight cue is still playing.
        val passed = update(nav, point(80.0, -5.0), nowMs = 19_000L, heading = 180.0)
        assertFalse(passed.cancelStaleNavigationSpeech)
        assertNull(passed.instruction)
        assertTrue(nav.isInstructionStartContextCurrent(aligned, 19_000L))
        assertFalse(nav.isInstructionCurrent(aligned, 19_000L, heading(19_000L, 0.0)))
        assertTrue(nav.isInstructionCurrent(aligned, 19_000L, heading(19_000L, 180.0)))
        assertTrue(nav.isInstructionCompletionCurrent(aligned, 19_000L))
        nav.acknowledgeInstruction(aligned, 19_000L)

        val next = update(nav, point(80.0, -8.0), nowMs = 22_000L, heading = 180.0)
        assertEquals(1, next.guideIndex)
        assertNotNull(next.instruction)
        assertFalse(next.instruction.orEmpty().contains("3시 방향으로 꺾으세요"))
    }

    @Test fun liningUpBeforeTheActualCornerDoesNotAuthorizeWalkingStraight() {
        val nav = navigator(cornerRoute())
        val beforeCorner = update(nav, point(72.0))
        assertTrue(beforeCorner.instruction.orEmpty().contains("3시 방향으로 꺾으세요"))
        assertTrue(nav.reserveInstruction(beforeCorner))
        nav.acknowledgeInstruction(beforeCorner, 1_100L)
        for (atMs in listOf(1_250L, 1_500L)) {
            assertNull(nav.retryGuidance(atMs, RouteFacingObservation(180.0, 5.0, atMs))?.instruction)
        }
    }

    @Test fun overshootOutsideVicinityKeepsCheckedPassageOverview() {
        val nav = navigator(cornerRoute())
        update(nav, point(70.0))
        val raw = point(80.0, 16.0)
        val result = update(nav, raw, nowMs = 4_000L, filtered = point(80.0, -1.0), heading = 180.0)
        assertEquals(0, result.guideIndex)
        assertEquals("다음 안내 지점에는 경로 기준 3시 방향 회전이 있습니다. 안내 지점 통과 여부를 확인 중입니다.",
            nav.currentInstruction(fix(raw, 4_000L, 3f)))
    }

    @Test fun vicinityDoesNotPassCrossingOrDestinationAndLowCannotConfirmArrival() {
        for (type in listOf(211, 201)) {
            val nav = navigator(straightRoute(guide(80, type)))
            val result = update(nav, point(75.0))
            assertEquals(0, result.guideIndex)
            assertFalse(result.arrived)
            assertFalse(result.arrivalCandidate)
            assertFalse(result.instruction.orEmpty().contains("건너세요"))
            val lowOutside = update(navigator(straightRoute(guide(80, type))), point(91.0), heading = 0.0)
            assertEquals(0, lowOutside.guideIndex)
        }
        val nav = navigator(straightRoute())
        for (time in listOf(1_000L, 4_000L)) {
            val result = update(nav, point(158.0), nowMs = time, heading = 0.0)
            assertEquals(RouteMatchQuality.LOW, nav.currentRouteMatch()?.quality)
            assertNotNull(nav.currentAcceptedRouteMatchFor(time))
            assertFalse(result.arrivalCandidate)
            assertFalse(result.arrived)
        }
        assertFalse(update(nav, point(158.0), nowMs = 5_000L).arrivalCandidate)
        assertTrue(update(nav, point(158.0), nowMs = 8_000L).arrivalCandidate)
    }

    @Test fun navigationOnlyFixCannotJoinAnExplicitlyPendingRoute() {
        val route = straightRoute(guide(80, 11))
        val nav = navigator(route).apply { setRoute(route, waitForInitialRouteJoin = true) }
        val point = point(75.0)
        val raw = fix(point, 1_000L, 3f).copy(navigationOnly = true)
        nav.update(raw, 1_000L, false,
            FilteredRoutePosition(point, 3.0, 1_000L, heading = RouteHeadingEstimate(0.0, 8.0)))
        assertTrue(nav.isWaitingForInitialRouteJoin())
        assertNull(nav.currentAcceptedRouteMatchFor(1_000L))
        assertNull(update(nav, point, nowMs = 2_000L).guideIndex)
        assertFalse(nav.isWaitingForInitialRouteJoin())
    }

    @Test fun invalidExpiredAndFutureFixesStillCannotGrantProgressOrSpeech() {
        for ((p, measuredAt, evaluatedAt) in listOf(
            Triple(RoutePoint(Double.NaN, 0.0), 1_000L, 1_000L),
            Triple(point(75.0), 1_000L, 11_001L),
            Triple(point(75.0), 1_001L, 1_000L),
        )) {
            val nav = navigator(cornerRoute())
            val result = update(nav, p, nowMs = evaluatedAt, rawAtMs = measuredAt, filteredAtMs = measuredAt)
            assertNull(nav.currentAcceptedRouteMatchFor(measuredAt))
            assertNull(result.speechCueToken)
        }
    }

    private fun navigator(route: WalkingRoute, enabled: Boolean = true) = RouteNavigator(RouteNavigatorConfig(
        routeGuideVicinityEnabled = enabled, directionRecheckGraceMs = 0L, guidanceIntervalMs = 0L,
    )).apply { setRoute(route) }

    private fun straightRoute(vararg guides: WalkingRouteGuidePoint) = WalkingRoute("TEST", WalkingRouteSummary(160, 160),
        listOf(point(0.0), point(160.0)), guides.toList())

    private fun cornerRoute() = straightRoute(guide(80, 13)).copy(
        polyline = listOf(point(0.0), point(80.0), point(80.0, -80.0)),
    )

    private fun guide(eastM: Int, type: Int) = WalkingRouteGuidePoint(0, point(eastM.toDouble()),
        null, eastM, 160 - eastM, turnType = type)

    private fun update(
        nav: RouteNavigator,
        raw: RoutePoint,
        nowMs: Long = 1_000L,
        filtered: RoutePoint = raw,
        rawAtMs: Long = nowMs,
        filteredAtMs: Long = nowMs,
        rawAccuracyM: Float = 3f,
        filteredAccuracyM: Double = 3.0,
        heading: Double = 90.0,
    ) = nav.update(fix(raw, rawAtMs, rawAccuracyM), nowMs, false,
        FilteredRoutePosition(filtered, filteredAccuracyM, filteredAtMs, heading = RouteHeadingEstimate(heading, 8.0)),
        facingObservation = RouteFacingObservation(if (heading == 180.0) 180.0 else 90.0, 5.0, nowMs))

    private fun fix(point: RoutePoint, atMs: Long, accuracyM: Float) =
        TrustedLocation(point.latitude, point.longitude, accuracyM, atMs)

    private fun point(eastM: Double, northM: Double = 0.0) =
        RoutePoint(northM / 111_194.92664455874, eastM / 111_194.92664455874)
}

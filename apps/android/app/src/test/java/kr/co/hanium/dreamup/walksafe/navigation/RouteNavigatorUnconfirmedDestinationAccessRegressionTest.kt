package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.FilteredRoutePosition
import kr.co.hanium.dreamup.walksafe.navigation.positioning.HorizontalUncertaintyKind
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchQuality
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchReason
import org.junit.Assert.*
import org.junit.Test

/** S07-11/38: provider coordinates are not a verified entrance or final walking connection. */
class RouteNavigatorUnconfirmedDestinationAccessRegressionTest {
    @Test fun zeroGapNoorPointKeepsUnknownAccessAcrossUpdateManualAndRetry() {
        assertZeroGapNotice(DestinationCoordinateKind.NOOR)
    }

    @Test fun zeroGapFrontPointIsAlsoAnUnverifiedEntrance() {
        assertZeroGapNotice(DestinationCoordinateKind.FRONT)
    }

    @Test fun legacyMissingProvenanceStillDoesNotVerifyAnEntrance() {
        val nav = navigator(evidence = null)
        walk(nav)
        assertEndNotice(sample(nav, 190.0, 61_000L))
        assertTrue(nav.currentInstruction(fix(190.0, 61_000L)).orEmpty().contains("경로 종점"))
    }

    @Test fun automaticQuestionRetainsAccessUncertaintyWithoutChangingUserAck() {
        val nav = navigator()
        walk(nav)
        assertFalse(sample(nav, 190.0, 61_000L).arrivalCandidate)
        listOf(62_000L, 63_000L).forEach { at ->
            assertFalse(sample(nav, 200.0, at).arrivalCandidate)
        }
        val question = sample(nav, 200.0, 64_000L)
        assertTrue(question.arrivalCandidate)
        assertFalse(question.arrived)
        assertEquals("arrival_confirmation_required", question.reason)
        assertEquals("도착했습니다. 안내를 종료합니다", question.instruction)
        val token = requireNotNull(nav.pendingDecisionToken())
        assertTrue(nav.confirmArrival(token).arrived)
        assertFalse(nav.hasRoute())
    }

    @Test fun shortenedKakaoRouteConfirmsAtGuidanceEndWithoutReachingThePoi() {
        assertArrivalAtRouteEnd(KAKAO_WALKING_PROVIDER)
    }

    @Test fun osmRouteConfirmsAtTheReturnedGuidanceEndWithoutReachingThePoi() {
        assertArrivalAtRouteEnd(OSM_WALKING_PROVIDER)
    }

    @Test fun lowTerminalMatchWithForwardApproachOffersAccessNoticeThenConfirms() {
        val nav = relayTerminalNavigator()
        assertFalse(terminalSample(nav, 191.0, 1_000L).arrivalCandidate)
        assertFalse(terminalSample(nav, 194.0, 2_000L).arrivalCandidate)
        val terminal = terminalSample(nav, 200.0, 3_000L)
        assertEquals(RouteMatchQuality.LOW, nav.currentRouteMatch()?.quality)
        assertEquals(RouteMatchReason.LOW_CONFIDENCE, nav.currentRouteMatch()?.reason)
        assertEquals(RouteAlignmentReason.NEAR_ROUTE_END, terminal.routeAlignmentDiagnostic?.reason)
        assertTrue(terminal.instruction.orEmpty().contains("안내 종점 부근입니다"))
        assertFalse(requireNotNull(terminal.speechCueToken).requiresFacingEvidence)
        assertFalse(terminal.arrivalCandidate)
        assertFalse(terminalSample(nav, 200.0, 4_000L).arrivalCandidate)
        val confirmed = terminalSample(nav, 200.0, 5_000L)
        assertTrue(confirmed.arrivalCandidate)
        assertTrue(confirmed.instruction.orEmpty().contains("안내 경로의 끝에 도착했습니다"))
    }

    @Test fun stationaryLowFixesAtTheEndpointCannotStartAutomaticArrival() {
        val nav = relayTerminalNavigator()
        for (at in 1_000L..6_000L step 1_000L) {
            val terminal = terminalSample(nav, 200.0, at)
            assertEquals(RouteMatchQuality.LOW, nav.currentRouteMatch()?.quality)
            assertFalse(terminal.arrivalCandidate)
            assertTrue(nav.arrivalDiagnosticLine(terminal.reason, at).contains("reason=route_match_unverified"))
        }
        assertTrue(nav.nearbyArrivalConfirmationAvailable(6_000L))
    }

    @Test fun rawAndFilteredFixesMustKeepAgreeingThroughTheArrivalDwell() {
        val nav = relayTerminalNavigator()
        terminalSample(nav, 191.0, 1_000L)
        terminalSample(nav, 194.0, 2_000L)
        val drifted = terminalSample(nav, 194.0, 3_000L, filteredEastM = 190.0)
        assertTrue(nav.arrivalDiagnosticLine(drifted.reason, 3_000L).contains("reason=filtered_destination_outside_radius"))
        assertFalse(terminalSample(nav, 200.0, 4_000L, rawEastM = 190.0).arrivalCandidate)
        // Four seconds have passed since the first qualified sample; the broken sequence cannot count.
        assertFalse(terminalSample(nav, 200.0, 6_000L).arrivalCandidate)
    }

    @Test fun lowTerminalApproachDoesNotBypassAnUnpassedCrosswalk() {
        val nav = relayTerminalNavigator(
            WalkingRouteGuidePoint(0, point(193.0), null, 193, 7, turnType = 211),
        )
        terminalSample(nav, 191.0, 1_000L)
        terminalSample(nav, 194.0, 2_000L)
        for (at in 3_000L..7_000L step 1_000L) {
            val terminal = terminalSample(nav, 200.0, at)
            assertFalse(terminal.arrivalCandidate)
            assertTrue(nav.arrivalDiagnosticLine(terminal.reason, at).contains("reason=protected_guide_pending"))
            assertFalse(terminal.instruction.orEmpty().contains("안내 종점 부근입니다"))
        }
    }

    @Test fun kakaoTerminalApproachCarriesDwellAcrossWeakAdjacentMatches() {
        val nav = kakaoSplitTerminalNavigator()
        val fixes = listOf(188.0 to 188.0, 190.0 to 189.5, 192.0 to 191.6,
            192.6 to 192.7, 193.6 to 193.2, 194.5 to 194.0, 195.0 to 194.7)
        fixes.forEachIndexed { index, (raw, filtered) ->
            val at = (index + 1) * 1_000L
            val update = terminalSample(nav, filtered, at, rawEastM = raw, filteredEastM = filtered)
            if (index == fixes.lastIndex) {
                assertTrue(nav.arrivalDiagnosticLine(update.reason, at), update.arrivalCandidate)
            } else assertFalse(update.arrivalCandidate)
            if (index == 3) {
                assertEquals(RouteMatchQuality.LOW, nav.currentRouteMatch()?.quality)
                assertTrue(nav.arrivalDiagnosticLine(update.reason, at).contains("collecting_terminal_approach_evidence"))
            }
        }
    }

    @Test fun kakaoWeakFixesAlreadyInsideTheEndpointCannotInventAnApproach() {
        val nav = kakaoSplitTerminalNavigator()
        for (at in 1_000L..8_000L step 1_000L) {
            assertFalse(terminalSample(nav, 198.0, at).arrivalCandidate)
        }
        assertTrue(nav.nearbyArrivalConfirmationAvailable(8_000L))
    }

    private fun kakaoSplitTerminalNavigator() = RouteNavigator(
        RouteNavigatorConfig(guidanceIntervalMs = 0L, routeGuideVicinityEnabled = true),
    ).apply {
        val end = point(200.0)
        setRoute(route().copy(provider = KAKAO_WALKING_PROVIDER,
            polyline = listOf(point(0.0), point(190.0), end),
            guidePoints = listOf(WalkingRouteGuidePoint(0, end, null, 200, 0, turnType = 201))),
            destination = end, announceStartSummary = false)
    }

    private fun relayTerminalNavigator(vararg guides: WalkingRouteGuidePoint) =
        RouteNavigator(RouteNavigatorConfig(guidanceIntervalMs = 0L, routeGuideVicinityEnabled = true)).apply {
            val endMarker = WalkingRouteGuidePoint(guides.size, point(200.0), null, 200, 0, turnType = 201)
            setRoute(route().copy(provider = OSM_WALKING_PROVIDER, guidePoints = guides.toList() + endMarker),
                destination = point(240.0), announceStartSummary = false)
        }

    private fun terminalSample(
        nav: RouteNavigator, eastM: Double, at: Long, rawEastM: Double = eastM, filteredEastM: Double = eastM,
    ): RouteNavigatorUpdate {
        val north = 7.0 / 111_194.92664455874
        return nav.update(fix(rawEastM, at).copy(latitude = north), at, false,
            filteredPosition = FilteredRoutePosition(point(filteredEastM).copy(latitude = north), 3.0, at,
                uncertaintyKind = HorizontalUncertaintyKind.FILTER_MAX_AXIS_SIGMA))
    }

    private fun assertArrivalAtRouteEnd(provider: String) {
        val nav = RouteNavigator(RouteNavigatorConfig(maximumProgressAdvanceM = 40.0, guidanceIntervalMs = 0L))
        nav.setRoute(route().copy(provider = provider), destination = point(240.0), origin = fix(0.0, 0L))
        walk(nav)
        assertFalse(sample(nav, 190.0, 61_000L).arrivalCandidate)
        assertTrue(nav.nearbyArrivalConfirmationAvailable(61_000L))
        assertEquals("arrival_waiting_for_trusted_evidence", nav.requestArrivalConfirmation(61_000L).reason)
        for (at in 62_000L..63_000L step 1_000L) {
            assertFalse(sample(nav, 200.0, at).arrivalCandidate)
        }
        val end = sample(nav, 200.0, 64_000L)
        assertTrue(end.arrivalCandidate)
        assertTrue(requireNotNull(end.instruction).contains("안내 경로의 끝"))
        val confirmed = nav.confirmArrival(requireNotNull(nav.pendingDecisionToken()))
        assertTrue(confirmed.arrived)
        assertTrue(requireNotNull(confirmed.instruction).contains("입구"))
        assertFalse(nav.hasRoute())
    }

    @Test fun explicitArrivalRequestAlsoExplainsTheUnverifiedAccess() {
        val nav = navigator()
        walk(nav)
        sample(nav, 190.0, 61_000L)
        val question = nav.requestArrivalConfirmation(61_000L)
        assertEquals("arrival_waiting_for_trusted_evidence", question.reason)
        assertFalse(question.arrivalCandidate)
        assertFalse(question.arrived)
        assertNull(nav.pendingDecisionToken())
        assertTrue(nav.hasRoute())
    }

    @Test fun unknownAccessNoticeHasNoRelativeMoveWithAValidHeading() {
        val nav = navigator()
        walk(nav)
        assertEndNotice(sample(nav, 190.0, 61_000L, heading = 90.0))
    }

    @Test fun providerTerminalMarkerStillNeedsTheRouteEndAccessExplanation() {
        val nav = navigator()
        val terminal = route().copy(guidePoints = route().guidePoints +
            WalkingRouteGuidePoint(1, point(195.0), null, 195, 5, turnType = 201, pointType = "EP"))
        nav.setRoute(terminal, destination = point(200.0), origin = fix(0.0, 0L),
            destinationCoordinateEvidence = evidence(DestinationCoordinateKind.FRONT))
        walk(nav)
        val update = sample(nav, 190.0, 61_000L)
        assertEquals(1, update.guideIndex)
        assertEndNotice(update)
    }

    @Test fun aPendingProtectedTurnIsNotReplacedByAnEndAccessNotice() {
        val nav = navigator()
        val turning = route().copy(guidePoints = route().guidePoints +
            WalkingRouteGuidePoint(1, point(195.0), null, 195, 5, turnType = 13))
        nav.setRoute(turning, destination = point(200.0), origin = fix(0.0, 0L),
            destinationCoordinateEvidence = evidence(DestinationCoordinateKind.NOOR))
        walk(nav)
        val update = sample(nav, 190.0, 61_000L)
        assertEquals(1, update.guideIndex)
        assertFalse(requireNotNull(update.instruction).contains("경로 종점"))
        assertFalse(update.arrived)
        assertFalse(update.arrivalCandidate)
    }

    @Test fun earlierOnRouteGuidanceStillDescribesTheRemainingRoute() {
        val nav = navigator()
        sample(nav, 0.0, 1_000L, heading = 90.0)
        val update = sample(nav, 30.0, 11_000L, heading = 90.0)
        assertFalse(update.arrivalCandidate)
        assertFalse(requireNotNull(update.instruction).contains("경로 종점"))
        assertFalse(update.arrived)
    }

    @Test fun thePreviouslyAcceptedFortyMetreGapRemainsInformationOnly() {
        val nav = navigator(destinationM = 240.0)
        walk(nav)
        val end = sample(nav, 200.0, 61_000L)
        val text = requireNotNull(end.instruction)
        assertTrue(text, text.contains("종점에서 직선으로 약 40m"))
        assertFalse(text.contains("이동하세요"))
        assertFalse(end.arrivalCandidate)
        assertEquals("arrival_request_not_near_destination", nav.requestArrivalConfirmation(61_000L).reason)
    }

    @Test fun rejectionKeepsTheRouteAndDoesNotImmediatelyReopenTheQuestion() {
        val nav = navigator()
        walk(nav)
        sample(nav, 190.0, 61_000L)
        for (at in 62_000L..65_000L step 1_000L) sample(nav, 200.0, at)
        val rejection = nav.rejectArrival(requireNotNull(nav.pendingDecisionToken()))
        assertEquals("arrival_rejected_route_retained", rejection.reason)
        assertTrue(nav.hasRoute())
        listOf(66_000L, 67_000L, 69_000L, 70_000L).forEach { at ->
            assertFalse(sample(nav, 200.0, at).arrivalCandidate)
        }
    }

    @Test fun replacingTheRouteRejectsTheOldUserConfirmationToken() {
        val nav = navigator()
        walk(nav)
        sample(nav, 190.0, 61_000L)
        for (at in 62_000L..65_000L step 1_000L) sample(nav, 200.0, at)
        val oldToken = requireNotNull(nav.pendingDecisionToken())
        nav.setRoute(route(), destination = point(200.0), origin = fix(0.0, 70_000L),
            destinationCoordinateEvidence = evidence(DestinationCoordinateKind.FRONT))
        assertEquals("arrival_confirmation_stale", nav.confirmArrival(oldToken).reason)
        assertTrue(nav.hasRoute())
    }

    @Test fun provenanceAndAlternativeCoordinatesAreRetainedWithoutBeingReclassified() {
        val source = evidence(DestinationCoordinateKind.NOOR)
        val nav = navigator(evidence = source)
        assertEquals(source, nav.destinationCoordinateEvidenceFor(point(200.0)))
        assertNull(nav.destinationCoordinateEvidenceFor(point(240.0)))
        walk(nav)
        sample(nav, 190.0, 61_000L)
        assertEquals(source, nav.destinationCoordinateEvidenceFor(point(200.0)))
    }

    private fun assertZeroGapNotice(kind: DestinationCoordinateKind) {
        val nav = navigator(evidence = evidence(kind))
        walk(nav)
        val update = sample(nav, 190.0, 61_000L)
        assertEndNotice(update)
        assertTrue(requireNotNull(update.instruction).contains("지도에서 받은 목적지 위치는"))
        assertAccessWarning(requireNotNull(nav.currentInstruction(fix(190.0, 61_000L))))
        val manual = requireNotNull(nav.currentGuidance(61_000L, facingObservation = null))
        assertEndNotice(manual)
        assertTrue(nav.reserveInstruction(manual))
        assertTrue(nav.isInstructionCurrent(manual, 61_000L, facingObservation = null))
        nav.releaseInstruction(manual, 61_000L)
        assertEndNotice(requireNotNull(nav.retryGuidance(63_000L, facingObservation = null)))
    }

    private fun assertEndNotice(update: RouteNavigatorUpdate) {
        assertEquals("route_guidance", update.reason)
        val text = requireNotNull(update.instruction)
        assertTrue(text, text.contains("경로 종점"))
        assertAccessWarning(text)
        assertFalse(text, text.contains("이동하세요") || text.contains("꺾으세요") || text.contains("시 방향"))
        assertFalse(update.arrived)
        assertFalse(update.offRoute)
        assertFalse(update.shouldReroute)
        assertFalse(update.directionOnly)
    }

    private fun assertAccessWarning(text: String) {
        assertTrue(text, text.contains("목적지 위치는"))
        assertTrue(text, text.contains("출입구"))
        assertTrue(text, text.contains("출입구까지의 통로는 확인되지 않았습니다"))
        assertFalse(text, text.contains("이동하세요") || text.contains("꺾으세요") || text.contains("시 방향"))
    }

    private fun navigator(destinationM: Double = 200.0,
        evidence: DestinationCoordinateEvidence? = evidence(DestinationCoordinateKind.NOOR)) =
        RouteNavigator(RouteNavigatorConfig(maximumProgressAdvanceM = 40.0, guidanceIntervalMs = 0L)).apply {
            setRoute(route(), destination = point(destinationM), origin = fix(0.0, 0L),
                destinationCoordinateEvidence = evidence)
        }

    private fun route() = WalkingRoute("RECOMMEND", WalkingRouteSummary(200, 200),
        listOf(point(0.0), point(200.0)),
        listOf(WalkingRouteGuidePoint(0, point(20.0), null, 20, 180, turnType = 13)))

    private fun evidence(kind: DestinationCoordinateKind) = DestinationCoordinateEvidence(kind,
        listOf(DestinationCoordinateCandidate(kind, point(200.0)),
            DestinationCoordinateCandidate(if (kind == DestinationCoordinateKind.NOOR)
                DestinationCoordinateKind.FRONT else DestinationCoordinateKind.NOOR, point(240.0))))

    private fun walk(nav: RouteNavigator) = listOf(0.0, 30.0, 70.0, 110.0, 150.0, 180.0)
        .forEachIndexed { index, east -> sample(nav, east, 1_000L + index * 10_000L) }

    private fun sample(nav: RouteNavigator, east: Double, at: Long, heading: Double? = null): RouteNavigatorUpdate {
        val fix = fix(east, at)
        return nav.update(fix, at, false,
            filteredPosition = FilteredRoutePosition(point(east), 3.0, at,
                uncertaintyKind = HorizontalUncertaintyKind.FILTER_MAX_AXIS_SIGMA),
            facingObservation = heading?.let { RouteFacingObservation(it, 5.0, at) })
    }

    private fun fix(east: Double, at: Long) = point(east).let {
        TrustedLocation(it.latitude, it.longitude, 3f, at, HorizontalUncertaintyKind.ANDROID_RADIUS_68)
    }
    private fun point(east: Double) = RoutePoint(0.0, east / 111_194.92664455874)
}

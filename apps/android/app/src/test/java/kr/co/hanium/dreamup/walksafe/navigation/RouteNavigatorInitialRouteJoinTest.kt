package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.FilteredRoutePosition
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteHeadingEstimate
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchQuality
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchReason
import org.junit.Assert.*
import org.junit.Test

/** The initial explicit route joins from accepted position evidence, never a speech-only snap. */
class RouteNavigatorInitialRouteJoinTest {
    @Test fun optInBlocksFallbackOutputsBeforeTheFirstMeasurement() {
        val navigator = navigator()
        assertTrue(navigator.isWaitingForInitialRouteJoin())
        assertTrue(navigator.hasRoute())
        assertWaitingOutputs(navigator, onRoute(1_000L), 1_000L)
        assertWaiting(navigator.requestArrivalConfirmation(1_000L))
        assertNoProgress(navigator)
    }

    @Test fun repeatedOutsideAndFarFixesWaitWithoutADeviationLatch() {
        val navigator = navigator()
        listOf(outside(1_000L), outside(2_000L), far(3_000L), far(4_000L)).forEach { point ->
            assertWaiting(sample(navigator, point))
            assertTrue(navigator.isWaitingForInitialRouteJoin())
            assertEquals(RouteMatchReason.CORRIDOR_OUTSIDE, navigator.currentRouteMatch()?.reason)
            assertWaitingOutputs(navigator, point, point.elapsedRealtimeMs + 100L)
            assertNoProgress(navigator)
        }
    }

    @Test fun nearbyDestinationDoesNotConfirmArrivalAcrossAnUnjoinedRoute() {
        val destination = RoutePoint(37.0002, 127.00195)
        val navigator = RouteNavigator().apply { setRoute(straightRoute(), destination, waitForInitialRouteJoin = true) }
        val point = TrustedLocation(destination.latitude, destination.longitude, 5f, 1_000L)

        val update = sample(navigator, point)
        assertWaiting(update)
        assertEquals(NEAR_DESTINATION_UNVERIFIED_JOIN_MESSAGE, update.instruction)
        val confirmation = requireNotNull(navigator.routeCommandToken())
        assertTrue(navigator.canConfirmNearbyArrival(confirmation, 1_100L))
        assertFalse(navigator.canConfirmNearbyArrival(confirmation, 1_000L + LocationTrustConfig().maxAgeMs + 1L))
        assertFalse(navigator.confirmArrival().arrived)
        assertFalse(navigator.requestArrivalConfirmation(1_100L).arrived)
        assertEquals(UNVERIFIED_ROUTE_JOIN_MESSAGE,
            navigator.initialJoinRecoveryMessage(1_000L + LocationTrustConfig().maxAgeMs + 1L))
        val diagnostic = navigator.arrivalDiagnosticLine(update.reason, 1_100L)
        assertTrue(diagnostic, "destination_distance_m=0.0 remaining_route_m=unknown gps_accuracy_m=5.0" in diagnostic)
        assertTrue(diagnostic, "reason=initial_route_join_pending" in diagnostic)
        assertFalse(diagnostic, "37.0002" in diagnostic || "127.00195" in diagnostic)
        navigator.onPositioningEvidenceInterrupted()
        assertFalse(navigator.canConfirmNearbyArrival(confirmation, 1_100L))
        sample(navigator, point.copy(elapsedRealtimeMs = 2_000L))
        assertTrue(navigator.canConfirmNearbyArrival(requireNotNull(navigator.routeCommandToken()), 2_100L))
    }

    @Test fun unjoinedRecoveryDoesNotClaimProximityFromAnInaccurateOrConflictingFix() {
        val destination = RoutePoint(37.0002, 127.00195)
        fun evaluate(accuracyM: Float, filteredLatitude: Double): RouteNavigatorUpdate {
            val navigator = RouteNavigator().apply {
                setRoute(straightRoute(), destination, waitForInitialRouteJoin = true)
            }
            val raw = TrustedLocation(destination.latitude, destination.longitude, accuracyM, 1_000L)
            val estimate = filtered(raw).copy(point = RoutePoint(filteredLatitude, destination.longitude))
            return navigator.update(raw, 1_100L, false, filteredPosition = estimate)
        }
        for (update in listOf(evaluate(14f, destination.latitude), evaluate(5f, 37.00035))) {
            assertWaiting(update)
            assertEquals(UNVERIFIED_ROUTE_JOIN_MESSAGE, update.instruction)
        }
    }

    @Test fun freshAcceptedJoinResumesWithoutARecheckAndLaterDeviationUsesExistingPolicy() {
        val navigator = navigator()
        assertWaiting(sample(navigator, far(1_000L)))
        val joined = sample(navigator, onRoute(2_000L))
        assertEquals("route_guidance", joined.reason)
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertNotNull(navigator.currentAcceptedRouteMatchFor(2_000L))
        assertNotNull(navigator.currentProjection(onRoute(2_000L)))
        assertNull(navigator.pendingDecisionToken())

        val firstDeviation = sample(navigator, far(3_000L))
        assertEquals("off_route_pending", firstDeviation.reason)
        assertEquals(RouteNavigatorUserDecision.LOCATION_RECHECK, firstDeviation.pendingUserDecision)
        val confirmed = sample(navigator, far(4_000L))
        assertTrue(confirmed.offRoute)
        assertEquals(RouteNavigatorUserDecision.REROUTE, confirmed.pendingUserDecision)
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        val returned = sample(navigator, onRoute(5_000L))
        assertEquals(RouteNavigatorUserDecision.REROUTE, returned.pendingUserDecision)
        assertTrue(returned.offRoute)
    }

    @Test fun ambiguousParallelRouteWaitsThenJoinsFromAnUnambiguousFreshFix() {
        val navigator = navigator(parallelRoute())
        val midpoint = TrustedLocation(37.000025, 127.0005, 5f, 1_000L)
        assertWaiting(navigator.update(midpoint, 1_100L, false))
        assertEquals(RouteMatchReason.AMBIGUOUS_CANDIDATES, navigator.currentRouteMatch()?.reason)
        assertEquals(RouteMatchQuality.LOW, navigator.currentRouteMatch()?.quality)
        assertWaitingOutputs(navigator, midpoint, 1_100L)
        assertNoProgress(navigator)

        val recovering = sample(navigator, onRoute(2_000L).copy(longitude = 127.0005))
        assertUnverified(recovering)
        assertNull(navigator.currentAcceptedRouteMatchFor(2_000L))
        val joined = sample(navigator, onRoute(2_100L).copy(longitude = 127.0005))
        assertEquals("route_guidance", joined.reason)
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertNotNull(navigator.currentAcceptedRouteMatchFor(2_100L))
        assertNull(navigator.pendingDecisionToken())
    }

    @Test fun theExistingMediumQualityMatchAlsoCompletesInitialJoining() {
        val navigator = navigator()
        val point = onRoute(1_000L).copy(latitude = 37.00001)
        val joined = sample(navigator, point)
        assertEquals(RouteMatchQuality.MEDIUM, navigator.currentRouteMatch()?.quality)
        assertEquals("route_guidance", joined.reason)
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertNotNull(navigator.currentAcceptedRouteMatchFor(1_000L))
    }

    @Test fun untrustedInputAfterJoiningRetainsTheExistingExplicitRecheckPolicy() {
        val navigator = navigator()
        sample(navigator, onRoute(1_000L))
        val interrupted = requireNotNull(navigator.onUntrustedLocation())
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertEquals(RouteNavigatorUserDecision.LOCATION_RECHECK, interrupted.pendingUserDecision)
        val fresh = sample(navigator, onRoute(2_000L))
        assertEquals(RouteNavigatorUserDecision.LOCATION_RECHECK, fresh.pendingUserDecision)
        assertNull(navigator.currentInstruction(onRoute(2_000L)))
    }

    @Test fun duplicateOlderFutureAndExpiredFixesCannotJoinOrAdvance() {
        val navigator = navigator()
        val outside = outside(1_000L)
        assertUnverified(sample(navigator, outside))
        val token = navigator.pendingDecisionToken()
        val duplicate = sample(navigator, outside, 1_200L)
        assertEquals("location_sample_duplicate", duplicate.reason)
        assertNull(duplicate.speechCueToken)
        assertFalse(duplicate.shouldReroute)
        assertEquals(token, navigator.pendingDecisionToken())
        assertEquals("location_sample_not_newer", sample(navigator, onRoute(900L), 2_100L).reason)
        assertEquals("location_sample_not_newer", sample(navigator, onRoute(1_000L), 2_100L).reason)
        assertEquals("location_sample_invalid_or_stale", sample(navigator, onRoute(3_000L), 2_100L).reason)
        assertEquals("location_sample_invalid_or_stale", sample(navigator, onRoute(2_000L), 20_100L).reason)
        assertTrue(navigator.isWaitingForInitialRouteJoin())
        assertNoProgress(navigator)
        assertWaitingOutputs(navigator, outside, 20_100L)
        assertEquals("route_guidance", sample(navigator, onRoute(21_000L)).reason)
        assertNotNull(navigator.currentAcceptedRouteMatchFor(21_000L))
        assertFalse(navigator.isWaitingForInitialRouteJoin())
    }

    @Test fun reprojectingTheSameRawMeasurementCannotBeTheFirstJoin() {
        val navigator = navigator()
        val raw = outside(1_000L)
        assertWaiting(sample(navigator, raw))
        val reprojected = filtered(onRoute(2_000L))
        assertWaiting(navigator.update(raw, 2_100L, false, filteredPosition = reprojected))
        assertTrue(navigator.isWaitingForInitialRouteJoin())
        assertNull(navigator.currentAcceptedRouteMatchFor(2_000L))
        assertNoProgress(navigator)
        assertEquals("route_guidance", sample(navigator, onRoute(3_000L)).reason)
        assertFalse(navigator.isWaitingForInitialRouteJoin())
    }

    @Test fun lowConfidenceCannotCreateDegradedProgressBeforeJoin() {
        val navigator = navigator(degraded = true)
        val low = TrustedLocation(37.00008, 127.0003, 1f, 1_000L)
        assertWaiting(sample(navigator, low))
        assertEquals(RouteMatchQuality.LOW, navigator.currentRouteMatch()?.quality)
        assertEquals(RouteMatchReason.LOW_CONFIDENCE, navigator.currentRouteMatch()?.reason)
        assertWaitingOutputs(navigator, low, 1_100L)
        assertNoProgress(navigator)
        assertFalse(navigator.requestArrivalConfirmation(1_100L).arrivalCandidate)
    }

    @Test fun untrustedLocationWaitsAndAFreshJoinNeedsNoExplicitRecheck() {
        val navigator = navigator()
        assertWaiting(sample(navigator, outside(1_000L)))
        assertWaiting(requireNotNull(navigator.onUntrustedLocation()))
        assertTrue(navigator.isWaitingForInitialRouteJoin())
        assertEquals("route_guidance", sample(navigator, onRoute(2_000L)).reason)
        assertNotNull(navigator.currentAcceptedRouteMatchFor(2_000L))
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertNull(navigator.pendingDecisionToken())
    }

    @Test fun clearAndReplacementResetTheInitialJoinScopeAndRetireOldSpeech() {
        val navigator = navigator()
        val old = sample(navigator, onRoute(1_000L))
        assertTrue(navigator.reserveInstruction(old))
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        navigator.setRoute(straightRoute(), waitForInitialRouteJoin = true)
        assertTrue(navigator.isWaitingForInitialRouteJoin())
        assertFalse(navigator.reserveInstruction(old))
        navigator.acknowledgeInstruction(old, 2_000L)
        assertNoProgress(navigator)
        assertWaiting(sample(navigator, outside(3_000L)))
        navigator.clear()
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertFalse(navigator.hasRoute())
        navigator.setRoute(straightRoute())
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertEquals(RouteNavigatorUserDecision.LOCATION_RECHECK,
            sample(navigator, outside(4_000L)).pendingUserDecision)
    }

    @Test fun theDefaultApiReacquiresInitialAmbiguityWithoutInventingAChoice() {
        val navigator = RouteNavigator().apply { setRoute(parallelRoute()) }
        val midpoint = TrustedLocation(37.000025, 127.0005, 5f, 1_000L)
        val update = navigator.update(midpoint, 1_100L, false)
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertNull(update.pendingUserDecision)
        assertEquals("route_geometry_recheck_wait", update.reason)
        assertNull(update.instruction)
        assertNull(update.speechCueToken)
    }

    @Test fun oppositeSideRouteRequiresExplicitChoiceAndFreshGpsBeforeGuidanceCanResume() {
        val oppositeSide = northOfStart(1_000L)
        val navigator = navigatorWithOrigin(oppositeSide)
        assertWaiting(navigator.requestArrivalConfirmation(1_000L))
        assertNull(navigator.pendingDecisionToken())
        assertFalse(navigator.selectDeviationChoice(RouteDeviationChoice.NEW_ROUTE).shouldReroute)

        val unverified = observe(navigator, oppositeSide, 1_100L, 90.0)
        assertUnverified(unverified)
        val originalDecision = requireNotNull(navigator.pendingDecisionToken())
        assertEquals(RouteNavigatorUserDecision.REROUTE, originalDecision.decision)
        assertWaitingOutputs(navigator, oppositeSide, 1_100L)
        assertNoProgress(navigator)

        val recheck = navigator.selectDeviationChoice(RouteDeviationChoice.RECHECK_LOCATION, originalDecision)
        assertEquals("initial_join_location_recheck_requested", recheck.reason)
        assertFalse(recheck.shouldReroute)
        assertNull(navigator.pendingDecisionToken())
        val reprojected = navigator.update(oppositeSide, 1_200L, false,
            filteredPosition = filtered(onRoute(1_150L)), facingObservation = facing(270.0, 1_200L))
        assertWaiting(reprojected)
        assertFalse(reprojected.userDecisionRequired)
        assertNull(navigator.pendingDecisionToken())
        assertNoProgress(navigator)

        val freshButAcrossTheRoad = oppositeSide.copy(elapsedRealtimeMs = 1_500L)
        assertUnverified(navigator.update(freshButAcrossTheRoad, 1_600L, false,
            filteredPosition = filtered(onRoute(1_500L)), facingObservation = facing(90.0, 1_600L)))
        assertNull(navigator.currentAcceptedRouteMatchFor(1_500L))
        assertNoProgress(navigator)

        assertUnverified(observe(navigator, oppositeSide.copy(elapsedRealtimeMs = 2_000L), 2_100L, 270.0))
        val currentDecision = requireNotNull(navigator.pendingDecisionToken())
        assertNotEquals(originalDecision, currentDecision)
        val stale = navigator.selectDeviationChoice(RouteDeviationChoice.NEW_ROUTE, originalDecision)
        assertEquals("route_decision_stale", stale.reason)
        assertFalse(stale.shouldReroute)
        assertEquals(currentDecision, navigator.pendingDecisionToken())
        assertFalse(navigator.selectDeviationChoice(RouteDeviationChoice.RECHECK_LOCATION, currentDecision).shouldReroute)

        val sameSide = onRoute(3_000L)
        val joined = observe(navigator, sameSide, 3_100L, 90.0)
        assertEquals("route_guidance", joined.reason)
        assertNotNull(joined.speechCueToken)
        assertFalse(joined.shouldReroute)
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertNotNull(navigator.currentAcceptedRouteMatchFor(sameSide.elapsedRealtimeMs))
        assertNull(navigator.pendingDecisionToken())
    }

    @Test fun onlyTheCurrentExplicitNewRouteChoiceApprovesInitialRerouting() {
        val point = northOfStart(1_000L)
        val navigator = navigatorWithOrigin(point)
        assertUnverified(observe(navigator, point, 1_100L, 90.0))
        val token = requireNotNull(navigator.pendingDecisionToken())
        val approved = navigator.selectDeviationChoice(RouteDeviationChoice.NEW_ROUTE, token)
        assertEquals("initial_join_reroute_approved", approved.reason)
        assertTrue(approved.shouldReroute)
        assertNull(navigator.pendingDecisionToken())
        assertFalse(navigator.selectDeviationChoice(RouteDeviationChoice.NEW_ROUTE, token).shouldReroute)
    }

    private fun assertUnverified(update: RouteNavigatorUpdate) {
        assertWaiting(update)
        assertEquals("route_join_unverified", update.reason)
        assertEquals(RouteNavigatorUserDecision.REROUTE, update.pendingUserDecision)
        assertEquals("현재 위치에서 경로까지 안전하게 연결되는 보행로를 확인하지 못했습니다. " +
            "안전한 곳에 멈춰서 위치를 다시 확인하거나 새 경로를 요청해 주세요.", update.instruction)
        assertNull(update.facingDiagnostic)
    }

    @Test fun anUncertainTargetDirectionCannotProduceAClockNumber() {
        val navigator = navigator(parallelRoute())
        val point = TrustedLocation(37.000025, 127.0, 5f, 1_000L)
        val update = observe(navigator, point, 1_100L, heading = 0.0)
        assertTrue(navigator.isWaitingForInitialRouteJoin())
        assertUnverified(update)
        assertFalse(Regex("[0-9]+시 방향").containsMatchIn(update.instruction.orEmpty()))
        assertNoProgress(navigator)
    }

    @Test fun joiningKeepsTheRealRouteStartSummary() {
        val point = northOfStart(1_000L)
        val route = straightRoute().let { it.copy(guidePoints = listOf(
            WalkingRouteGuidePoint(0, it.polyline.first(), "출발", 0, 0, 90f, pointType = "SP"),
        ) + it.guidePoints) }
        // Exercise join handover independently of the recheck announcement delay.
        val navigator = RouteNavigator(RouteNavigatorConfig(directionRecheckGraceMs = 0L)).apply {
            setRoute(route, origin = point, waitForInitialRouteJoin = true)
        }
        assertUnverified(observe(navigator, point, 1_100L, 90.0))
        val joined = sample(navigator, onRoute(2_000L))
        assertFalse(navigator.isWaitingForInitialRouteJoin())
        assertFalse(joined.directionOnly)
        assertTrue(requireNotNull(joined.instruction).contains("길안내를 시작합니다"))
        assertTrue(navigator.reserveInstruction(joined))
    }

    @Test fun positionAmbiguityDoesNotInventACompassOrNumericCueBeforeReacquisition() {
        val navigator = navigator(parallelRoute())
        val point = TrustedLocation(37.000025, 127.0, 5f, 1_000L)
        val waiting = navigator.update(point, 1_100L, false, filteredPosition = filtered(point),
            facingUnavailableReason = RouteCompassHeadingReason.SENSOR_STALLED)
        assertUnverified(waiting)
        assertNull(navigator.currentAcceptedRouteMatchFor(1_000L))
        assertNoProgress(navigator)
        val first = onRoute(2_000L)
        val recovering = navigator.update(first, 2_000L, false, filteredPosition = filtered(first),
            facingUnavailableReason = RouteCompassHeadingReason.SENSOR_STALLED)
        assertNull(recovering.speechCueToken)
        val second = onRoute(2_100L)
        val recovered = navigator.update(second, 2_100L, false, filteredPosition = filtered(second),
            facingUnavailableReason = RouteCompassHeadingReason.SENSOR_STALLED)
        val text = requireNotNull(recovered.instruction)
        assertTrue(text.contains("센서 값이 들어오지 않고 있습니다"))
        assertFalse(Regex("[0-9]+시 방향").containsMatchIn(text))
    }

    @Test fun anInvalidRouteCannotProvideInitialDirectionalGuidance() {
        val route = straightRoute().let { it.copy(polyline = listOf(it.polyline.first(), RoutePoint(Double.NaN, 127.0))) }
        val navigator = navigator(route)
        assertWaiting(observe(navigator, northOfStart(1_000L), 1_100L, 90.0))
        assertTrue(navigator.isWaitingForInitialRouteJoin())
        assertNoProgress(navigator)
    }

    private fun navigatorWithOrigin(origin: TrustedLocation) = RouteNavigator(RouteNavigatorConfig(directionRecheckGraceMs = 0L)).apply {
        setRoute(straightRoute(), origin = origin, waitForInitialRouteJoin = true)
    }

    private fun observe(navigator: RouteNavigator, point: TrustedLocation, nowMs: Long, heading: Double) =
        navigator.update(point, nowMs, false, filteredPosition = filtered(point), facingObservation = facing(heading, nowMs))

    private fun facing(heading: Double, atMs: Long) = RouteFacingObservation(heading, 1.0, atMs)

    private fun northOfStart(atMs: Long) = TrustedLocation(37.0002, 127.0, 1f, atMs)

    private fun assertWaiting(update: RouteNavigatorUpdate) {
        assertTrue(update.reason, update.reason in setOf("waiting_for_route_join", "route_join_unverified",
            "route_geometry_recheck_wait", "location_sample_not_newer"))
        assertNull(update.speechCueToken)
        assertNull(update.facingDiagnostic)
        if (update.reason != "route_join_unverified") assertNull(update.instruction)
        update.instruction?.let {
            assertFalse(Regex("[0-9]+시 방향|[0-9]+미터|직진하세요|이동하세요|길안내를 시작합니다").containsMatchIn(it))
        }
        assertNull(update.infoUtterance)
        if (update.reason == "route_join_unverified") {
            assertEquals(RouteNavigatorUserDecision.REROUTE, update.pendingUserDecision)
        }
        assertFalse(update.arrived)
        assertFalse(update.offRoute)
        assertFalse(update.shouldReroute)
        assertNull(update.guideIndex)
    }

    private fun assertWaitingOutputs(navigator: RouteNavigator, point: TrustedLocation, nowMs: Long) {
        assertNull(navigator.currentBearingDeg())
        assertNull(navigator.currentProjection(point))
        assertNull(navigator.currentInstruction(point))
        assertNull(navigator.currentAcceptedRouteMatchFor(point.elapsedRealtimeMs))
        assertNull(navigator.currentTactileRouteProgress().segmentIndex)
        navigator.currentGuidance(nowMs)?.let(::assertWaiting)
        navigator.retryGuidance(nowMs)?.let(::assertWaiting)
    }

    private fun assertNoProgress(navigator: RouteNavigator) {
        fun field(name: String) = RouteNavigator::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }.get(navigator)
        assertNull(field("progressDistanceM"))
        assertNull(field("matchedGeometricProgressM"))
        assertEquals(0, field("offRouteSampleCount"))
        assertEquals(0, field("arrivalSampleCount"))
        assertEquals(0, field("nextGuideIndex"))
    }

    private fun navigator(route: WalkingRoute = straightRoute(), degraded: Boolean = false) =
        RouteNavigator(RouteNavigatorConfig(directionRecheckGraceMs = 0L), allowDegradedRouteGuidance = degraded).apply {
            setRoute(route, waitForInitialRouteJoin = true)
        }

    private fun sample(navigator: RouteNavigator, point: TrustedLocation, nowMs: Long = point.elapsedRealtimeMs + 100L) =
        navigator.update(point, nowMs, false, filteredPosition = filtered(point))

    private fun filtered(point: TrustedLocation) = FilteredRoutePosition(
        RoutePoint(point.latitude, point.longitude), point.accuracyM.toDouble(), point.elapsedRealtimeMs,
        heading = RouteHeadingEstimate(90.0, 5.0),
    )

    private fun onRoute(atMs: Long) = TrustedLocation(37.0, 127.0003, 1f, atMs)
    private fun outside(atMs: Long) = TrustedLocation(37.00011, 127.0003, 1f, atMs)
    private fun far(atMs: Long) = TrustedLocation(37.0006, 127.0003, 1f, atMs)

    private fun straightRoute() = WalkingRoute("STAIR_AVOID", WalkingRouteSummary(200, 200),
        listOf(RoutePoint(37.0, 127.0), RoutePoint(37.0, 127.002)),
        listOf(WalkingRouteGuidePoint(0, RoutePoint(37.0, 127.002), "도착", 200, 0, 90f)),
    )

    private fun parallelRoute() = WalkingRoute("STAIR_AVOID", WalkingRouteSummary(190, 180),
        listOf(RoutePoint(37.0, 127.0), RoutePoint(37.0, 127.001),
            RoutePoint(37.00005, 127.001), RoutePoint(37.00005, 127.0)), emptyList(),
    )
}

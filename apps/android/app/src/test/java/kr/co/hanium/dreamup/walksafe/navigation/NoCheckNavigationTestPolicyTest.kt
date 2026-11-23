package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.*
import org.junit.Assert.*
import org.junit.Test

class NoCheckNavigationTestPolicyTest {
    @Test fun lowMatchCanJoinAndProduceCurrentActionWithoutStartupBypass() {
        val navigator = navigator(true)
        val p = point(5.0)
        val update = navigator.update(location(5.0, 1000L), 1000L, false,
            FilteredRoutePosition(p, 3.0, 1000L, heading = RouteHeadingEstimate(0.0, 8.0)),
            facingObservation = RouteFacingObservation(90.0, 5.0, 1000L))
        assertEquals(RouteMatchQuality.LOW, navigator.currentRouteMatch()?.quality)
        assertEquals(RouteMatchReason.LOW_CONFIDENCE, navigator.currentRouteMatch()?.reason)
        assertNotNull("LOW must be admitted as actual progress, not direction-only fallback", navigator.currentAcceptedRouteMatchFor(1000L))
        assertFalse(update.directionOnly)
        assertEquals("route_guidance", update.reason)
        assertNotNull(update.instruction)
        assertTrue(update.instruction!!, update.instruction!!.contains("3시 방향으로 꺾으세요"))
    }

    @Test fun tenMeterVicinityRetainsActionAndDoesNotConsumeTurnOnStraightProjectionOvershoot() {
        for (east in listOf(70.0, 80.0, 84.0, 90.0)) {
            val nav = navigator(true).apply { setRoute(straightTurns()) }
            val update = nav.update(location(east,1000L),1000L,false,
                facingObservation=RouteFacingObservation(90.0,5.0,1000L))
            assertEquals("near turn must not be consumed at $east",0,update.guideIndex)
            assertMappedTurn(update)
        }
    }

    @Test fun outsideTenMetersIsNotVicinityAndCheckedPolicyIsUnchanged() {
        for (test in listOf(false,true)) {
            val nav=navigator(test).apply { setRoute(straightTurns()) }
            val u=nav.update(location(69.99,1000L),1000L,false,facingObservation=RouteFacingObservation(90.0,5.0,1000L))
            assertFalse(u.speechCueToken?.isMappedTurn == true)
        }
        val checked=navigator(false).apply { setRoute(straightTurns()) }
        assertEquals(1,checked.update(location(84.0,1000L),1000L,false).guideIndex)
    }
    @Test fun ordinaryVicinityAdvancesOnlyOneGuideAndNotDestination() {
        for ((east,expected) in listOf(69.99 to 0,70.0 to 1,75.0 to 1)) {
            val nav=navigator(true).apply { setRoute(straightTurns().copy(guidePoints=listOf(
                WalkingRouteGuidePoint(0,point(80.0),null,80,80,turnType=11),
                WalkingRouteGuidePoint(1,point(85.0),null,85,75,turnType=11)))) }
            val u=nav.update(location(east,1000L),1000L,false)
            assertEquals("east=$east",expected,u.guideIndex)
            assertFalse(u.arrived);assertFalse(u.arrivalCandidate)
        }
        val nav=navigator(true).apply { setRoute(straightTurns().copy(guidePoints=listOf(
            WalkingRouteGuidePoint(0,point(80.0),null,80,80,turnType=201)))) }
        assertEquals(0,nav.update(location(75.0,1000L),1000L,false).guideIndex)
    }
    @Test fun realOutgoingEvidencePassesTurnOnceWhileVertexRetainsAction() {
        val nav=navigator(true)
        nav.update(location(70.0,1000L),1000L,false,facingObservation=RouteFacingObservation(90.0,5.0,1000L))
        val vertex=nav.update(location(80.0,6000L),6000L,false,facingObservation=RouteFacingObservation(90.0,5.0,6000L))
        assertEquals(0,vertex.guideIndex)
        assertMappedTurn(vertex)
        val after=nav.update(location(80.0,10000L,-7.0),10000L,false,facingObservation=RouteFacingObservation(180.0,5.0,10000L))
        assertNull(after.guideIndex)
        assertNotNull(nav.currentAcceptedRouteMatchFor(10000L))
    }
    @Test fun lowWithoutSafeBranchGeometryRemainsRejected() {
        val p=FilteredRoutePosition(point(5.0),3.0,1000L,heading=RouteHeadingEstimate(0.0,8.0))
        val match=RouteCorridorMatcher().match("test",route().polyline,p,evaluatedAtElapsedRealtimeMs=1000L)
        assertEquals(RouteMatchQuality.LOW,match.quality)
        for (reason in listOf(RouteMatchReason.AMBIGUOUS_CANDIDATES,RouteMatchReason.ACTIVE_BRANCH_RETAINED,
            RouteMatchReason.BRANCH_SWITCH_PENDING,RouteMatchReason.CORRIDOR_OUTSIDE,RouteMatchReason.EXPIRED_SAMPLE,
            RouteMatchReason.FUTURE_SAMPLE,RouteMatchReason.INVALID_INPUT,RouteMatchReason.INVALID_ROUTE)) {
            assertFalse(reason.toString(),match.copy(reason=reason).usableForNavigation(true))
        }
        assertFalse(match.copy(quality=RouteMatchQuality.UNMATCHED).usableForNavigation(true))
        assertFalse(match.copy(segmentIndex=null).usableForNavigation(true))
        assertFalse(match.usableForNavigation(false))
    }
    @Test fun invalidExpiredFutureAndMissingRouteDoNotGrantProgress() {
        for ((fix,now) in listOf(location(5.0,1000L) to 11001L,location(5.0,1001L) to 1000L,
            location(5.0,1000L).copy(latitude=Double.NaN) to 1000L)) {
            val nav=navigator(true); val u=nav.update(fix,now,false)
            assertNull(nav.currentAcceptedRouteMatchFor(fix.elapsedRealtimeMs));assertNull(u.speechCueToken)
        }
        val nav=RouteNavigator(RouteNavigatorConfig(noCheckNavigationTest=true))
        assertEquals("route_missing",nav.update(location(5.0,1000L),1000L,false).reason)
    }
    @Test fun checkedLowStillRejectedAndHighStillWorksInBothPolicies() {
        val nav=navigator(false)
        nav.update(location(5.0,1000L),1000L,false,FilteredRoutePosition(point(5.0),3.0,1000L,heading=RouteHeadingEstimate(0.0,8.0)))
        assertEquals(RouteMatchQuality.LOW,nav.currentRouteMatch()?.quality)
        assertNull(nav.currentAcceptedRouteMatchFor(1000L))
        for (test in listOf(false,true)) {
            val n=navigator(test);n.update(location(5.0,1000L),1000L,false)
            assertEquals(RouteMatchQuality.HIGH,n.currentRouteMatch()?.quality)
            assertNotNull(n.currentAcceptedRouteMatchFor(1000L))
        }
    }

    @Test fun adjacentTurnsStayOwnedAcrossStationaryNewFixes() {
        val nav=navigator(true).apply { setRoute(straightTurns()) }
        for ((index,east) in listOf(75.0,84.0,84.0,84.0).withIndex()) {
            val at=1000L+index*1000L
            val u=nav.update(location(east,at),at,false,facingObservation=RouteFacingObservation(90.0,5.0,at))
            assertEquals(0,u.guideIndex)
            assertMappedTurn(u)
        }
        val passed=nav.update(location(91.0,9000L),9000L,false)
        assertEquals(1,passed.guideIndex)
        val second=nav.update(location(91.0,10000L),10000L,false,facingObservation=RouteFacingObservation(90.0,5.0,10000L))
        assertEquals(1,second.guideIndex)
        assertMappedTurn(second, "9시 방향으로 꺾으세요.")
    }
    @Test fun crossingAndEndDoNotInheritOrdinaryVicinityAutoPass() {
        for (type in listOf(211,201)) {
            val nav=navigator(true).apply { setRoute(straightTurns().copy(guidePoints=listOf(
                WalkingRouteGuidePoint(0,point(80.0),null,80,80,turnType=type)))) }
            val u=nav.update(location(75.0,1000L),1000L,false,facingObservation=RouteFacingObservation(90.0,5.0,1000L))
            assertEquals(0,u.guideIndex);assertFalse(u.arrived);assertFalse(u.arrivalCandidate)
            assertFalse(u.speechCueToken?.isMappedTurn == true)
            assertFalse(u.instruction.orEmpty().contains("건너세요"))
        }
    }
    @Test fun lowAlignmentKeepsTheMatchedLegWithoutInventingBearingAtAmbiguousBranches() {
        val p=FilteredRoutePosition(point(75.0),3.0,1000L,heading=RouteHeadingEstimate(0.0,8.0))
        val m=RouteCorridorMatcher(RouteCorridorMatcherConfig(allowReverseTravel=true)).match("test",route().polyline,p,
            evaluatedAtElapsedRealtimeMs=1000L)
        assertEquals(RouteMatchQuality.LOW,m.quality)
        val selected=RouteAlignmentSelector(true).select(route(),p,m,1000L,35.0)
        assertEquals(RouteAlignmentReason.CURRENT_SEGMENT,selected.diagnostic.reason)
        assertEquals(m.segmentIndex,selected.diagnostic.segmentIndex)
        assertNotNull(selected.bearingDegrees)
        val ambiguous=RouteAlignmentSelector(true).select(route(),p,m.copy(reason=RouteMatchReason.AMBIGUOUS_CANDIDATES),1000L,35.0)
        assertEquals(RouteAlignmentReason.BRANCH_AMBIGUOUS,ambiguous.diagnostic.reason)
        assertNull(ambiguous.bearingDegrees)
    }

    @Test fun radialApproachSpeaksMappedTurnDespitePairedRawOffset() {
        val nav = navigator(true)
        val at = 1000L
        val u = nav.update(location(75.0, at, 11.0, 15f), at, false,
            FilteredRoutePosition(point(75.0), 3.0, at),
            facingObservation = RouteFacingObservation(90.0, 5.0, at))
        assertNotNull(nav.currentAcceptedRouteMatchFor(at))
        assertEquals(0, u.guideIndex)
        assertMappedTurn(u)
        assertFalse(u.arrived); assertFalse(u.arrivalCandidate)
    }

    @Test fun queuedStraightCueIsReplacedOnEnteringTenMetersWithoutConsumingTurn() {
        val nav=navigator(true)
        val old=nav.update(location(69.0,1000L,11.0,15f),1000L,false,
            FilteredRoutePosition(point(69.0),3.0,1000L),
            facingObservation=RouteFacingObservation(90.0,5.0,1000L))
        assertTrue(old.instruction.orEmpty().contains("12시 방향"))
        assertTrue(nav.reserveInstruction(old))
        val turn=nav.update(location(70.0,3000L,11.0,15f),3000L,false,
            FilteredRoutePosition(point(70.0),3.0,3000L),
            facingObservation=RouteFacingObservation(90.0,5.0,3000L))
        assertEquals(0,turn.guideIndex)
        assertMappedTurn(turn)
        assertTrue(turn.cancelStaleNavigationSpeech)
        assertFalse(nav.isInstructionCurrent(old,3000L,RouteFacingObservation(90.0,5.0,3000L)))
    }

    @Test fun tenMeterRadiusBoundaryIgnoresNoisyRawOffsetOnlyInNoCheckMode() {
        for ((remaining, near) in listOf(10.01 to false, 10.0 to true, 9.99 to true)) {
            for (test in listOf(false, true)) {
                val nav = navigator(test)
                val u = nav.update(location(80.0 - remaining, 1000L, 11.0, 15f), 1000L, false,
                    FilteredRoutePosition(point(80.0 - remaining), 3.0, 1000L),
                    facingObservation = RouteFacingObservation(90.0, 5.0, 1000L))
                assertEquals("remaining=$remaining test=$test", near && test,
                    u.speechCueToken?.isMappedTurn == true)
                if (near && test) assertMappedTurn(u)
                assertEquals(0, u.guideIndex)
            }
        }
    }

    @Test fun routeRelativeTurnKeepsFreshCueWithoutCompassButExpiresNormally() {
        val nav = navigator(true)
        val u = nav.update(location(75.0, 1000L, 11.0, 15f), 1000L, false,
            FilteredRoutePosition(point(75.0), 3.0, 1000L))
        assertMappedTurn(u)
        assertTrue(nav.isInstructionCurrent(u, 1000L, null))
        assertFalse(nav.isInstructionCurrent(u, 11001L, null))
        nav.setRoute(route())
        assertFalse(nav.isInstructionCurrent(u, 1000L, null))
    }

    @Test fun firstTurnInsideRadiusDoesNotWaitForRecentlyCompletedStraightGuidance() {
        val nav = RouteNavigator(RouteNavigatorConfig(noCheckNavigationTest = true,
            guidanceIntervalMs = 10_000L)).apply { setRoute(route()) }
        val straight = nav.update(location(69.0, 1000L), 1000L, false,
            facingObservation = RouteFacingObservation(90.0, 5.0, 1000L))
        assertTrue(straight.instruction.orEmpty().contains("12시 방향"))
        assertTrue(nav.reserveInstruction(straight))
        nav.acknowledgeInstruction(straight, 1000L)
        val turn = nav.update(location(70.0, 2000L), 2000L, false,
            facingObservation = RouteFacingObservation(90.0, 5.0, 2000L))
        assertMappedTurn(turn)
    }

    @Test fun localJitterAndFacingRotationKeepReservedCueAcrossItsOrderedVertex() {
        val nav = navigator(true)
        val first = nav.update(location(79.0, 1_000L), 1_000L, false,
            facingObservation = RouteFacingObservation(90.0, 5.0, 1_000L))
        assertMappedTurn(first)
        assertEquals(RouteAlignmentReason.CURRENT_SEGMENT, first.routeAlignmentDiagnostic?.reason)
        assertTrue(nav.reserveInstruction(first))

        val reversed = RouteFacingObservation(270.0, 5.0, 1_400L)
        val vertex = nav.update(location(80.0, 1_400L), 1_400L, false, facingObservation = reversed)
        assertEquals(RouteAlignmentReason.TURN_PASSAGE_PENDING, vertex.routeAlignmentDiagnostic?.reason)
        assertEquals("guidance_in_flight", vertex.reason)
        assertFalse(vertex.cancelStaleNavigationSpeech)
        assertTrue(nav.isInstructionCurrent(first, 1_400L, reversed))
        assertTrue(nav.isInstructionStartContextCurrent(first, 1_400L))

        val outgoing = nav.update(location(80.0, 3_400L, -7.0), 3_400L, false)
        assertTrue(outgoing.cancelStaleNavigationSpeech)
        assertFalse(nav.isInstructionStartContextCurrent(first, 3_400L))
    }

    @Test fun besideRouteAndBackingDoNotGetMappedTurnProtection() {
        val beside = navigator(true).apply { setRoute(straightTurns()) }
            .update(location(80.0, 1_000L, north = 9.0), 1_000L, false)
        assertFalse(beside.speechCueToken?.isMappedTurn == true)
        assertFalse(beside.instruction.orEmpty().contains("3시 방향으로 꺾으세요."))

        val backing = navigator(true).apply {
            val route = straightTurns()
            setRoute(route.copy(guidePoints = listOf(route.guidePoints.first().copy(turnType = 14))))
        }.update(location(75.0, 1_000L), 1_000L, false)
        assertTrue(backing.instruction.orEmpty().contains("6시 방향으로 돌아가세요."))
        assertFalse(requireNotNull(backing.speechCueToken).isMappedTurn)
    }

    @Test fun verifiedRightCrosswalkCommandsTheTurnAndKeepsTheSameCueAsTheUserTurns() {
        val nav = crossingNavigator(213)
        val before = nav.update(location(69.0, 1_000L), 1_000L, false,
            facingObservation = RouteFacingObservation(185.0, 5.0, 1_000L))
        assertFalse(before.speechCueToken?.isMappedTurn == true)
        assertTrue(nav.reserveInstruction(before))

        val crossing = nav.update(location(74.7, 2_000L), 2_000L, false,
            facingObservation = RouteFacingObservation(185.0, 5.0, 2_000L))
        assertMappedTurn(crossing, "경로 기준 3시 방향으로 꺾으세요. 횡단보도 주변을 확인하세요.")
        assertTrue(crossing.cancelStaleNavigationSpeech)
        val decision = requireNotNull(nav.noCheckTurnDecision(crossing, 2_000L))
        assertEquals("crosswalk_turn_selected", decision["reason"])
        assertEquals(5.3, decision["distance_m"])
        assertTrue(nav.reserveInstruction(crossing))

        val turned = RouteFacingObservation(270.0, 5.0, 3_000L)
        val next = nav.update(location(76.0, 3_000L), 3_000L, false, facingObservation = turned)
        assertEquals("guidance_in_flight", next.reason)
        assertFalse(next.cancelStaleNavigationSpeech)
        assertTrue(nav.isInstructionCurrent(crossing, 3_000L, turned))
        assertTrue(nav.isInstructionStartContextCurrent(crossing, 3_000L))
        nav.acknowledgeInstruction(crossing, 3_200L)
        val closer = nav.update(location(78.0, 4_000L), 4_000L, false)
        assertNull(closer.instruction)
        assertFalse(closer.arrivalCandidate)
    }

    @Test fun aDirectionalCrosswalkWithoutAnAgreeingBendStaysAReference() {
        for ((turnType, hour) in mapOf(212 to 9, 213 to 3, 214 to 8, 215 to 10, 216 to 2, 217 to 4)) {
            val nav = navigator(true).apply {
                val route = straightTurns()
                setRoute(route.copy(guidePoints = listOf(route.guidePoints.first().copy(turnType = turnType))))
            }
            val near = nav.update(location(70.0, 1_000L), 1_000L, false)
            assertMappedTurn(near, "경로 기준 ${hour}시 방향에 횡단보도가 있습니다. 주변을 확인하세요.")
        }
        for ((type, east, noCheck) in listOf(Triple(211, 75.0, true), Triple(213, 69.99, true), Triple(213, 75.0, false))) {
            val nav = crossingNavigator(type, noCheck)
            val update = nav.update(location(east, 1_000L), 1_000L, false)
            assertFalse(update.speechCueToken?.isMappedTurn == true)
            assertFalse(update.instruction.orEmpty().contains("건너세요"))
        }
        val beside = crossingNavigator(213).update(location(75.0, 1_000L, north = 8.5), 1_000L, false)
        assertFalse(beside.speechCueToken?.isMappedTurn == true)
    }

    @Test fun orderedCornerNotTheOffsetProviderPointGatesTheVerifiedTurn() {
        val nav = navigator(true).apply {
            val base = route()
            setRoute(base.copy(guidePoints = listOf(base.guidePoints.single().copy(
                point = point(80.0, 4.0), turnType = 213))))
        }
        val update = nav.update(location(70.5, 1_000L), 1_000L, false)
        assertMappedTurn(update, "경로 기준 3시 방향으로 꺾으세요. 횡단보도 주변을 확인하세요.")
        val decision = requireNotNull(nav.noCheckTurnDecision(update, 1_000L))
        assertTrue((decision["distance_m"] as Double) > 10.0)
        assertEquals(9.5, decision["turn_vertex_distance_m"])
        assertEquals(9.5, decision["ordered_turn_distance_m"])
    }

    private fun crossingNavigator(type: Int, noCheck: Boolean = true) = navigator(noCheck).apply {
        val base = route()
        setRoute(base.copy(guidePoints = listOf(base.guidePoints.single().copy(turnType = type))))
    }

    @Test fun alternatingBranchesDoNotRestartStraightSpeechAndDoNotDelayTheVerifiedTurn() {
        val nav = nearbyVisits()
        visitFix(nav, 1_000L, 67.0)
        val straight = visitFix(nav, 2_000L, 69.0)
        assertTrue(straight.instruction.orEmpty(), straight.instruction.orEmpty().contains("12시 방향"))
        assertTrue(nav.reserveInstruction(straight))

        val firstPending = visitFix(nav, 3_000L, 71.0, north = 4.0)
        assertEquals(RouteAlignmentReason.BRANCH_CHANGE_PENDING, firstPending.routeAlignmentDiagnostic?.reason)
        assertTrue(firstPending.cancelStaleNavigationSpeech)
        assertEquals(straight.speechCueToken, firstPending.revokedSpeechCueToken)
        assertFalse(nav.isInstructionCompletionCurrent(straight, 3_000L))
        val decision = requireNotNull(nav.noCheckTurnDecision(firstPending, 3_000L))
        assertEquals("branch_change_pending", decision["reason"])
        assertEquals(0, decision["guide_index"])
        assertEquals(13, decision["turn_type"])
        assertEquals(0, decision["segment_index"])
        assertEquals(4, decision["candidate_segment_index"])
        assertEquals(9.8, decision["distance_m"])

        for (at in listOf(4_000L, 6_000L, 8_000L)) {
            val recovered = visitFix(nav, at, 69.0)
            assertEquals(RouteAlignmentReason.CURRENT_SEGMENT, recovered.routeAlignmentDiagnostic?.reason)
            assertNotNull(nav.currentAcceptedRouteMatchFor(at))
            assertNull("one good sample must not restart 12 o'clock", recovered.instruction)
            assertNull(nav.retryGuidance(at + 100)?.instruction)
            val pending = visitFix(nav, at + 1_000L, 71.0, north = 4.0)
            assertEquals(RouteAlignmentReason.BRANCH_CHANGE_PENDING, pending.routeAlignmentDiagnostic?.reason)
            assertNull(pending.instruction)
            assertFalse(pending.cancelStaleNavigationSpeech)
        }
        val turn = visitFix(nav, 10_000L, 71.0)
        assertMappedTurn(turn)
        val selected = requireNotNull(nav.noCheckTurnDecision(turn, 10_000L))
        assertEquals("turn_selected", selected["reason"])
        assertTrue(nav.reserveInstruction(turn))

        val held = visitFix(nav, 11_000L, 71.0, north = 4.0)
        assertEquals(nav.currentRouteMatch().toString(), "mapped_turn_branch_hold", held.reason)
        assertEquals(turn.speechCueToken, held.speechCueToken)
        assertEquals(selected["cue_id"], nav.noCheckTurnDecision(held, 11_000L)?.get("cue_id"))
        assertNull(nav.currentAcceptedRouteMatchFor(11_000L))
        assertNull(held.instruction)
        assertFalse(held.cancelStaleNavigationSpeech)
        assertTrue(nav.isInstructionStartContextCurrent(turn, 11_100L))
        assertTrue(nav.isInstructionCurrent(turn, 11_100L, null))
        assertTrue(nav.isInstructionCompletionCurrent(turn, 11_950L))
        nav.acknowledgeInstruction(turn, 11_950L)
        assertNull(visitFix(nav, 12_000L, 71.0).instruction)
    }

    @Test fun branchHoldExpiresAndDoesNotKeepAnUnverifiedTurnOutsideTheRadius() {
        val expired = nearbyVisits()
        visitFix(expired, 1_000L, 67.0)
        val turn = visitFix(expired, 2_000L, 71.0)
        assertMappedTurn(turn)
        assertTrue(expired.reserveInstruction(turn))
        assertEquals("mapped_turn_branch_hold", visitFix(expired, 3_000L, 71.0, north = 4.0).reason)
        assertFalse(expired.isInstructionCompletionCurrent(turn, 5_000L))
        assertFalse(expired.isInstructionCurrent(turn, 5_000L, null))
        assertTrue(requireNotNull(expired.retryGuidance(5_000L)).cancelStaleNavigationSpeech)

        val outside = nearbyVisits()
        visitFix(outside, 1_000L, 67.0)
        val next = visitFix(outside, 2_000L, 71.0)
        assertTrue(outside.reserveInstruction(next))
        val unverified = visitFix(outside, 3_000L, 70.0, north = 4.0)
        assertEquals(RouteAlignmentReason.BRANCH_CHANGE_PENDING, unverified.routeAlignmentDiagnostic?.reason)
        assertTrue(unverified.cancelStaleNavigationSpeech)
        assertNull(unverified.instruction)
        assertFalse(outside.isInstructionCompletionCurrent(next, 3_000L))
        assertEquals("turn_hold_unverified", outside.noCheckTurnDecision(unverified, 3_000L)?.get("reason"))
    }

    @Test fun twoAcceptedFixesRecoverOrdinaryGuidanceAwayFromTheTurn() {
        val nav = nearbyVisits()
        visitFix(nav, 1_000L, 67.0)
        val pending = visitFix(nav, 2_000L, 69.0, north = 4.0)
        assertEquals(RouteAlignmentReason.BRANCH_CHANGE_PENDING, pending.routeAlignmentDiagnostic?.reason)
        assertNull(visitFix(nav, 3_000L, 68.0).instruction)
        val recovered = visitFix(nav, 4_000L, 69.0)
        assertTrue(recovered.instruction.orEmpty(), recovered.instruction.orEmpty().contains("12시 방향"))
        assertEquals("outside_turn_radius", nav.noCheckTurnDecision(recovered, 4_000L)?.get("reason"))
    }

    private fun nearbyVisits() = navigator(true).apply {
        // The later eastbound visit is only 5.5 m away in space but 72 m farther along the route.
        setRoute(WalkingRoute("PARALLEL_VISITS", WalkingRouteSummary(223, 223), listOf(
            point(0.0), point(80.0), point(80.0, -15.0), point(59.0, -15.0),
            point(59.0, 5.5), point(145.0, 5.5),
        ), listOf(WalkingRouteGuidePoint(0, point(80.0), null, 80, 143, turnType = 13))))
    }

    private fun visitFix(nav: RouteNavigator, at: Long, east: Double, north: Double = 0.0): RouteNavigatorUpdate {
        val accuracy = if (north == 0.0) 2f else 4.1f
        return nav.update(location(east, at, north, accuracy), at, false,
            FilteredRoutePosition(point(east, north), accuracy.toDouble(), at, heading = RouteHeadingEstimate(90.0, 8.0)),
            facingObservation = RouteFacingObservation(90.0, 5.0, at))
    }

    private fun assertMappedTurn(update: RouteNavigatorUpdate, message: String = "3시 방향으로 꺾으세요.") {
        assertEquals(message, update.instruction)
        val token = requireNotNull(update.speechCueToken)
        assertTrue(token.isMappedTurn)
        assertFalse(token.requiresFacingEvidence)
    }

    private fun straightTurns() = WalkingRoute("TEST",WalkingRouteSummary(160,160),
        listOf(point(0.0),point(160.0)),listOf(
            WalkingRouteGuidePoint(0,point(80.0),null,80,80,turnType=13),
            WalkingRouteGuidePoint(1,point(85.0),null,85,75,turnType=12)))

    private fun navigator(test: Boolean) = RouteNavigator(RouteNavigatorConfig(
        noCheckNavigationTest = test, directionRecheckGraceMs = 0L, guidanceIntervalMs = 0L,
    )).apply { setRoute(route()) }
    private fun route() = WalkingRoute("TEST", WalkingRouteSummary(160,160),
        listOf(point(0.0),point(80.0),point(80.0,-80.0)),
        listOf(WalkingRouteGuidePoint(0,point(80.0),null,80,80,turnType=13)))
    private fun point(east: Double, north: Double = 0.0) = RoutePoint(north/111194.92664455874,east/111194.92664455874)
    private fun location(east: Double, at: Long, north: Double = 0.0, accuracy: Float = 3f) =
        point(east,north).let { TrustedLocation(it.latitude,it.longitude,accuracy,at) }
}

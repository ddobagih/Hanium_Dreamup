package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.FilteredRoutePosition
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteNavigatorWalkingDirectionFallbackTest {
    @Test fun twoIndependentWalkingLegsOnAcceptedStraightRouteSpeakWithoutFacingLease() {
        val navigator = navigator()
        for (i in 1..4) assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(navigator, i, 22.0 + 2 * i).reason)
        // Neither a retry nor a second delivery of the same observation completes a leg.
        assertNotEquals(WALKING_DIRECTION_GUIDANCE, navigator.retryGuidance(4_100L, null, unavailable)?.reason)
        assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(navigator, 4, 30.0).reason)
        val cue = fix(navigator, 5, 32.0)
        assertEquals(WALKING_DIRECTION_GUIDANCE, cue.reason)
        assertEquals("가던 방향으로 계속 가세요.", cue.instruction)
        val token = requireNotNull(cue.speechCueToken)
        assertFalse(token.requiresFacingEvidence)
        assertNull(token.facingObservedAtElapsedRealtimeMs)
        assertNull(token.facingValidUntilElapsedRealtimeMs)
        assertNull(token.directionGraceEpisodeId)
        assertTrue(navigator.reserveInstruction(cue))
        assertTrue(navigator.isInstructionCurrent(cue, 5_100L, null))
        assertTrue(navigator.isInstructionStartContextCurrent(cue, 5_100L))
        assertTrue(navigator.isInstructionCompletionCurrent(cue, 5_100L))
    }

    @Test fun oppositeCompassOrLostWalkingEvidenceRevokesPendingSpeech() {
        for ((east, north) in listOf(30.0 to 0.0, 32.0 to 0.0, 34.0 to .8, 34.0 to 30.0)) {
            val navigator = navigator()
            val cue = confirm(navigator)
            assertTrue(navigator.reserveInstruction(cue))
            val update = fix(navigator, 6, east, north)
            assertTrue(update.cancelStaleNavigationSpeech)
            assertEquals(cue.speechCueToken, update.revokedSpeechCueToken)
            assertFalse(navigator.isInstructionCurrent(cue, 6_000L, null))
        }
        val navigator = navigator()
        val cue = confirm(navigator)
        assertTrue(navigator.reserveInstruction(cue))
        val opposite = RouteFacingObservation(270.0, 3.0, 5_100L)
        assertFalse(navigator.isInstructionCurrent(cue, 5_100L, opposite))
        val update = requireNotNull(navigator.retryGuidance(5_100L, opposite, RouteCompassHeadingReason.VALID))
        assertTrue(update.cancelStaleNavigationSpeech)
        assertNotEquals(WALKING_DIRECTION_GUIDANCE, update.reason)
    }

    @Test fun expiryPreventsQueuedPlaybackAndCompletionAndCancelsOnRetry() {
        val navigator = navigator()
        val cue = confirm(navigator)
        assertTrue(navigator.reserveInstruction(cue))
        val now = 8_001L
        assertFalse(navigator.isInstructionStartContextCurrent(cue, now))
        assertFalse(navigator.isInstructionCurrent(cue, now, null))
        assertFalse(navigator.isInstructionCompletionCurrent(cue, now))
        val update = requireNotNull(navigator.retryGuidance(now, null, unavailable))
        assertTrue(update.cancelStaleNavigationSpeech)
        assertNotEquals(WALKING_DIRECTION_GUIDANCE, update.reason)
    }

    @Test fun ordinaryProviderOrNoActualCompassResultCannotUseFallback() {
        val tmap = navigator(route().copy(provider = TMAP_WALKING_PROVIDER))
        val kakao = navigator()
        for (i in 1..5) {
            assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(tmap, i, 22.0 + 2 * i).reason)
            assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(kakao, i, 22.0 + 2 * i, reason = null).reason)
        }
    }

    @Test fun uncertainDriftOrStationaryRawPositionsNeverQualify() {
        val noisy = navigator()
        val stationary = navigator()
        for (i in 1..12) {
            assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(noisy, i, 22.0 + i * .4, accuracyM = 5f).reason)
            assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(stationary, i, 24.0, filteredEast = 22.0 + i * 2).reason)
        }
    }

    @Test fun turnsCrossingsAndOverlappingBranchesDoNotAcquireWalkingGuidance() {
        val turn = navigator(route().copy(polyline = listOf(point(0.0), point(36.0), point(36.0, 164.0))))
        val crosswalk = navigator(route().copy(guidePoints = listOf(
            WalkingRouteGuidePoint(0, point(39.0), "횡단보도", 39, 161, turnType = 211),
        )))
        val branch = navigator(route().copy(polyline = listOf(point(0.0), point(100.0), point(100.0, 2.0), point(0.0, 2.0))))
        for (i in 1..5) {
            val east = 22.0 + 2 * i
            assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(turn, i, east).reason)
            assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(crosswalk, i, east).reason)
            assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(branch, i, east, north = 1.0).reason)
        }
    }

    @Test fun changingInstalledRouteDiscardsAllPreviousWalkingEvidence() {
        val navigator = navigator()
        val cue = confirm(navigator)
        assertTrue(navigator.reserveInstruction(cue))
        navigator.setRoute(route())
        assertFalse(navigator.isInstructionCurrent(cue, 5_100L, null))
        for (i in 6..9) assertNotEquals(WALKING_DIRECTION_GUIDANCE, fix(navigator, i, 22.0 + 2 * i).reason)
        assertEquals(WALKING_DIRECTION_GUIDANCE, fix(navigator, 10, 42.0).reason)
    }

    @Test fun parallelSidewalkKeepsGuidanceAndPreviewsButDoesNotExecuteTheTurn() {
        val navigator = navigator(sidewalkRoute())
        fix(navigator, 1, 5.0, accuracyM = 5f)
        var last: RouteNavigatorUpdate? = null
        for (second in 5..34) {
            val east = 12.0 + (second - 5) * 2.0
            val update = fix(navigator, second, east, north = -10.0, accuracyM = 5f)
            if (update.reason == "route_guidance_parallel_sidewalk" && east < 62.0) last = update
            assertFalse(update.instruction.orEmpty().contains("꺾으세요"))
            assertFalse(update.arrived || update.shouldReroute)
        }
        assertTrue(last?.instruction.orEmpty().contains("보행로를 따라 계속 가세요"))
        val preview = fix(navigator, 35, 72.0, north = -10.0, accuracyM = 5f)
        assertEquals("route_guidance_parallel_sidewalk", preview.reason)
        assertTrue(preview.instruction.orEmpty().contains("9시 방향 회전"))
        assertFalse(requireNotNull(preview.speechCueToken).isMappedTurn)

        // The same guide is still pending when the user reaches its verified approach.
        val resumed = fix(navigator, 39, 77.0, accuracyM = 3f)
        assertTrue(resumed.instruction.orEmpty().contains("9시 방향으로 꺾으세요"))
    }

    @Test fun kakaoSnappedDepartureOffersOnlyStraightReferenceUntilBothFixesJoin() {
        val nav = navigator().apply {
            val origin = point(0.0, -21.0)
            setRoute(route(), origin = TrustedLocation(origin.latitude, origin.longitude, 3.7f, 1_000L),
                waitForInitialRouteJoin = true)
        }
        for (second in 1..8) {
            val stationary = fix(nav, second, 0.0, north = -21.0, accuracyM = 3.7f)
            assertEquals("route_join_unverified", stationary.reason)
        }
        val moving = (9..16).map { second ->
            fix(nav, second, (second - 8) * 1.3, north = -21.0, accuracyM = 3.7f)
        }
        val cue = moving.first { it.speechCueToken != null }
        assertEquals("route_guidance_parallel_sidewalk", cue.reason)
        assertTrue(cue.instruction.orEmpty().contains("보행로를 따라 계속 가세요"))
        assertFalse(moving.any { it.arrived || it.shouldReroute || it.speechCueToken?.isMappedTurn == true })
        assertTrue(nav.isWaitingForInitialRouteJoin())
        assertNull(nav.currentAcceptedRouteMatchFor(16_000L))
        assertTrue(nav.hasCurrentDepartureSidewalkReference(16_000L))
        val latest = moving.last()
        assertTrue(nav.reserveInstruction(latest))
        assertTrue(nav.isInstructionStartContextCurrent(latest, 16_100L))
        val reversed = fix(nav, 17, 8.0, north = -21.0, accuracyM = 3.7f)
        assertTrue(reversed.cancelStaleNavigationSpeech)
        assertFalse(nav.isInstructionStartContextCurrent(latest, 17_100L))
        val filteredOnly = fix(nav, 18, 12.0, north = -21.0, filteredNorth = 0.0, accuracyM = 3.7f)
        assertEquals("route_join_unverified", filteredOnly.reason)
        assertTrue(nav.isWaitingForInitialRouteJoin())
        fix(nav, 19, 14.0, accuracyM = 3.7f)
        assertFalse(nav.isWaitingForInitialRouteJoin())
        assertNotNull(nav.currentAcceptedRouteMatchFor(19_000L))
    }

    @Test fun unverifiedDepartureMustNotEncourageEnteringAnOpposingLegOrCrossing() {
        val origins = listOf(-10.0, -30.0, -10.0)
        val routes = listOf(sidewalkRoute(turn = 212), route(), route().copy(
            polyline = listOf(point(0.0), point(200.0), point(200.0, -23.0), point(0.0, -23.0))))
        for ((index, candidate) in routes.withIndex()) {
            val start = if (index == 0) 61.0 else 3.0
            val north = origins[index]
            val origin = point(start, north)
            val nav = navigator(candidate).apply {
                setRoute(candidate, origin = TrustedLocation(origin.latitude, origin.longitude, 3f, 1_000L),
                    waitForInitialRouteJoin = true)
            }
            for (second in 1..9) {
                val update = fix(nav, second, start + 1.3 * (second - 1), north = north, accuracyM = 3f)
                assertFalse(update.instruction.orEmpty().contains("보행로를 따라 계속 가세요"))
                assertNull(update.speechCueToken)
                assertFalse(update.arrived)
            }
            assertTrue(nav.isWaitingForInitialRouteJoin())
        }
    }

    @Test fun denseKakaoApproachSpeaksAConditionalTurnBeforeEitherFixRejoins() {
        val corner = point(80.0, 9.5)
        val denseRoute = sidewalkRoute().copy(
            summary = WalkingRouteSummary(151, 151),
            polyline = listOf(point(0.0), point(22.0), point(40.0, 1.5), point(58.0, 4.5), corner, point(80.0, 80.0)),
            guidePoints = listOf(WalkingRouteGuidePoint(0, corner, null, 81, 70, turnType = 12)),
        )
        val nav = navigator(denseRoute)
        fun visit(second: Int, east: Double, north: Double, filteredNorth: Double = north) =
            fix(nav, second, east, north, accuracyM = 3f, filteredNorth = filteredNorth,
                facing = RouteFacingObservation(80.0, 5.0, second * 1_000L), reason = RouteCompassHeadingReason.VALID)

        visit(1, 6.0, 0.0)
        var approachHeard = false
        for (east in 8..78 step 2) {
            val second = east / 2
            val lineNorth = when {
                east <= 22 -> 0.0
                east <= 40 -> (east - 22) * 1.5 / 18
                east <= 58 -> 1.5 + (east - 40) * 3.0 / 18
                else -> 4.5 + (east - 58) * 5.0 / 22
            }
            val offset = (east - 6).coerceAtMost(10)
            val update = visit(second, east.toDouble(), lineNorth - offset)
            if (!approachHeard && update.instruction.orEmpty().contains("곧 경로 기준 9시 방향 회전입니다")) {
                assertTrue(nav.reserveInstruction(update))
                nav.acknowledgeInstruction(update, second * 1_000L)
                approachHeard = true
            }
            if (east >= 68) assertEquals(RouteMatchReason.ORDERED_SIDEWALK, nav.currentRouteMatch()?.reason)
            assertFalse(update.speechCueToken?.isVerifiedTurnApproach == true || update.arrived)
        }
        assertTrue(approachHeard)

        // The near-corner sentence differs from the already delivered advance preview.
        // A filtered fix nearer than 8 m is not a join while its fresh raw fix remains beside it.
        val reference = visit(40, 80.0, 0.0, filteredNorth = 2.0)
        assertTrue(nav.guidanceFieldLine(reference, 40_000L, fixEvaluation = true),
            reference.instruction.orEmpty().contains("보행로가 이어지는 곳에서 9시 방향으로 꺾으세요"))
        assertTrue(reference.instruction.orEmpty().contains("차도로 들어가지 마세요"))
        assertFalse(reference.instruction.orEmpty().contains("건너세요"))
        val referenceToken = requireNotNull(reference.speechCueToken)
        assertFalse(referenceToken.isMappedTurn || referenceToken.isVerifiedTurnApproach || referenceToken.requiresFacingEvidence)
        assertEquals(RouteMatchReason.ORDERED_SIDEWALK, nav.currentRouteMatch()?.reason)

        val rejoined = visit(42, 80.0, 5.0)
        assertTrue(rejoined.instruction.orEmpty().contains("9시 방향으로 꺾으세요"))
        assertTrue(requireNotNull(rejoined.speechCueToken).isVerifiedTurnApproach)
        assertFalse(rejoined.arrived || rejoined.shouldReroute)
    }

    @Test fun sidewalkTurnConfirmsTwelveOnlyAfterDeliveryAndStableOutgoingHeading() {
        val nav = navigator(sidewalkRoute())
        fix(nav, 1, 5.0, accuracyM = 5f)
        val corner = (5..39).map { second ->
            fix(nav, second, 12.0 + (second - 5) * 2.0, north = -10.0, accuracyM = 5f)
        }.last()
        assertTrue(corner.instruction.orEmpty().contains("보행로가 이어지는 곳에서 9시 방향으로 꺾으세요"))
        assertTrue(nav.reserveInstruction(corner))
        fun stationary(second: Int, heading: Double) = fix(nav, second, 80.0, north = -10.0, accuracyM = 5f,
            facing = RouteFacingObservation(heading, 5.0, second * 1_000L), reason = RouteCompassHeadingReason.VALID)

        assertFalse(stationary(40, 0.0).instruction.orEmpty().contains("방향이 맞았습니다"))
        assertTrue(nav.isInstructionCompletionCurrent(corner, 40_100L))
        nav.acknowledgeInstruction(corner, 40_100L)
        assertFalse(stationary(41, 180.0).instruction.orEmpty().contains("방향이 맞았습니다"))
        assertFalse(stationary(42, 0.0).instruction.orEmpty().contains("방향이 맞았습니다"))
        val straight = stationary(43, 0.0)
        assertEquals("방향이 맞았습니다. 보행로가 이어지면 12시 방향으로 가세요.", straight.instruction)
        assertEquals("turn_outgoing_aligned", straight.reason)
        assertFalse(straight.arrived)
        assertNull(nav.currentAcceptedRouteMatchFor(43_000L))
        val token = requireNotNull(straight.speechCueToken)
        assertTrue(token.requiresFacingEvidence)
        assertFalse(token.isMappedTurn || token.isVerifiedTurnApproach)
        assertTrue(nav.reserveInstruction(straight))
        assertTrue(nav.isInstructionCurrent(straight, 43_100L, RouteFacingObservation(0.0, 5.0, 43_100L)))
        assertFalse(nav.isInstructionCurrent(straight, 43_100L, RouteFacingObservation(180.0, 5.0, 43_100L)))
        assertTrue(nav.isInstructionCompletionCurrent(straight, 43_100L))
        nav.acknowledgeInstruction(straight, 43_100L)
        assertFalse(stationary(44, 0.0).instruction.orEmpty().contains("방향이 맞았습니다"))
    }

    @Test fun parallelSidewalkPreviewNeverCommandsTheCrossing() {
        val navigator = navigator(sidewalkRoute(turn = 212))
        fix(navigator, 1, 5.0, accuracyM = 5f)
        val updates = (5..35).map { second ->
            fix(navigator, second, 12.0 + (second - 5) * 2.0, north = -10.0, accuracyM = 5f)
        }
        val preview = updates.last()
        assertEquals("route_guidance_parallel_sidewalk", preview.reason)
        assertTrue(preview.instruction.orEmpty().contains("횡단보도"))
        assertTrue(preview.instruction.orEmpty().contains("횡단 판단은 대신하지 않습니다"))
        assertFalse(preview.instruction.orEmpty().contains("꺾으세요"))
        assertFalse(preview.instruction.orEmpty().contains("건너세요"))
        assertFalse(updates.any { it.speechCueToken?.isVerifiedTurnApproach == true || it.arrived })
    }

    @Test fun reversingOnTheParallelSidewalkRevokesAlreadyReservedForwardSpeech() {
        val navigator = navigator(sidewalkRoute())
        fix(navigator, 1, 5.0, accuracyM = 5f)
        val cue = (5..14).map { second ->
            fix(navigator, second, 12.0 + (second - 5) * 2.0, north = -10.0, accuracyM = 5f)
        }.last()
        assertEquals("route_guidance_parallel_sidewalk", cue.reason)
        assertTrue(navigator.reserveInstruction(cue))
        assertTrue(navigator.isInstructionStartContextCurrent(cue, 14_100L))
        val reversed = fix(navigator, 15, 28.0, north = -10.0, accuracyM = 5f)
        assertTrue(reversed.cancelStaleNavigationSpeech)
        assertFalse(navigator.isInstructionStartContextCurrent(cue, 15_100L))
    }

    @Test fun oppositeCourseOrLargerOffsetCannotStartParallelGuidance() {
        for (reverse in listOf(false, true)) {
            val navigator = navigator(sidewalkRoute())
            fix(navigator, 1, if (reverse) 55.0 else 5.0, accuracyM = 5f)
            for (second in 5..18) {
                val east = if (reverse) 50.0 - (second - 5) * 2.0 else 12.0 + (second - 5) * 2.0
                val update = fix(navigator, second, east, north = if (reverse) -10.0 else -19.0, accuracyM = 5f)
                assertFalse(update.instruction.orEmpty().contains("보행로를 따라 계속 가세요"))
            }
        }
    }

    @Test fun orderedSidewalkSurvivesRawGpsWobbleAcrossSeveralProviderSegments() {
        val navigator = navigator(sidewalkRoute())
        fix(navigator, 1, 5.0, accuracyM = 5f)
        val updates = (5..35).map { second ->
            val east = 12.0 + (second - 5) * 2.0
            val noisyNorth = if (second % 2 == 0) -12.0 else -8.0
            fix(navigator, second, east, north = noisyNorth, accuracyM = 5f, filteredNorth = -10.0)
        }
        // Individual raw courses alternate by over 60°, but the longer paired movement is east.
        assertTrue(updates[8].instruction.orEmpty().contains("보행로를 따라 계속 가세요"))
        assertTrue(updates[19].instruction.orEmpty().contains("보행로를 따라 계속 가세요"))
        assertTrue(updates.last().instruction.orEmpty().contains("9시 방향 회전"))
        assertFalse(updates.any { it.speechCueToken?.isVerifiedTurnApproach == true || it.arrived })
    }

    @Test fun straightPlaybackSurvivesAlternatingSidewalkAndAcceptedGpsFixes() {
        val nav = navigator(route())
        fix(nav, 1, 5.0, accuracyM = 5f)
        var cue: RouteNavigatorUpdate? = null
        for (second in 5..14) {
            val u = fix(nav, second, 12.0 + (second - 5) * 2, north = -9.5, accuracyM = 5f)
            if (u.reason == "route_guidance_parallel_sidewalk") cue = u
        }
        val playing = requireNotNull(cue)
        assertTrue(nav.reserveInstruction(playing))
        var retained = false
        for (second in 15..22) {
            val at = second * 1_000L
            val facing = RouteFacingObservation(90.0, 5.0, at)
            val update = fix(nav, second, 12.0 + (second - 5) * 2,
                north = if (second % 2 == 0) -9.0 else -7.5, accuracyM = 5f, facing = facing)
            retained = retained || nav.guidanceFieldLine(update, at, fixEvaluation = true)
                .contains("sidewalk_gate=straight_rejoin_hold")
            assertFalse("second=$second $update", update.cancelStaleNavigationSpeech)
            assertNull(update.instruction)
            assertTrue(nav.isInstructionCurrent(playing, at, facing))
            if (second == 18) {
                assertTrue(nav.isInstructionCompletionCurrent(playing, at))
                nav.acknowledgeInstruction(playing, at)
                break
            }
        }
        assertTrue("fixture crossed into ordinary route acceptance", retained)
        val normal = (19..32).map { second ->
            val at = second * 1_000L
            fix(nav, second, 12.0 + (second - 5) * 2, north = -2.0, accuracyM = 5f,
                facing = RouteFacingObservation(90.0, 5.0, at))
        }
        assertTrue(normal.take(4).none { it.instruction.orEmpty().contains("12시") })
        assertTrue(normal.drop(4).any { it.instruction.orEmpty().contains("12시") })
    }

    private fun sidewalkRoute(turn: Int = 12) = WalkingRoute(
        "ACCESSIBLE", WalkingRouteSummary(160, 160),
        listOf(point(0.0), point(22.0), point(47.0), point(80.0), point(80.0, 80.0)),
        listOf(WalkingRouteGuidePoint(0, point(80.0), null, 80, 80, turnType = turn)),
        provider = KAKAO_WALKING_PROVIDER,
    )

    private val unavailable = RouteCompassHeadingReason.SENSOR_STALLED

    private fun confirm(navigator: RouteNavigator): RouteNavigatorUpdate {
        for (i in 1..4) fix(navigator, i, 22.0 + 2 * i)
        return fix(navigator, 5, 32.0).also { assertEquals(WALKING_DIRECTION_GUIDANCE, it.reason) }
    }

    private fun navigator(route: WalkingRoute = route()): RouteNavigator = RouteNavigator(
        RouteNavigatorConfig(routeGuideVicinityEnabled = true, directionRecheckGraceMs = 0L, guidanceIntervalMs = 0L),
    ).apply { setRoute(route) }

    private fun route() = WalkingRoute("ACCESSIBLE", WalkingRouteSummary(200, 150),
        listOf(point(0.0), point(200.0)), emptyList(), provider = KAKAO_WALKING_PROVIDER)

    private fun fix(
        navigator: RouteNavigator, second: Int, east: Double, north: Double = 0.0,
        accuracyM: Float = 1f, filteredEast: Double = east, reason: RouteCompassHeadingReason? = unavailable,
        filteredNorth: Double = north, facing: RouteFacingObservation? = null,
    ): RouteNavigatorUpdate {
        val at = second * 1_000L
        val raw = point(east, north)
        return navigator.update(TrustedLocation(raw.latitude, raw.longitude, accuracyM, at), at, false,
            FilteredRoutePosition(point(filteredEast, filteredNorth), accuracyM.toDouble(), at),
            facingObservation = facing, facingUnavailableReason = reason)
    }

    private fun point(east: Double, north: Double = 0.0) =
        RoutePoint(north / 111_194.92664455874, east / 111_194.92664455874)
}

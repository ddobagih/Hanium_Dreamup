package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.FilteredRoutePosition
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class DirectionalCrosswalkRouteContractTest {
    @Test
    fun eachDirectionalCodeDecodesAndReachesActualGuidanceWithoutCrossingPermission() {
        directions.forEach { (code, direction) ->
            val route = decode(payload(code))
            assertEquals(code, route.guidePoints[1].turnType)
            val navigator = RouteNavigator().apply { setRoute(route) }
            val update = navigator.update(fix(20.0, 1_000), 1_000, false,
                facingObservation = RouteFacingObservation(0.0, 2.0, 1_000))

            assertEquals(1, update.guideIndex)
            assertTrue(update.instruction.orEmpty(), update.instruction.orEmpty()
                .contains("다음 횡단보도는 ${direction} 방향입니다."))
            assertReferenceOnly(update.instruction.orEmpty())
            assertTrue(navigator.reserveInstruction(update))
            assertTrue(navigator.isInstructionCurrent(update, 1_100,
                RouteFacingObservation(0.0, 2.0, 1_100)))
        }
    }

    @Test
    fun unknownFacingWithholdsLiveGuidanceWhileTheOverviewRemainsRouteRelative() {
        directions.forEach { (code, direction) ->
            val route = decode(payload(code))
            val navigator = RouteNavigator().apply { setRoute(route) }
            val update = navigator.update(fix(20.0, 1_000), 1_000, false, facingObservation = null)
            assertNull(update.instruction)
            assertNull(update.speechCueToken)
            assertFalse(navigator.reserveInstruction(update))
            val text = requireNotNull(route.guidePoints[1].maneuverOverview(40))
            assertTrue(text, text.contains("경로 기준으로 다음 횡단보도는 ${direction} 방향입니다."))
            assertReferenceOnly(text)
        }
    }

    @Test
    fun codeOnlyDiagonalCrosswalksNeedNewEvidenceAfterThePrecedingTurn() {
        for (code in 214..217) {
            fun north(meters: Double) = RoutePoint(meters / 111_194.92664455874, 0.0)
            val route = WalkingRoute("STAIR_AVOID", WalkingRouteSummary(200, 200),
                listOf(north(0.0), north(200.0)), listOf(
                    WalkingRouteGuidePoint(0, north(20.0), null, 20, 180, turnType = 13),
                    WalkingRouteGuidePoint(1, north(30.0), null, 30, 170, turnType = code),
                ))
            val navigator = RouteNavigator().apply { setRoute(route) }
            assertEquals(0, navigator.update(fix(0.0, 1_000), 1_000, false,
                facingObservation = RouteFacingObservation(0.0, 2.0, 1_000)).guideIndex)
            val jump = navigator.update(fix(40.0, 11_000), 11_000, false,
                facingObservation = RouteFacingObservation(0.0, 2.0, 11_000))
            assertEquals(1, jump.guideIndex)
            assertFalse(jump.arrivalCandidate)
        }
    }

    @Test
    fun normalizedCapturedProviderFixtureDecodesAndAnnouncesTheRightCrosswalk() {
        val source = requireNotNull(javaClass.getResourceAsStream("/navigation/directional-crosswalk-213.json"))
            .bufferedReader().use { it.readText() }
        val route = decode(JSONObject(source))
        assertEquals(213, route.guidePoints[1].turnType)
        assertEquals(15, route.guidePoints[1].facilityType)
        assertEquals(53, route.guidePoints[1].distanceFromStartM)
        assertEquals(7, route.polyline.size)
        for (heading in listOf(null, RouteFacingObservation(0.0, 2.0, 1_000))) {
            val navigator = RouteNavigator().apply { setRoute(route) }
            val point = route.polyline[1]
            val initial = navigator.update(TrustedLocation(point.latitude, point.longitude, 2f, 1_000),
                1_000, false, facingObservation = heading)
            val update = if (heading == null) {
                assertNull(initial.instruction)
                assertNull(initial.speechCueToken)
                assertFalse(navigator.reserveInstruction(initial))
                requireNotNull(navigator.currentGuidance(1_100, RouteFacingObservation(0.0, 2.0, 1_100)))
            } else initial
            assertEquals(1, update.guideIndex)
            assertNotNull(navigator.currentAcceptedRouteMatchFor(1_000))
            assertTrue(update.instruction.orEmpty(), update.instruction.orEmpty()
                .contains("다음 횡단보도는 3시 방향입니다."))
            assertReferenceOnly(update.instruction.orEmpty())
            assertTrue(navigator.reserveInstruction(update))
        }
    }

    @Test
    fun slowOutgoingFixesAdvanceToTheFollowingGuideWithoutApexOrPassageAnnouncement() {
        val route = capturedRoute()
        var now = 1_000L
        val navigator = RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = true),
            nowElapsedRealtimeMs = { now }).apply { setRoute(route) }
        val guide = route.guidePoints[1].point
        val incoming = route.polyline[3]
        val outgoing = route.polyline[5]
        fun observe(point: RoutePoint, heading: Double = 55.7): RouteNavigatorUpdate {
            now += 1_000
            return navigator.update(TrustedLocation(point.latitude, point.longitude, 2f, now), now, false,
                facingObservation = RouteFacingObservation(heading, 5.0, now))
        }
        val action = observe(interpolate(incoming, guide, 0.32), 180.0)
        assertTrue(action.instruction.orEmpty(), action.instruction.orEmpty().contains("경로 기준 3시 방향으로 꺾으세요"))
        assertFalse(action.instruction.orEmpty().contains("건너세요"))
        assertTrue(action.speechCueToken?.isCrosswalkApproach == true)
        assertTrue(navigator.reserveInstruction(action))
        assertTrue(navigator.isInstructionCurrent(action, now, null))
        assertTrue(navigator.isInstructionCompletionCurrent(action, now))
        navigator.acknowledgeInstruction(action, now)
        assertFalse(navigator.isInstructionCompletionCurrent(action, now))
        repeat(10) {
            val stationary = observe(interpolate(incoming, guide, 0.72), 270.0)
            assertNull(stationary.instruction)
        }
        val first = observe(interpolate(guide, outgoing, 0.26))
        assertEquals("crosswalk_passage_wait", first.reason)
        assertNull(first.instruction)
        val next = observe(interpolate(guide, outgoing, 0.38))
        assertEquals("crosswalk_passed", next.reason)
        assertEquals(2, next.guideIndex)
        assertNotNull(next.instruction)
        assertTrue(navigator.reserveInstruction(next))
        navigator.acknowledgeInstruction(next, now)
        assertFalse(navigator.isInstructionCompletionCurrent(next, now))
    }

    @Test fun kakaoCompasslessCrossingOnlyIdentifiesLocationAndWaitsForOutgoingMovement() {
        val route = decode(payload(213)).copy(provider = KAKAO_WALKING_PROVIDER)
        var now = 1_000L
        val nav = RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = true),
            nowElapsedRealtimeMs = { now }).apply { setRoute(route) }
        val guide = route.guidePoints[1].point
        val outgoing = route.polyline.last()
        fun observe(point: RoutePoint): RouteNavigatorUpdate {
            now += 1_000
            return nav.update(TrustedLocation(point.latitude, point.longitude, 2f, now), now, false,
                facingObservation = null, facingUnavailableReason = RouteCompassHeadingReason.SENSOR_STALLED)
        }

        val notice = observe(pointBeforeCrossing(route, 7.4))
        assertEquals("걸어오던 방향 기준, 3시 방향에 횡단보도가 있습니다. 주변을 직접 확인해 주세요.", notice.instruction)
        assertNoCrossingCommand(requireNotNull(notice.instruction))
        assertTrue(nav.reserveInstruction(notice))
        assertTrue(nav.isInstructionCurrent(notice, now, null))
        nav.acknowledgeInstruction(notice, now)
        repeat(4) { assertNull(observe(pointBeforeCrossing(route, 7.4)).instruction) }
        for (remainingM in listOf(5.0, 2.5, 0.5)) {
            assertNull(observe(pointBeforeCrossing(route, remainingM)).instruction)
        }
        assertNull(observe(interpolate(guide, outgoing, 0.015)).instruction)

        val near = interpolate(guide, outgoing, 0.04)
        repeat(3) {
            val stationary = observe(near)
            assertNull(stationary.instruction)
        }
        val next = observe(interpolate(guide, outgoing, 0.065))
        assertEquals("crosswalk_passed", next.reason)
        assertNull(next.guideIndex)
        assertEquals("가던 방향으로 계속 가세요.", next.instruction)
        assertTrue(nav.reserveInstruction(next))
        assertTrue(nav.isInstructionCurrent(next, now, null))
    }

    @Test
    fun alignedCrosswalkGivesTheNextActionAtTheFieldDistanceWithoutConfirmingPassage() {
        val route = capturedRoute()
        val nav = RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = true)).apply { setRoute(route) }
        val corner = route.guidePoints[1].point
        val near = pointBeforeCrossing(route, 7.4)
        val heading = bearingDegrees(corner.latitude, corner.longitude,
            route.polyline[5].latitude, route.polyline[5].longitude).toDouble()
        val command = nav.update(TrustedLocation(near.latitude, near.longitude, 2f, 1_000L), 1_000L, false)
        assertTrue(command.instruction, command.instruction.orEmpty().contains("꺾으세요"))
        assertTrue(nav.reserveInstruction(command))
        nav.acknowledgeInstruction(command, 1_100L)
        assertNull(nav.retryGuidance(1_250L, RouteFacingObservation(heading + 25.0, 5.0, 1_250L))?.instruction)
        val aligned = requireNotNull(nav.retryGuidance(1_500L, RouteFacingObservation(heading + 25.0, 5.0, 1_500L)))
        assertEquals(1, aligned.guideIndex)
        assertEquals("방향이 맞았습니다. 횡단보도는 12시 방향입니다. 횡단보도 위치와 신호, 주변을 직접 확인하고 안전할 때 이용하세요.",
            aligned.instruction)
        assertTrue(nav.reserveInstruction(aligned))
        assertTrue(nav.isInstructionCurrent(aligned, 1_500L, RouteFacingObservation(heading + 25.0, 5.0, 1_500L)))
        assertFalse(nav.isInstructionCurrent(aligned, 1_500L, RouteFacingObservation(heading + 31.0, 5.0, 1_500L)))
        nav.acknowledgeInstruction(aligned, 1_600L)
        val stationary = nav.update(TrustedLocation(near.latitude, near.longitude, 2f, 2_500L), 2_500L, false,
            facingObservation = RouteFacingObservation(heading, 5.0, 2_500L))
        assertEquals(1, nav.routeTurnDecision(stationary, 2_500L)?.get("guide_index"))
        assertNull(stationary.instruction)
    }

    @Test fun crossingCanBeAnnouncedAtNineMetersButDoesNotCommandATurnUntilEight() {
        val route = capturedRoute()
        for (distanceM in listOf(9.0, 7.9)) {
            val nav = RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = true)).apply { setRoute(route) }
            val point = pointBeforeCrossing(route, distanceM)
            val update = nav.update(TrustedLocation(point.latitude, point.longitude, 2f, 1_000L), 1_000L, false)
            val text = requireNotNull(update.instruction)
            if (distanceM > 8.0) {
                assertTrue(text, text.contains("3시 방향에 횡단보도"))
                assertNoCrossingCommand(text)
                assertEquals("outside_ordered_turn", nav.routeTurnDecision(update, 1_000L)?.get("reason"))
            } else assertTrue(text, text.contains("3시 방향으로 꺾으세요"))
        }
    }

    @Test
    fun crossingManeuverAllowsRawFixUpToFifteenMetersWhenTheRouteMatchIsClose() {
        val route = capturedRoute()
        val crossing = route.guidePoints[1].point
        val close = interpolate(route.polyline[3], crossing, 0.32)
        for (rawDistanceM in listOf(11.0, 15.0, 15.1)) {
            val navigator = RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = true)).apply { setRoute(route) }
            val raw = crossing.copy(latitude = crossing.latitude - rawDistanceM / 111_194.92664455874)
            val update = navigator.update(TrustedLocation(raw.latitude, raw.longitude, 5f, 1_000L), 1_000L, false,
                FilteredRoutePosition(close, 2.0, 1_000L), facingObservation = null)
            assertNotNull(navigator.currentAcceptedRouteMatchFor(1_000L))
            val text = requireNotNull(update.instruction)
            if (rawDistanceM <= 15.0) {
                assertTrue(text, text.contains("경로 기준 3시 방향으로 꺾으세요"))
            } else {
                assertTrue(text, text.contains("3시 방향에 횡단보도"))
                assertNoCrossingCommand(text)
                assertEquals("outside_raw_turn_radius", navigator.routeTurnDecision(update, 1_000L)?.get("reason"))
            }
        }
    }

    @Test
    fun crossingCodeCannotCommandRightWhenTheLocalRouteActuallyTurnsLeft() {
        val original = capturedRoute()
        val crossing = original.guidePoints[1].point
        val points = original.polyline.mapIndexed { index, point ->
            if (index <= 4) point else point.copy(longitude = 2 * crossing.longitude - point.longitude)
        }
        val route = original.copy(polyline = points)
        val navigator = RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = true)).apply { setRoute(route) }
        val near = interpolate(route.polyline[3], crossing, 0.32)
        val update = navigator.update(TrustedLocation(near.latitude, near.longitude, 2f, 1_000), 1_000, false)
        assertTrue(update.instruction.orEmpty(), update.instruction.orEmpty().contains("3시 방향에 횡단보도"))
        assertNoCrossingCommand(update.instruction.orEmpty())
    }

    @Test
    fun stationaryOutgoingFixProducesOneRecheckAndMovementResumesWithoutRepeatingIt() {
        val route = capturedRoute()
        var now = 1_000L
        val navigator = RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = true),
            nowElapsedRealtimeMs = { now }).apply { setRoute(route) }
        val guide = route.guidePoints[1].point
        val outgoing = route.polyline[5]
        fun observe(point: RoutePoint): RouteNavigatorUpdate {
            now += 1_000
            return navigator.update(TrustedLocation(point.latitude, point.longitude, 2f, now), now, false,
                facingObservation = RouteFacingObservation(55.7, 5.0, now))
        }
        observe(interpolate(route.polyline[3], guide, 0.3))
        val still = interpolate(guide, outgoing, 0.26)
        val waiting = (0..16).map { observe(still) }
        assertTrue(waiting.any { it.reason == "crosswalk_passage_wait" })
        assertEquals(1, waiting.count { it.reason == "crosswalk_passage_recheck" && it.instruction != null })
        assertTrue(waiting.none { it.guideIndex == 2 || it.instruction.orEmpty().contains("통과 여부") })
        assertEquals(RouteNavigatorUserDecision.LOCATION_RECHECK, navigator.pendingUserDecision())
        val next = observe(interpolate(guide, outgoing, 0.40))
        assertEquals(2, next.guideIndex)
        assertNull(navigator.pendingUserDecision())
    }

    private fun capturedRoute(): WalkingRoute =
        requireNotNull(javaClass.getResourceAsStream("/navigation/directional-crosswalk-213.json"))
            .bufferedReader().use { decode(JSONObject(it.readText())) }

    private fun pointBeforeCrossing(route: WalkingRoute, distanceM: Double): RoutePoint {
        var remaining = distanceM
        for (index in route.polyline.indexOf(route.guidePoints[1].point) downTo 1) {
            val from = route.polyline[index]
            val to = route.polyline[index - 1]
            val length = haversineMeters(from.latitude, from.longitude, to.latitude, to.longitude)
            if (remaining <= length) return interpolate(from, to, remaining / length)
            remaining -= length
        }
        error("Fixture is too short for $distanceM m approach")
    }

    private fun interpolate(from: RoutePoint, to: RoutePoint, fraction: Double) =
        RoutePoint(from.latitude + (to.latitude - from.latitude) * fraction,
            from.longitude + (to.longitude - from.longitude) * fraction)

    @Test
    fun plainCrosswalkMissingCodeAndUnknownCodeCannotCertifyTheCorner() {
        listOf(null, 11, 211, 218, 999).forEach { code ->
            val error = assertThrows(GatewayResponseProtocolException::class.java) { decode(payload(code)) }
            assertEquals("invalid gateway response: route_guidance_incomplete", error.message)
        }
    }

    @Test
    fun aDirectionalCrosswalkAtAnotherPointCannotHideAMissingNinetyDegreeCorner() {
        val json = payload(213)
        val unrelated = point(0.0, 35.0)
        json.getJSONArray("guide_points").getJSONObject(1)
            .put("point", unrelated).put("distance_from_start_m", 35).put("remaining_distance_m", 105)
        val error = assertThrows(GatewayResponseProtocolException::class.java) { decode(json) }
        assertEquals("invalid gateway response: route_guidance_incomplete", error.message)
    }

    private fun assertReferenceOnly(text: String) {
        assertTrue(text, text.contains(CROSSWALK_REFERENCE_NOTICE_KO))
        assertNoCrossingCommand(text)
    }

    private fun assertNoCrossingCommand(text: String) {
        listOf("건너세요", "꺾으세요", "이동하세요", "직진하세요", "신호가", "초록", "원문").forEach {
            assertFalse(text, text.contains(it))
        }
    }

    private fun decode(json: JSONObject): WalkingRoute {
        val points = json.getJSONArray("polyline")
        fun routePoint(index: Int) = points.getJSONObject(index).let {
            RoutePoint(it.getDouble("latitude"), it.getDouble("longitude"))
        }
        return parseWalkingRoute(json, WalkingRouteRequest(routePoint(0), routePoint(points.length() - 1)))
    }

    private fun payload(code: Int?): JSONObject {
        val bearing = when (code) {
            212 -> -90.0
            214 -> -120.0
            215 -> -65.0
            216 -> 65.0
            217 -> 120.0
            else -> 90.0
        }
        val angle = Math.toRadians(bearing)
        val start = point(0.0, 0.0)
        val corner = point(0.0, 60.0)
        val end = point(80.0 * sin(angle), 60.0 + 80.0 * cos(angle))
        val crossing = JSONObject().put("index", 1).put("point", corner)
            .put("distance_from_start_m", 60).put("remaining_distance_m", 80)
            .put("instruction", "원문 신호가 초록이면 건너세요")
        if (code != null) crossing.put("turn_type", code)
        return JSONObject().put("schema_version", "walksafe.walking_route.v1")
            .put("provider", "tmap_pedestrian").put("priority", "STAIR_AVOID")
            .put("provider_result_code", 0)
            .put("summary", JSONObject().put("distance_m", 140).put("duration_s", 120))
            .put("polyline", JSONArray().put(start).put(corner).put(end))
            .put("steps", JSONArray()
                .put(JSONObject().put("index", 0).put("distance_m", 60).put("duration_s", 50)
                    .put("points", JSONArray().put(start).put(corner)))
                .put(JSONObject().put("index", 1).put("distance_m", 80).put("duration_s", 70)
                    .put("points", JSONArray().put(corner).put(end))))
            .put("guide_points", JSONArray()
                .put(JSONObject().put("index", 0).put("point", start).put("turn_type", 200)
                    .put("point_type", "SP").put("distance_from_start_m", 0).put("remaining_distance_m", 140))
                .put(crossing))
    }

    private fun point(east: Double, north: Double) = JSONObject()
        .put("latitude", north / 111_194.92664455874).put("longitude", east / 111_194.92664455874)

    private fun fix(north: Double, at: Long) = TrustedLocation(north / 111_194.92664455874, 0.0, 2f, at)

    private val directions = mapOf(212 to "9시", 213 to "3시", 214 to "8시", 215 to "10시", 216 to "2시", 217 to "4시")
}

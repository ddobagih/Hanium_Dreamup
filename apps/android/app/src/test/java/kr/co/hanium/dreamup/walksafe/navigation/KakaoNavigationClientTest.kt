package kr.co.hanium.dreamup.walksafe.navigation

import java.util.concurrent.CancellationException
import kr.co.hanium.dreamup.walksafe.network.CancellableNetworkCall
import kr.co.hanium.dreamup.walksafe.network.GatewayFieldSession
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class KakaoNavigationClientTest {
    @Test fun `relay calls use only approved HTTPS paths and do not forward point names or a session`() {
        val transport = RecordingTransport()
        val client = BackendWalkingRouteClient(transport, RELAY)
        val route = client.fetchRoute(SESSION, REQUEST)
        assertEquals(KAKAO_WALKING_PROVIDER, route.provider)
        assertEquals("ACCESSIBLE", route.priority)
        assertEquals("STAIR_AVOID", REQUEST.priority)
        assertEquals("$RELAY/api/navigation/walking", transport.url)
        val body = JSONObject(transport.body)
        assertEquals("ACCESSIBLE", body.getString("priority"))
        assertTrue(body.getBoolean("turn_clock_hours"))
        assertFalse(body.has("route_provider"))
        assertFalse(body.getJSONObject("origin").has("name"))
        assertFalse(body.getJSONObject("destination").has("name"))
        assertNull(transport.session)

        assertEquals("kakao_local", client.searchDestinations(SESSION, "Station", 4, REQUEST.origin).provider)
        assertEquals(
            "$RELAY/api/navigation/destinations/search?query=Station&limit=4&origin_lat=37.0&origin_lng=127.0",
            transport.url,
        )
        assertNull(transport.session)
    }

    @Test fun `OSM route and reroute go through the same private relay but search remains Kakao`() {
        val transport = RecordingTransport().apply {
            route = JSONObject(ROUTE_RESPONSE).put("provider", "osm_osrm").toString()
        }
        val client = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
        val newOrigin = REQUEST.origin.copy(latitude = 37.00004, longitude = 127.00001)
        for (request in listOf(REQUEST, REQUEST.copy(origin = newOrigin))) {
            val route = client.fetchRouteCall(SESSION, request).execute()
            assertEquals("osm_osrm", client.routeProvider)
            assertEquals("osm_osrm", route.provider)
            assertEquals("$RELAY/api/navigation/walking", transport.url)
            val body = JSONObject(transport.body)
            assertEquals(setOf("origin", "destination", "priority", "turn_clock_hours", "route_provider"), body.keys().asSequence().toSet())
            assertEquals("osm_osrm", body.getString("route_provider"))
            assertEquals("ACCESSIBLE", body.getString("priority"))
            assertTrue(body.getBoolean("turn_clock_hours"))
            val origin = body.getJSONObject("origin")
            assertEquals(setOf("latitude", "longitude"), origin.keys().asSequence().toSet())
            assertEquals(request.origin.latitude, origin.getDouble("latitude"), 0.0)
            assertEquals(request.origin.longitude, origin.getDouble("longitude"), 0.0)
            assertEquals(setOf("latitude", "longitude"), body.getJSONObject("destination").keys().asSequence().toSet())
            assertNull(transport.session)
        }

        assertEquals("kakao_local", client.searchDestinations(SESSION, "Station", 4, REQUEST.origin).provider)
        assertEquals(
            "$RELAY/api/navigation/destinations/search?query=Station&limit=4&origin_lat=37.0&origin_lng=127.0",
            transport.url,
        )
        assertNull(transport.session)
        transport.search = JSONObject(transport.search).put("provider", "osm_osrm").toString()
        assertProtocolError("provider_invalid") { client.searchDestinations(SESSION, "Station", 4, null) }
    }

    @Test fun `OSM routes and reroutes to the validated Kakao penultimate or third from last vertex`() {
        val approach = RoutePoint(36.140727, 128.396082)
        val upstream = HALL_POI.copy(latitude = 36.1454)
        val last = HALL_POI.copy(latitude = 36.1464)
        for (tailAfterBest in listOf(listOf(last), listOf(HALL_POI.copy(latitude = 36.1461), last))) {
            val best = HALL_POI.copy(latitude = 36.14585)
            val transport = RecordingTransport().apply {
                search = DIGITAL_HALL_SEARCH
                route = relayRoute(KAKAO_WALKING_PROVIDER, listOf(approach, upstream, best) + tailAfterBest)
            }
            val client = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
            val selected = client.searchDestinations(SESSION, "Station", 4, approach).results.single()
            assertEquals(1, transport.relayPostExecutions)
            assertEquals("$RELAY/api/navigation/walking", transport.url)
            val lookup = JSONObject(transport.body)
            assertTrue(jsonPoint(approach).similar(lookup.getJSONObject("origin")))
            assertTrue(jsonPoint(HALL_POI).similar(lookup.getJSONObject("destination")))
            assertFalse(lookup.has("route_provider"))
            assertNull(transport.session)
            assertEquals("17563291", selected.id)
            assertEquals(HALL_POI.name, selected.name)
            assertEquals(best, selected.point)
            assertEquals(
                haversineMeters(approach.latitude, approach.longitude, best.latitude, best.longitude).roundToInt(),
                selected.distanceM,
            )
            assertEquals(DestinationDistanceSource.STRAIGHT_LINE, selected.distanceSource)

            val snappedEnd = best.copy(latitude = 36.14588, name = null)
            for (current in listOf(RoutePoint(36.1412, 128.39603), RoutePoint(36.1454, 128.393))) {
                transport.route = relayRoute(OSM_WALKING_PROVIDER, listOf(current, snappedEnd))
                val route = client.fetchRoute(SESSION, WalkingRouteRequest(current, selected.point))
                val body = JSONObject(transport.body)
                assertEquals(OSM_WALKING_PROVIDER, body.getString("route_provider"))
                assertTrue(jsonPoint(current).similar(body.getJSONObject("origin")))
                assertTrue(jsonPoint(best).similar(body.getJSONObject("destination")))
                assertEquals(listOf(current, snappedEnd), route.polyline)
            }
            assertEquals(3, transport.relayPostExecutions)
        }
    }

    @Test fun `Kakao endpoint lookup requires the OSM provider, approach location, and exact Kakao POI`() {
        val transport = RecordingTransport().apply { search = DIGITAL_HALL_SEARCH }
        val nearby = RoutePoint(36.140727, 128.396082)
        val osm = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
        val kakao = BackendWalkingRouteClient(transport, RELAY)
        val tmap = BackendWalkingRouteClient(transport)
        fun result(client: BackendWalkingRouteClient, origin: RoutePoint?) =
            client.searchDestinations(SESSION, "Station", 4, origin).results.single().point

        assertEquals(HALL_POI, result(osm, null))
        assertEquals(HALL_POI, result(osm, RoutePoint(nearby.latitude - .002, nearby.longitude)))
        assertEquals(HALL_POI, result(osm, RoutePoint(nearby.latitude, nearby.longitude + .002)))
        assertEquals(HALL_POI, result(kakao, nearby))
        transport.search = JSONObject(DIGITAL_HALL_SEARCH).put("provider", "tmap_poi").toString()
        assertEquals(HALL_POI, result(tmap, nearby))
        transport.search = DIGITAL_HALL_SEARCH.replace("17563291", "17563292")
        assertEquals(HALL_POI, result(osm, nearby))
        transport.search = DIGITAL_HALL_SEARCH.replace("36.1458591848598", "36.14586")
        assertEquals(HALL_POI.copy(latitude = 36.14586), result(osm, nearby))
        assertEquals(0, transport.relayPostExecutions)
    }

    @Test fun `campus endpoint lookup propagates invalid Kakao walking responses without a fallback target`() {
        val transport = RecordingTransport().apply {
            search = DIGITAL_HALL_SEARCH
            route = JSONObject(ROUTE_RESPONSE).put("provider", OSM_WALKING_PROVIDER).toString()
        }
        val client = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
        val origin = RoutePoint(36.140727, 128.396082)
        assertProtocolError("provider_invalid") { client.searchDestinations(SESSION, "Station", 4, origin) }
        transport.route = ROUTE_RESPONSE
        assertProtocolError("route_endpoint_mismatch") { client.searchDestinations(SESSION, "Station", 4, origin) }
        assertEquals(2, transport.relayPostExecutions)
    }

    @Test fun `campus endpoint search cancels the active relay leg and rejects late results`() {
        for (cancelOnExecution in 1..2) {
            val origin = RoutePoint(36.140727, 128.396082)
            val transport = RecordingTransport().apply {
                search = DIGITAL_HALL_SEARCH
                route = relayRoute(KAKAO_WALKING_PROVIDER, listOf(origin, HALL_POI))
            }
            val client = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
            val call = client.searchDestinationsCall(SESSION, "Station", 4, origin)
            var executions = 0
            transport.onRelayExecute = { if (++executions == cancelOnExecution) call.cancel() }
            assertThrows(CancellationException::class.java) { call.execute() }
            assertEquals(cancelOnExecution, executions)
            assertEquals(cancelOnExecution - 1, transport.relayPostExecutions)
            assertEquals(
                listOf(if (cancelOnExecution == 1) "search" else "walking"),
                transport.cancelledRelayLegs,
            )
        }
    }

    @Test fun `campus endpoint search cancels a walking call published after cancellation`() {
        val transport = RecordingTransport().apply { search = DIGITAL_HALL_SEARCH }
        val client = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
        val call = client.searchDestinationsCall(SESSION, "Station", 4, RoutePoint(36.140727, 128.396082))
        transport.onRelayPostCreated = call::cancel
        assertThrows(CancellationException::class.java) { call.execute() }
        assertEquals(listOf("search", "walking"), transport.cancelledRelayLegs)
        assertEquals(0, transport.relayPostExecutions)
    }

    @Test fun `OSM requires the relay and rejects wrong route provenance without retrying another provider`() {
        assertThrows(IllegalArgumentException::class.java) { BackendWalkingRouteClient(kakaoOsmRouting = true) }
        val transport = RecordingTransport()
        val osm = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
        var relayCalls = 0
        transport.onRelayExecute = { relayCalls++ }
        for (provider in listOf("kakao_walk", "tmap_pedestrian")) {
            transport.route = JSONObject(ROUTE_RESPONSE).put("provider", provider).toString()
            assertProtocolError("provider_invalid") { osm.fetchRoute(SESSION, REQUEST) }
        }
        transport.route = JSONObject(ROUTE_RESPONSE).put("provider", "osm_osrm").toString()
        assertProtocolError("provider_invalid") { BackendWalkingRouteClient(transport, RELAY).fetchRoute(SESSION, REQUEST) }
        assertProtocolError("provider_invalid") { BackendWalkingRouteClient(transport).fetchRoute(SESSION, REQUEST) }
        assertEquals(3, relayCalls)
    }

    @Test fun `OSM retains the returned endpoint even when a previous vertex is closer to the Kakao POI`() {
        val origin = RoutePoint(37.0, 127.0)
        val poi = RoutePoint(37.001, 127.0)
        val endpoint = RoutePoint(37.0014, 127.0)
        fun point(p: RoutePoint) = JSONObject().put("latitude", p.latitude).put("longitude", p.longitude)
        val points = JSONArray().put(point(origin)).put(point(poi)).put(point(endpoint))
        val payload = JSONObject(ROUTE_RESPONSE).put("provider", "osm_osrm")
            .put("distance_source", "provider_total_geometry_scaled")
            .put("summary", JSONObject().put("distance_m", 156).put("duration_s", 120))
            .put("polyline", points)
            .put("steps", JSONArray().put(JSONObject().put("index", 0).put("distance_m", 156)
                .put("duration_s", 120).put("points", points)))
            .put("guide_points", JSONArray().put(JSONObject().put("index", 0).put("point", point(endpoint))
                .put("distance_from_start_m", 156).put("remaining_distance_m", 0).put("turn_type", 201)))
        val transport = RecordingTransport().apply { route = payload.toString() }
        val client = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
        val route = client.fetchRoute(SESSION, REQUEST.copy(destination = poi))
        assertEquals(listOf(origin, poi, endpoint), route.polyline)
        assertEquals(route.polyline, route.steps.single().points)
        assertEquals(endpoint, route.guidePoints.single().point)
        assertEquals(156, route.summary.distanceM)
    }

    @Test fun `OSM-specific errors identify the provider layer without TMAP or Kakao blame`() {
        val transport = RecordingTransport()
        val client = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting = true)
        var relayCalls = 0
        for ((code, status, kind) in listOf(
            Triple("osm_timeout", 504, NavigationBackendErrorKind.TIMEOUT),
            Triple("osm_provider_error", 502, NavigationBackendErrorKind.PROVIDER_UNAVAILABLE),
            Triple("invalid_osm_response", 502, NavigationBackendErrorKind.INVALID_RESPONSE),
        )) {
            transport.onRelayExecute = {
                relayCalls++
                throw GatewayProxyHttpException(status, "walking_route_failed", code)
            }
            val error = assertThrows(GatewayProxyHttpException::class.java) { client.fetchRoute(SESSION, REQUEST) }
            assertEquals(code, error.backendCode)
            val failure = classifyNavigationBackendFailure(error)
            assertEquals(kind, failure.kind)
            assertEquals(NavigationFailureLayer.PROVIDER, failure.layer)
            assertFalse(failure.isUserSessionAuthentication)
            assertEquals(kind.userMessage, failure.routeUserMessage)
        }
        assertEquals(3, relayCalls)
        assertNull(transport.session)
    }

    @Test fun `relay rejects unapproved origins and paths without falling back to the gateway`() {
        listOf(
            "http://127.0.0.1:18872", RELAY.replace("https://", "http://"), RELAY.removeSuffix(":9443"),
            "$RELAY/", "$RELAY@remote.example", " $RELAY", "$RELAY?query=Station",
        ).forEach { origin ->
            assertThrows(IllegalArgumentException::class.java) { BackendWalkingRouteClient(kakaoNavigationOrigin = origin) }
        }
        val transport = HttpUrlConnectionWalkingRouteTransport()
        listOf("$RELAY/not-navigation", "$RELAY/api/navigation/walking", "$RELAY@remote.example/api/navigation/destinations/search")
            .forEach { endpoint ->
                assertThrows(IllegalArgumentException::class.java) { transport.getKakaoCall(endpoint) }
            }
        assertThrows(IllegalArgumentException::class.java) {
            transport.postKakaoCall("$RELAY/api/navigation/walking?query=Station", "{}")
        }
    }

    @Test fun `default gateway and public parsers reject Kakao responses while the relay rejects TMAP`() {
        val transport = RecordingTransport()
        val gateway = BackendWalkingRouteClient(transport, kakaoNavigationOrigin = "")
        val kakao = BackendWalkingRouteClient(transport, RELAY)
        assertProtocolError("provider_invalid") { gateway.fetchRoute(SESSION, REQUEST) }
        assertProtocolError("provider_invalid") { gateway.searchDestinations(SESSION, "Station", 1, null) }
        assertProtocolError("provider_invalid") { parseWalkingRoute(JSONObject(transport.route), REQUEST) }
        assertProtocolError("provider_invalid") { parseDestinationSearchResponse(JSONObject(transport.search), "Station") }

        transport.route = JSONObject(transport.route).put("provider", "tmap_pedestrian")
            .put("priority", "STAIR_AVOID").toString()
        transport.search = JSONObject(transport.search).put("provider", "tmap_poi").toString()
        assertProtocolError("provider_invalid") { kakao.fetchRoute(SESSION, REQUEST) }
        assertProtocolError("provider_invalid") { kakao.searchDestinations(SESSION, "Station", 1, null) }

        assertEquals("tmap_pedestrian", gateway.fetchRoute(SESSION, REQUEST).provider)
        assertEquals("${SESSION.gatewayBaseUrl}/api/navigation/walking", transport.url)
        assertSame(SESSION, transport.session)
        assertEquals(REQUEST.origin.name, JSONObject(transport.body).getJSONObject("origin").getString("name"))
        assertEquals("tmap_poi", gateway.searchDestinations(SESSION, "Station", 1, null).provider)
        assertSame(SESSION, transport.session)
    }

    @Test fun `Kakao ends at the closer penultimate vertex and omits the turn onto the last edge`() {
        val transport = RecordingTransport()
        val directionChange = JSONObject().put("latitude", 37.001).put("longitude", 127.0)
        val providerEnd = JSONObject().put("latitude", 37.001).put("longitude", 127.001)
        transport.route = JSONObject(ROUTE_RESPONSE).apply {
            getJSONObject("summary").put("distance_m", 200).put("duration_s", 210)
            getJSONArray("polyline").put(providerEnd)
            getJSONArray("steps").put(JSONObject().put("index", 1).put("distance_m", 80).put("duration_s", 120)
                .put("points", JSONArray().put(directionChange).put(providerEnd)))
            getJSONArray("guide_points").getJSONObject(0).put("turn_type", 13)
                .put("distance_from_start_m", 111).put("remaining_distance_m", 89)
            getJSONArray("guide_points").put(JSONObject().put("index", 1).put("turn_type", 201)
                .put("point", providerEnd).put("distance_from_start_m", 200).put("remaining_distance_m", 0))
        }.toString()
        val client = BackendWalkingRouteClient(transport, RELAY)
        val route = client.fetchRoute(SESSION, REQUEST)
        assertEquals(listOf(REQUEST.origin.copy(name = null), RoutePoint(37.001, 127.0)), route.polyline)
        assertEquals(90, route.summary.durationS)
        assertEquals(route.summary.distanceM, route.steps.single().distanceM)
        assertEquals(route.polyline, route.steps.single().points)
        assertEquals(201, route.guidePoints.single().turnType)
        assertEquals(route.polyline.last(), route.guidePoints.single().point)
        assertEquals(0, route.guidePoints.single().remainingDistanceM)
        val original = client.fetchRoute(SESSION, REQUEST.copy(destination = RoutePoint(37.001, 127.001)))
        assertEquals(RoutePoint(37.001, 127.001), original.polyline.last())
        assertEquals(200, original.summary.distanceM)
        assertProtocolError("route_endpoint_mismatch") {
            client.fetchRoute(SESSION, REQUEST.copy(destination = RoutePoint(37.001, 126.9997)))
        }
    }

    @Test fun `Kakao drops two final edges across step boundaries when the third vertex is closest`() {
        val transport = RecordingTransport()
        fun vertex(lat: Double, lon: Double) = JSONObject().put("latitude", lat).put("longitude", lon)
        val penultimate = vertex(37.001, 127.0004)
        val last = vertex(37.001, 127.0008)
        transport.route = JSONObject(ROUTE_RESPONSE).apply {
            getJSONObject("summary").put("distance_m", 182).put("duration_s", 150)
            getJSONArray("polyline").put(penultimate).put(last)
            getJSONArray("steps").apply {
                getJSONObject(0).put("distance_m", 147).getJSONArray("points").put(penultimate)
                put(JSONObject().put("index", 1).put("distance_m", 35).put("duration_s", 60)
                    .put("points", JSONArray().put(penultimate).put(last)))
            }
            getJSONArray("guide_points").getJSONObject(0).put("turn_type", 13)
                .put("distance_from_start_m", 111).put("remaining_distance_m", 71)
            getJSONArray("guide_points").put(JSONObject().put("index", 1).put("turn_type", 201)
                .put("point", last).put("distance_from_start_m", 182).put("remaining_distance_m", 0))
        }.toString()
        val route = BackendWalkingRouteClient(transport, RELAY).fetchRoute(SESSION, REQUEST)
        val expected = REQUEST.destination.copy(name = null)
        assertEquals(listOf(REQUEST.origin.copy(name = null), expected), route.polyline)
        assertEquals(route.polyline, route.steps.single().points)
        assertEquals(111, route.summary.distanceM)
        assertEquals(68, route.summary.durationS)
        assertEquals(68, route.steps.single().durationS)
        assertEquals(expected, route.guidePoints.single().point)
        assertEquals(201, route.guidePoints.single().turnType)
        assertEquals(0, route.guidePoints.single().remainingDistanceM)
    }

    @Test fun `a one-edge Kakao route keeps its finish instead of ending at the origin`() {
        val nearOrigin = REQUEST.copy(destination = RoutePoint(37.0002, 127.0))
        val route = BackendWalkingRouteClient(RecordingTransport(), RELAY).fetchRoute(SESSION, nearOrigin)
        assertEquals(REQUEST.destination.copy(name = null), route.polyline.last())
    }
    @Test fun `Kakao requires integer success accessible priority and matching step and guide geometry`() {
        val transport = RecordingTransport()
        val client = BackendWalkingRouteClient(transport, RELAY)
        val goodRoute = transport.route
        val goodSearch = transport.search
        for (literal in listOf("1", "\"0\"", "0.0", "null")) {
            transport.route = goodRoute.replace("\"provider_result_code\":0", "\"provider_result_code\":$literal")
            transport.search = goodSearch.replace("\"provider_result_code\":0", "\"provider_result_code\":$literal")
            assertProtocolError("route_provider_result_invalid") { client.fetchRoute(SESSION, REQUEST) }
            assertProtocolError("destination_provider_result_invalid") { client.searchDestinations(SESSION, "Station", 1, null) }
        }
        transport.route = JSONObject(goodRoute).put("priority", "STAIR_AVOID").toString()
        assertProtocolError("route_priority_invalid") { client.fetchRoute(SESSION, REQUEST) }
        transport.route = JSONObject(goodRoute).put("steps", JSONArray()).toString()
        assertProtocolError("route_steps_invalid") { client.fetchRoute(SESSION, REQUEST) }
        transport.route = JSONObject(goodRoute).apply {
            getJSONArray("steps").getJSONObject(0).getJSONArray("points").getJSONObject(1).put("longitude", 128.0)
        }.toString()
        assertProtocolError("route_step_geometry_mismatch") { client.fetchRoute(SESSION, REQUEST) }
        transport.route = JSONObject(goodRoute).apply {
            getJSONArray("guide_points").getJSONObject(0).getJSONObject("point").put("longitude", 128.0)
        }.toString()
        assertProtocolError("route_guide_geometry_invalid") { client.fetchRoute(SESSION, REQUEST) }
    }

    @Test fun `cancelled relay calls reject late responses and cancel their transport`() {
        val transport = RecordingTransport()
        val client = BackendWalkingRouteClient(transport, RELAY)
        val route = client.fetchRouteCall(SESSION, REQUEST)
        val search = client.searchDestinationsCall(SESSION, "Station", 1, null)
        for (call in listOf(route, search)) {
            transport.relayCancelled = false
            transport.onRelayExecute = call::cancel
            assertThrows(CancellationException::class.java) { call.execute() }
            assertEquals(true, transport.relayCancelled)
        }
    }

    @Test fun `Kakao configuration and upstream errors never blame TMAP or ask for login`() {
        val cases = listOf(
            Triple(503, "kakao_rest_key_missing", NavigationBackendErrorKind.PROVIDER_CONFIGURATION),
            Triple(503, "kakao_rest_api_key_missing", NavigationBackendErrorKind.PROVIDER_CONFIGURATION),
            Triple(401, "kakao_upstream_auth_failed", NavigationBackendErrorKind.PROVIDER_CONFIGURATION),
            Triple(403, "kakao_upstream_auth_failed", NavigationBackendErrorKind.PROVIDER_CONFIGURATION),
            Triple(429, "kakao_rate_limited", NavigationBackendErrorKind.RATE_LIMITED),
            Triple(504, "kakao_timeout", NavigationBackendErrorKind.TIMEOUT),
            Triple(502, "kakao_provider_error", NavigationBackendErrorKind.PROVIDER_UNAVAILABLE),
            Triple(502, "invalid_kakao_response", NavigationBackendErrorKind.INVALID_RESPONSE),
        )
        for ((status, code, kind) in cases) {
            val failure = classifyNavigationBackendFailure(GatewayProxyHttpException(status, "walking_route_failed", code))
            assertEquals(kind, failure.kind)
            assertFalse(failure.isUserSessionAuthentication)
            for (message in listOf(failure.routeUserMessage, failure.kind.destinationSearchUserMessage)) {
                assertFalse(message.contains("TMAP"))
                assertFalse(message.contains("로그인"))
            }
        }
    }

    @Test fun `relay clock hints survive parsing and reach the actual turn cue`() {
        assertClockCues(kakaoOsmRouting = false)
        assertClockCues(kakaoOsmRouting = true)
    }

    private fun assertClockCues(kakaoOsmRouting: Boolean) {
        for ((angle, type, hour) in listOf(Triple(34.0, 18, 1), Triple(62.0, 18, 2), Triple(-62.0, 17, 10))) {
            val transport = RecordingTransport()
            val vertex = RoutePoint(37.0003, 127.0)
            val radians = Math.toRadians(angle)
            val end = RoutePoint(vertex.latitude + cos(radians) * .0003,
                vertex.longitude + sin(radians) * .0003 / cos(Math.toRadians(vertex.latitude)))
            fun point(p: RoutePoint) = JSONObject().put("latitude", p.latitude).put("longitude", p.longitude)
            val points = JSONArray().put(point(REQUEST.origin)).put(point(vertex)).put(point(end))
            val before = haversineMeters(REQUEST.origin.latitude, REQUEST.origin.longitude, vertex.latitude, vertex.longitude).roundToInt()
            val after = haversineMeters(vertex.latitude, vertex.longitude, end.latitude, end.longitude).roundToInt()
            val total = before + after
            val payload = JSONObject(ROUTE_RESPONSE)
                .put("provider", if (kakaoOsmRouting) "osm_osrm" else "kakao_walk")
                .put("summary", JSONObject().put("distance_m", total).put("duration_s", 70))
                .put("polyline", points)
                .put("steps", JSONArray().put(JSONObject().put("index", 0).put("distance_m", total)
                    .put("duration_s", 70).put("points", points)))
                .put("guide_points", JSONArray().put(JSONObject().put("index", 0).put("point", point(vertex))
                    .put("distance_from_start_m", before).put("remaining_distance_m", after)
                    .put("turn_type", type).put("turn_clock_hour", hour)))
            transport.route = payload.toString()
            val client = BackendWalkingRouteClient(transport, RELAY, kakaoOsmRouting)
            val request = REQUEST.copy(destination = end)
            val route = client.fetchRoute(SESSION, request)
            assertTrue(route.guidePoints.first().maneuverOverview(12).orEmpty().contains("${hour}시 방향 회전"))
            val nav = RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = true)).apply { setRoute(route) }
            val cue = nav.update(TrustedLocation(37.00025, 127.0, 2f, 1_000L), 1_000L, false)
            assertTrue(cue.speechCueToken?.isVerifiedTurnApproach == true)
            assertTrue(cue.instruction.orEmpty(), cue.instruction.orEmpty().contains("${hour}시 방향으로 꺾으세요"))
            val guide = payload.getJSONArray("guide_points").getJSONObject(0)
            guide.put("turn_clock_hour", if (hour > 6) 2 else 10)
            transport.route = payload.toString()
            assertProtocolError("route_guide_points_invalid") { client.fetchRoute(SESSION, request) }
        }
    }

    private fun assertProtocolError(reason: String, action: () -> Unit) {
        assertEquals(reason, assertThrows(GatewayResponseProtocolException::class.java) { action() }.reason)
    }

    private class RecordingTransport : WalkingRouteTransport {
        var url = ""
        var body = ""
        var session: GatewayFieldSession? = null
        var route = ROUTE_RESPONSE
        var search = SEARCH_RESPONSE
        var onRelayExecute: () -> Unit = {}
        var relayCancelled = false
        var relayPostExecutions = 0
        var onRelayPostCreated: () -> Unit = {}
        val cancelledRelayLegs = mutableListOf<String>()

        override fun post(url: String, body: String, session: GatewayFieldSession): String {
            this.session = session
            this.url = url
            this.body = body
            return route
        }

        override fun get(url: String, session: GatewayFieldSession): String {
            this.session = session
            this.url = url
            return search
        }

        override fun postKakaoCall(url: String, body: String): CancellableNetworkCall<String> {
            onRelayPostCreated()
            return relayCall("walking") {
                this.url = url
                this.body = body
                route
            }
        }

        override fun getKakaoCall(url: String) = relayCall("search") {
            this.url = url
            search
        }

        private fun relayCall(leg: String, response: () -> String) = CancellableNetworkCall(
            executeBlock = {
                if (leg == "walking") relayPostExecutions++
                onRelayExecute()
                response()
            },
            cancelBlock = {
                relayCancelled = true
                cancelledRelayLegs += leg
            },
        )
    }

    private companion object {
        const val RELAY = "https://walksafe-remote.taild99a98.ts.net:9443"
        val HALL_POI = RoutePoint(36.1458591848598, 128.392785370132, "금오공과대학교 디지털관")

        fun jsonPoint(point: RoutePoint) =
            JSONObject().put("latitude", point.latitude).put("longitude", point.longitude)

        fun relayRoute(provider: String, points: List<RoutePoint>): String {
            val line = JSONArray(points.map(::jsonPoint))
            val distance = points.zipWithNext().sumOf { (from, to) ->
                haversineMeters(from.latitude, from.longitude, to.latitude, to.longitude)
            }.roundToInt()
            return JSONObject(ROUTE_RESPONSE).put("provider", provider)
                .put("summary", JSONObject().put("distance_m", distance).put("duration_s", 90))
                .put("polyline", line)
                .put("steps", JSONArray().put(JSONObject().put("index", 0).put("distance_m", distance)
                    .put("duration_s", 90).put("points", line)))
                .put("guide_points", JSONArray().put(JSONObject().put("index", 0).put("point", jsonPoint(points.last()))
                    .put("distance_from_start_m", distance).put("remaining_distance_m", 0).put("turn_type", 201)))
                .toString()
        }

        val SESSION = GatewayFieldSession.verified(
            gatewayBaseUrl = "https://gateway.example.com",
            actorId = "navigation-tester",
            cookiePair = "walksafe_field_session=v2.test.session.cookie",
            expiresAtEpochMs = Long.MAX_VALUE,
        )
        val REQUEST = WalkingRouteRequest(
            origin = RoutePoint(37.0, 127.0, "private origin"),
            destination = RoutePoint(37.001, 127.0, "private destination"),
        )
        const val ROUTE_RESPONSE = """
            {
              "schema_version":"walksafe.walking_route.v1",
              "provider":"kakao_walk",
              "priority":"ACCESSIBLE",
              "provider_result_code":0,
              "summary":{"distance_m":120,"duration_s":90},
              "polyline":[{"latitude":37.0,"longitude":127.0},{"latitude":37.001,"longitude":127.0}],
              "steps":[{"index":0,"distance_m":120,"duration_s":90,
                "points":[{"latitude":37.0,"longitude":127.0},{"latitude":37.001,"longitude":127.0}]}],
              "guide_points":[{"index":0,"point":{"latitude":37.001,"longitude":127.0},
                "distance_from_start_m":120,"remaining_distance_m":0}]
            }
        """
        const val SEARCH_RESPONSE = """{"schema_version":"walksafe.destination_search.v1","provider":"kakao_local","provider_result_code":0,"query":"Station","results":[]}"""
        const val DIGITAL_HALL_SEARCH = """
            {"schema_version":"walksafe.destination_search.v1","provider":"kakao_local","provider_result_code":0,
             "query":"Station","results":[{"id":"17563291","name":"금오공과대학교 디지털관","result_type":"poi",
             "point":{"latitude":36.1458591848598,"longitude":128.392785370132,"name":"금오공과대학교 디지털관"}}]}
        """
    }
}

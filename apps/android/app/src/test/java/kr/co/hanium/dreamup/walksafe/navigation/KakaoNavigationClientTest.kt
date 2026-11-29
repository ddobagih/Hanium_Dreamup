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
import org.junit.Test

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

        override fun postKakaoCall(url: String, body: String) = relayCall {
            this.url = url
            this.body = body
            route
        }

        override fun getKakaoCall(url: String) = relayCall {
            this.url = url
            search
        }

        private fun relayCall(response: () -> String) = CancellableNetworkCall(
            executeBlock = { onRelayExecute(); response() },
            cancelBlock = { relayCancelled = true },
        )
    }

    private companion object {
        const val RELAY = "https://walksafe-remote.taild99a98.ts.net:9443"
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
    }
}

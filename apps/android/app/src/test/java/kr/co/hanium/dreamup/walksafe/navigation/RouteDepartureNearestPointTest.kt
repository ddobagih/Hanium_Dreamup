package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.FilteredRoutePosition
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteCorridorMatcher
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchQuality
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.hypot

/** A geometric nearest point does not establish a walkable connection. */
class RouteDepartureNearestPointTest {
    @Test fun lateralDepartureDoesNotExposeThePerpendicularNearestPoint() {
        val route = route()
        val here = point(5.0, 30.0)
        val origin = fix(here)
        val position = FilteredRoutePosition(here, 10.0, 1_000L)
        val match = RouteCorridorMatcher().match("nearest", route.polyline, position)
        assertEquals(RouteMatchQuality.LOW, match.quality)
        val selected = RouteAlignmentSelector().apply { reset(origin) }
            .select(route, position, match, 1_000L, 35.0)
        assertEquals(RouteAlignmentReason.DEPARTURE_CONNECTOR, selected.diagnostic.reason)
        assertNull(selected.target)
        assertNull(selected.bearingDegrees)
        assertNull(selected.diagnostic.bearingDegreesTrueNorth)
    }

    @Test fun nearestPointDoesNotAuthorizeDirectionOrMovement() {
        val here = point(5.0, 30.0)
        val navigator = RouteNavigator().apply { setRoute(route(), origin = fix(here)) }
        val update = navigator.update(fix(here).copy(accuracyM = 15f), 1_000L, false,
            filteredPosition = FilteredRoutePosition(here, 10.0, 1_000L),
            facingObservation = RouteFacingObservation(90.0, 0.1, 1_000L))
        assertEquals(RouteAlignmentReason.DEPARTURE_CONNECTOR, update.routeAlignmentDiagnostic?.reason)
        assertEquals("route_join_unverified", update.reason)
        assertEquals(RouteMatchQuality.LOW, navigator.currentRouteMatch()?.quality)
        assertNull(navigator.currentAcceptedRouteMatchFor(1_000L))
        assertNull(navigator.currentBearingDeg())
        assertNull(update.routeAlignmentDiagnostic?.bearingDegreesTrueNorth)
        assertNull(update.facingDiagnostic)
        assertNull(update.speechCueToken)
        assertFalse(navigator.reserveInstruction(update))
        assertEquals(RouteNavigatorUserDecision.REROUTE, update.pendingUserDecision)
        assertFalse(update.arrived)
        assertFalse(update.shouldReroute)
        val text = requireNotNull(update.instruction)
        assertTrue(text, text.contains("안전하게 연결되는 보행로를 확인하지 못했습니다"))
        assertFalse(text, Regex("[0-9]+시 방향|[0-9]+미터|이동하세요|직진하세요|돌아가세요|꺾으세요|맞추세요|걸으세요").containsMatchIn(text))
    }

    @Test fun aPointBeforeTheFirstVertexDoesNotExposeThatVertexAsAConnector() {
        val route = route()
        val here = point(-5.0, 30.0)
        val position = FilteredRoutePosition(here, 10.0, 1_000L)
        val match = RouteCorridorMatcher().match("before-start", route.polyline, position)
        val selected = RouteAlignmentSelector().apply { reset(fix(here)) }
            .select(route, position, match, 1_000L, 35.0)
        assertEquals(RouteAlignmentReason.DEPARTURE_CONNECTOR, selected.diagnostic.reason)
        assertNull(selected.target)
        assertNull(selected.bearingDegrees)
        assertNull(selected.diagnostic.bearingDegreesTrueNorth)
    }

    @Test fun anOpposingNearbyBranchStillPreventsChoosingAConnectorDirection() {
        val route = WalkingRoute("OPPOSING", WalkingRouteSummary(210, 210),
            listOf(point(0.0, 0.0), point(100.0, 0.0), point(100.0, 10.0), point(0.0, 10.0)), emptyList())
        val here = point(5.0, 5.0)
        val position = FilteredRoutePosition(here, 10.0, 1_000L)
        val match = RouteCorridorMatcher().match("opposing", route.polyline, position)
        val selected = RouteAlignmentSelector().apply { reset(fix(here)) }
            .select(route, position, match, 1_000L, 35.0)
        assertEquals(RouteAlignmentReason.BRANCH_AMBIGUOUS, selected.diagnostic.reason)
        assertNull(selected.target)
        assertNull(selected.bearingDegrees)
    }

    @Test fun anUnacceptedFirstLegAnchorCannotOverrideACloserLaterLegOrTheEndpointGuard() {
        // Exercise the actual Matcher's low-confidence result as a Selector input. Navigator's
        // first-update movement-heading replacement is a separate boundary, not claimed here.
        for (lastEast in listOf(0.0, -100.0)) {
            val route = WalkingRoute("LATER", WalkingRouteSummary(320, 320),
                listOf(point(0.0, 0.0), point(100.0, 0.0), point(100.0, 20.0), point(lastEast, 20.0)), emptyList())
            val here = point(5.0, 30.0)
            val position = FilteredRoutePosition(here, 10.0, 1_000L,
                heading = kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteHeadingEstimate(90.0, 8.0))
            val match = RouteCorridorMatcher().match("later", route.polyline, position)
            assertEquals(RouteMatchQuality.LOW, match.quality)
            assertEquals(0, match.segmentIndex)
            assertEquals(30.0, requireNotNull(match.crossTrackDistanceM), 0.001)
            assertEquals(10.0, distance(here, point(5.0, 20.0)), 0.001)
            val selected = RouteAlignmentSelector().apply { reset(fix(here)) }
                .select(route, position, match, 1_000L, 35.0)
            assertNotEquals(RouteAlignmentReason.DEPARTURE_CONNECTOR, selected.diagnostic.reason)
            if (lastEast == 0.0) {
                // The requested rectangle ends only 11.18 m away; retain the existing endpoint guard.
                assertEquals(RouteAlignmentReason.NEAR_ROUTE_END, selected.diagnostic.reason)
                assertNull(selected.target)
                assertNull(selected.bearingDegrees)
            } else {
                assertEquals(RouteAlignmentReason.AGREED_CANDIDATES, selected.diagnostic.reason)
                assertEquals(2, selected.diagnostic.segmentIndex)
                assertEquals(270.0, requireNotNull(selected.bearingDegrees), 0.001)
                val target = requireNotNull(selected.target)
                assertEquals(-10.0, target.longitude * METERS_PER_DEGREE, 0.001)
                assertEquals(20.0, target.latitude * METERS_PER_DEGREE, 0.001)
                assertNotEquals(route.polyline.first(), target)
            }
        }
    }

    private fun route() = WalkingRoute("NEAREST", WalkingRouteSummary(100, 100),
        listOf(point(0.0, 0.0), point(100.0, 0.0)),
        listOf(WalkingRouteGuidePoint(0, point(100.0, 0.0), null, 100, 100, turnType = 13)))
    private fun point(east: Double, north: Double) = RoutePoint(north / METERS_PER_DEGREE, east / METERS_PER_DEGREE)
    private fun fix(point: RoutePoint, at: Long = 1_000L) = TrustedLocation(point.latitude, point.longitude, 10f, at)
    private fun distance(a: RoutePoint, b: RoutePoint) =
        hypot((a.longitude - b.longitude) * METERS_PER_DEGREE, (a.latitude - b.latitude) * METERS_PER_DEGREE)
    companion object { private const val METERS_PER_DEGREE = 111_194.92664455874 }
}

package kr.co.hanium.dreamup.walksafe

import java.util.concurrent.atomic.AtomicBoolean
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.navigation.positioning.FilteredRoutePosition
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteHeadingEstimate
import org.junit.Assert.*
import org.junit.Test

/** Real Main/Navigator presentation; only SDK admission/location observations and clock are supplied. */
class MainActivityInitialJoinPresentationBehaviorTest {
    @Test
    fun freshUnjoinedFixPresentsSafetyPauseAndQualifiedFixRestoresRouteOutput() {
        val f = Fixture()
        assertTrue(f.navigator.isWaitingForInitialRouteJoin())
        assertNull(f.navigator.currentAcceptedRouteMatchFor(1_000L))
        assertEquals(RouteNavigatorUserDecision.REROUTE, f.navigator.pendingUserDecision())
        val actual = f.display()
        assertFalse(actual.outputRunning)
        assertTrue(actual.preparationRunning)
        val reason = "현재 위치에서 경로까지 안전하게 연결되는 보행로를 확인하지 못했습니다. " +
            "안전한 곳에 멈춰서 위치를 다시 확인하거나 새 경로를 요청해 주세요."
        assertEquals(reason, actual.unavailableReasonKo)
        assertNull(actual.availableMessageKo)
        val camera = GuidanceFeatureDisplayInput(true, false, null)
        val presented = DestinationGuidancePresentationPolicy.present(actual, camera, retryAvailable = false)
        assertEquals(DestinationGuidanceDisplayStage.PARTIALLY_AVAILABLE, presented.stage)
        assertEquals("위치·경로: $reason", presented.routeMessageKo)

        f.join()
        assertTrue(f.display().outputRunning)
        assertNull(f.display().unavailableReasonKo)
        assertEquals(DestinationGuidanceDisplayStage.ACTIVE,
            DestinationGuidancePresentationPolicy.present(f.display(), camera, retryAvailable = false).stage)
    }

    @Test
    fun installedRouteWithoutAQualifiedInitialObservationDisplaysPreparation() {
        val f = Fixture(observeOffRoute = false)
        val actual = f.display()
        assertFalse(actual.outputRunning)
        assertTrue(actual.preparationRunning)
        assertNull(actual.availableMessageKo)
        assertNull(f.navigator.pendingDecisionToken())
        assertEquals("현재 위치와 보행 경로의 연결을 확인 중입니다. 안전한 곳에서 기다려 주세요.", actual.unavailableReasonKo)
    }

    @Test
    fun aDifferentCurrentDestinationCannotBorrowTheInstalledRoute() {
        val f = Fixture().apply { join() }
        f.set("currentDestination", point(200.0, -100.0))
        val actual = f.display()
        assertFalse(actual.outputRunning)
        assertFalse(actual.preparationRunning)
        assertNull(actual.availableMessageKo)
    }

    @Test
    fun anActualPendingRouteRequestKeepsRouteOutputBlocked() {
        val f = Fixture().apply { join() }
        val pending = f.field("routeRequestInFlight") as AtomicBoolean
        assertFalse(pending.get())
        pending.set(true)
        val actual = f.display()
        assertFalse(actual.outputRunning)
        assertTrue(actual.preparationRunning)
        assertNull(actual.availableMessageKo)
        pending.set(false)
        assertTrue(f.display().outputRunning)
    }

    @Test
    fun actualPositionPauseBlocksJoinedRouteAndKeepsItsActionableReason() {
        val f = Fixture().apply { join() }
        f.set("positionGuidancePaused", true)
        val actual = f.display()
        assertFalse(actual.outputRunning)
        assertTrue(actual.automaticallyRecheckingLocation)
        assertEquals("현재 위치를 확인하지 못해 방향 안내가 잠시 멈춰 있습니다.", actual.unavailableReasonKo)
        assertNull(actual.availableMessageKo)
        f.set("positionGuidancePaused", false)
        assertTrue(f.display().outputRunning)
    }

    @Test
    fun deniedCollectionOrMissingTrustedLocationCannotEnableJoinedRouteOutput() {
        val f = Fixture().apply { join() }
        for ((collection, trusted) in listOf(false to true, true to false)) {
            val actual = f.display(collection = collection, trusted = trusted)
            assertFalse(actual.outputRunning)
            assertFalse(actual.preparationRunning)
            assertNull(actual.availableMessageKo)
        }
        assertTrue(f.display().outputRunning)
    }

    @Test
    fun aWalkingReferenceDoesNotPresentAnUnjoinedRouteAsReady() {
        val f = Fixture(observeOffRoute = false, provider = KAKAO_WALKING_PROVIDER)
        repeat(8) { f.walkBeside(50.0 + 1.3 * it) }
        val actual = f.display()
        assertFalse(actual.outputRunning)
        assertTrue(actual.preparationRunning)
        assertEquals("현재 보행 방향을 안내하고 있습니다. 경로 연결은 확인 중입니다.", actual.unavailableReasonKo)
        assertTrue(f.navigator.isWaitingForInitialRouteJoin())
        assertTrue(f.display(trusted = false).unavailableReasonKo.orEmpty().contains("정확한 현재 위치"))
    }

    private class Fixture(observeOffRoute: Boolean = true, provider: String = TMAP_WALKING_PROVIDER) {
        val main = MainActivity()
        var now = 1_000L
        val navigator = field("routeNavigator") as RouteNavigator
        private val destination = point(100.0, -100.0)
        private val origin = point(50.0, 22.0).let { TrustedLocation(it.latitude, it.longitude, 1f, 1_000L) }
        init {
            val route = WalkingRoute("TEST", WalkingRouteSummary(200, 200),
                listOf(point(0.0), point(100.0), destination),
                listOf(WalkingRouteGuidePoint(0, point(100.0), null, 100, 100, turnType = 13)), provider = provider)
            navigator.setRoute(route, destination = destination, origin = origin, waitForInitialRouteJoin = true,
                announceStartSummary = false)
            if (observeOffRoute) navigator.update(origin, now, false,
                facingObservation = RouteFacingObservation(90.0, 1.0, now),
                filteredPosition = FilteredRoutePosition(RoutePoint(origin.latitude, origin.longitude), 1.0, now))
            set("isRouteActive", true)
            set("latestTmapOnRoute", false)
            set("currentDestination", destination)
            set("pendingUiDestination", DestinationSearchResult("destination", "목적지", destination, null, null, null, null))
            set("positionGuidancePaused", false)
        }
        fun join() {
            now += 1_000L
            val onRoute = point(50.0)
            navigator.update(TrustedLocation(onRoute.latitude, onRoute.longitude, 1f, now), now, false,
                facingObservation = RouteFacingObservation(90.0, 1.0, now),
                filteredPosition = FilteredRoutePosition(onRoute, 1.0, now, heading = RouteHeadingEstimate(90.0, 8.0)))
            assertNotNull(navigator.currentAcceptedRouteMatchFor(now))
            assertFalse(navigator.isWaitingForInitialRouteJoin())
            set("latestTmapOnRoute", true)
        }
        fun walkBeside(eastM: Double) {
            now += 1_000L
            val here = point(eastM, 22.0)
            navigator.update(TrustedLocation(here.latitude, here.longitude, 3f, now), now, false,
                filteredPosition = FilteredRoutePosition(here, 3.0, now))
        }

        fun display(collection: Boolean = true, trusted: Boolean = true) = main.currentRouteGuidanceDisplayInput(
            runtimeActive = true,
            collectionAllowsWork = { collection },
            trustedLocationAvailable = { trusted },
            locationPermissionReady = { true },
            locationServiceEnabled = { true },
            elapsedRealtimeMs = { now },
        )
        fun field(name: String): Any? = MainActivityControllerTestFixture.field(name).get(main)
        fun set(name: String, value: Any?) = MainActivityControllerTestFixture.field(name).set(main, value)
    }

    companion object {
        private const val METRES_PER_DEGREE = 111_194.92664455874
        private fun point(eastM: Double, northM: Double = 0.0) =
            RoutePoint(northM / METRES_PER_DEGREE, eastM / METRES_PER_DEGREE)
    }
}

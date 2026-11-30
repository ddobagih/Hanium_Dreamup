package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A lateral projection never authorizes a movement command or automatic lateral narration. */
class RouteNavigatorLateralOffsetGuidanceTest {
    @Test
    fun anAcceptedLegFarBesideThePositionKeepsGuidanceSilentWithoutRejectingTheMatch() {
        // A large reported radius lets the matcher accept a leg 12 m or 25 m away; that offset still
        // exceeds both the radius and the 8 m search floor, so the user is beside the leg.
        for ((northM, accuracyM) in listOf(12.0 to 10f, 25.0 to 20f)) {
            for (observation in listOf(facing(1_000, 90.0), facing(1_000, 0.0), facing(1_000, 270.0), null)) {
                val navigator = navigator()
                val raw = fix(northM, accuracyM)
                val update = navigator.update(raw, 1_000, false, facingObservation = observation)
                assertTrue(navigator.currentRouteMatch()?.quality in setOf(RouteMatchQuality.HIGH, RouteMatchQuality.MEDIUM))
                assertEquals(RouteAlignmentReason.CURRENT_SEGMENT, update.routeAlignmentDiagnostic?.reason)
                assertFalse(update.directionOnly)
                assertEquals("guidance_lateral_hold", update.reason)
                assertNull(update.instruction)
                assertNull(update.speechCueToken)
                assertNull(update.pendingUserDecision)
                assertFalse(update.offRoute)
                assertNull(navigator.retryGuidance(1_100, observation)?.instruction)
                assertNull(navigator.currentGuidance(1_100, observation)?.instruction)
                assertNull(navigator.currentInstruction(raw))
            }
        }
    }

    @Test
    fun anOffsetWithinTheReportedRadiusOrSearchFloorKeepsTheRouteCommand() {
        for ((northM, accuracyM) in listOf(0.0 to 5f, 6.0 to 5f, 9.0 to 10f, 18.0 to 20f)) {
            val instruction = requireNotNull(navigator().update(fix(northM, accuracyM), 1_000, false,
                facingObservation = facing(1_000, 90.0)).instruction)
            assertTrue(instruction, instruction.contains("약 12시 방향, 다음 안내 지점까지 경로를 따라 약 150미터입니다. 다음 안내 지점에서 경로 기준으로 3시 방향으로 꺾으세요."))
            assertFalse(instruction.contains("경로 옆으로 떨어져"))
        }
    }

    @Test
    fun onRouteMovementResumesAfterALateralHold() {
        val navigator = navigator()
        assertNull(navigator.update(fix(12.0, 10f), 1_000, false, facingObservation = facing(1_000, 90.0)).instruction)
        val newFix = fix(9.0, 10f).copy(elapsedRealtimeMs = 2_000)
        val recovered = navigator.update(newFix, 2_000, false, facingObservation = facing(2_000, 90.0))
        assertTrue(requireNotNull(recovered.instruction).contains("3시 방향으로 꺾으세요."))
    }

    private fun navigator() = RouteNavigator().apply {
        setRoute(WalkingRoute("TEST", WalkingRouteSummary(400, 400),
            listOf(point(0.0), point(400.0)),
            listOf(WalkingRouteGuidePoint(0, point(200.0), "안내", 200, 200, turnType = 13))))
    }
    private fun point(eastM: Double, northM: Double = 0.0) =
        RoutePoint(northM / 111_194.92664455874, eastM / 111_194.92664455874)
    private fun fix(northM: Double, accuracyM: Float) =
        point(50.0, northM).let { TrustedLocation(it.latitude, it.longitude, accuracyM, 1_000) }
    private fun facing(nowMs: Long, degrees: Double) = RouteFacingObservation(degrees, 5.0, nowMs)
}

package kr.co.hanium.dreamup.walksafe.navigation

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.network.GatewayFieldSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KakaoRelayDeviceTest {
    @Test(timeout = 35_000L)
    fun publicKakaoSearchAndRoutePassAndroidTransportAndRouteValidation() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("allowLiveKakaoRelay") == "true")
        assertTrue(BuildConfig.DEBUG)
        assertEquals("https://walksafe-remote.taild99a98.ts.net:9443", BuildConfig.KAKAO_NAVIGATION_ORIGIN)
        val client = BackendWalkingRouteClient(kakaoNavigationOrigin = BuildConfig.KAKAO_NAVIGATION_ORIGIN)
        // The Kakao transport never sends this session. Use public sample coordinates only.
        val session = GatewayFieldSession.verified(
            gatewayBaseUrl = "https://gateway.example.com",
            actorId = "kakao-relay-probe",
            cookiePair = "walksafe_field_session=v2.test.session.cookie",
            expiresAtEpochMs = Long.MAX_VALUE,
        )
        val origin = RoutePoint(37.394776627382875, 127.11119669891646)
        val destination = RoutePoint(37.4199323570413, 127.12629039752096)
        val search = client.searchDestinations(session, "판교역", 3, origin)
        assertEquals("kakao_local", search.provider)
        assertTrue(search.results.any { it.name.contains("판교역") })
        val route = client.fetchRoute(session, WalkingRouteRequest(origin, destination))
        assertEquals(KAKAO_WALKING_PROVIDER, route.provider)
        assertEquals("ACCESSIBLE", route.priority)
        val turns = route.guidePoints.count { it.turnType in setOf(12, 13, 14) }
        assertTrue("Expected a mapped turn in the public sample route", turns > 0)
        assertTrue(
            "The relay must not translate geometry into a facilities classification",
            route.guidePoints.none { it.facilityType != null || isFacilityTurnType(it.turnType) } &&
                route.steps.none { it.facilityType != null || isFacilityTurnType(it.turnType) },
        )
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("stream", "KAKAO_LIVE_ANDROID places=${search.results.size} steps=${route.steps.size} mapped_turns=$turns\n")
        })
    }

    private fun isFacilityTurnType(turnType: Int?): Boolean = turnType != null && turnType in 211..218
}

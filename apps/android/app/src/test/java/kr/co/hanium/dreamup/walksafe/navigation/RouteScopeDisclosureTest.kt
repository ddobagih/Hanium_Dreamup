package kr.co.hanium.dreamup.walksafe.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** S07-12 (FP-022-DETAIL-03 interim): stairs avoided; other accessibility information not confirmed. */
class RouteScopeDisclosureTest {
    @Test fun stairAvoidRouteStatesItsScopeWithoutASafetyClaim() {
        val disclosure = requireNotNull(routeScopeDisclosureKo("STAIR_AVOID"))
        assertEquals("계단을 피하는 경로입니다. 보도 상태나 공사 같은 다른 접근성 정보는 확인되지 않았습니다.", disclosure)
        listOf("안전", "적합", "보장", "확인했습니다").forEach { claim -> assertFalse(claim, disclosure.contains(claim)) }
        assertNull(routeScopeDisclosureKo("RECOMMEND"))
    }

    @Test fun kakaoTestDisclosesUnconfirmedStairAndCrosswalkMetadata() {
        assertEquals(
            "카카오 보행 경로 테스트 안내입니다. 계단 유무와 횡단보도 상태는 확인되지 않았습니다.",
            routeScopeDisclosureKo(KAKAO_ACCESSIBLE_PRIORITY, KAKAO_WALKING_PROVIDER),
        )
        assertNull(routeScopeDisclosureKo("STAIR_AVOID", KAKAO_WALKING_PROVIDER))
        assertNull(routeScopeDisclosureKo(KAKAO_ACCESSIBLE_PRIORITY))
    }

    @Test fun routeStartSpeechOmitsTheOptionalRouteScope() {
        assertEquals("테스트 편의점까지 안내를 시작합니다.", routeStartAnnouncementKo("테스트 편의점"))
    }

    @Test fun unknownNameUsesDestination() {
        assertEquals("목적지까지 안내를 시작합니다.", routeStartAnnouncementKo("  "))
    }

}

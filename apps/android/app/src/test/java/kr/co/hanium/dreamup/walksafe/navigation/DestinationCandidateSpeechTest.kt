package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.MainActivityRefactorSource

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Candidate pages read compact rows without losing search-origin-aware distance rounding. */
class DestinationCandidateSpeechTest {
    private val origin = DestinationSearchOrigin(RoutePoint(37.5, 127.0), accuracyM = 10f)
    private val coarseOrigin = DestinationSearchOrigin(RoutePoint(37.5, 127.0), accuracyM = 80f)

    @Test fun distanceIsRoundedToThePolicyApproximation() {
        assertEquals("약 10미터 이내", approximateDestinationDistanceKo(7))
        assertEquals("약 40미터", approximateDestinationDistanceKo(36))
        assertEquals("약 150미터", approximateDestinationDistanceKo(149))
        assertEquals("약 300미터", approximateDestinationDistanceKo(320))
        assertEquals("약 1킬로미터", approximateDestinationDistanceKo(990))
        assertEquals("약 1.2킬로미터", approximateDestinationDistanceKo(1_234))
        assertEquals("약 12킬로미터", approximateDestinationDistanceKo(11_960))
        assertEquals("거리 미상", approximateDestinationDistanceKo(null))
        assertEquals("거리 미상", approximateDestinationDistanceKo(-1))
        assertFalse(approximateDestinationDistanceKo(Int.MAX_VALUE).contains("-"))
    }

    @Test fun aCoarseOriginWidensTheStepAndIsAnnounced() {
        assertEquals("약 100미터", approximateDestinationDistanceKo(149, originAccuracyM = 80f))
        assertEquals("약 100미터 이내", approximateDestinationDistanceKo(30, originAccuracyM = 80f))
        assertEquals("약 150미터", approximateDestinationDistanceKo(149, originAccuracyM = 50f))
        assertEquals("현재 위치 오차가 커서 거리는 대략입니다.", destinationOriginUncertaintyNoticeKo(coarseOrigin))
        assertNull(destinationOriginUncertaintyNoticeKo(origin))
        assertNull(destinationOriginUncertaintyNoticeKo(null))
    }

    @Test fun pageReadsOnlyNumberNameAndRoundedDistance() {
        val results = listOf(
            candidate("1", "서울역", category = "교통편의>기차역", road = "서울 중구 한강대로 405", north = 320.0, distanceM = 320),
            candidate("2", "남대문시장", category = "시장", road = "서울 중구 남대문시장4길 21", north = -610.0, distanceM = 612),
            candidate("3", "숭례문", category = null, road = "서울 중구 세종대로 40", north = 5.0, distanceM = 5),
        )
        val parts = DestinationSearchVoiceState("서울", results, origin = origin).voicePromptParts()
        assertEquals(
            listOf("1번 서울역, 약 300미터", "2번 남대문시장, 약 600미터", "3번 숭례문, 약 10미터 이내"),
            parts,
        )
    }

    @Test fun coarseOriginKeepsWiderRoundingWithoutAddingAnUtterance() {
        val results = listOf(
            candidate("1", "도서관", category = "도서관", road = null, north = 149.0, distanceM = 149),
            candidate("2", "공원", category = "공원", road = null, north = 420.0, distanceM = 420),
        )
        val parts = DestinationSearchVoiceState("도서관", results, origin = coarseOrigin).voicePromptParts()
        assertEquals(listOf("1번 도서관, 약 100미터", "2번 공원, 약 400미터"), parts)
    }

    @Test fun kindLabelUsesTheLastProviderLevelAndSkipsLongValues() {
        assertEquals("한식", destinationCategoryLabelKo("음식점 > 한식"))
        assertEquals("카페", destinationCategoryLabelKo(" 카페 "))
        assertNull(destinationCategoryLabelKo(null))
        assertNull(destinationCategoryLabelKo(" > "))
        assertNull(destinationCategoryLabelKo("가".repeat(21)))
    }

    @Test fun theSearchControllerKeepsTheAcceptedFixAccuracy() {
        var now = 1_000L
        val lease = DestinationSearchLocationLease("actor", 1L)
        val controller = DestinationSearchLocationController(
            source = { callback ->
                callback(DestinationSearchLocationFix(37.5, 127.0, accuracyM = 64f, elapsedRealtimeMs = now))
                ({})
            },
            nowElapsedRealtimeMs = { now },
        )
        controller.acquire(lease, stillAllowed = { true }) { }
        // w25 S06-31 (06.txt:233 "검색 기준 위치의 시각·정확도를 보존"): the fix time is kept with the accuracy.
        assertEquals(
            DestinationSearchOrigin(RoutePoint(37.5, 127.0), 64f, observedAtElapsedRealtimeMs = 1_000L),
            controller.searchOriginOrNull(lease),
        )
        now += DestinationSearchLocationPolicy.MAX_AGE_MS + 1
        assertNull(controller.searchOriginOrNull(lease))
    }

    @Test fun mainActivityCarriesTheOriginWithTheList() {
        val source = File("src/main/java/kr/co/hanium/dreamup/walksafe/MainActivity.kt").readText()
        val search = MainActivityRefactorSource.function(source, "private fun performDestinationSearch(reset: Boolean)")
        assertTrue(search.contains("searchOriginOrNull(lease)"))
        assertTrue(search.contains("if (resetSearch) destinationSearchOrigin = searchOrigin"))
        assertTrue(search.contains("origin = destinationSearchOrigin,"))
        val dialog = File("src/main/java/kr/co/hanium/dreamup/walksafe/voice/interaction/DestinationVoiceDialogController.kt").readText()
        val shown = MainActivityRefactorSource.member(dialog, "voiceStateForShownDestinationResultsOrNull")
        assertTrue(shown.contains("origin = search().state.origin,"))
        val workflow = File("src/main/java/kr/co/hanium/dreamup/walksafe/ui/workflow/NativeWorkflowController.kt").readText()
        val clear = MainActivityRefactorSource.member(workflow, "clearNativeDestinationSearchState")
        assertTrue(clear.contains("destinations.cancelSearchRequestsAndResetEntry()"))
        val destinations = MainActivityRefactorSource.composition(source, "nativeWorkflowController")
        assertTrue(destinations.contains("this@MainActivity.destinationSearchController.resetForSearchEntry()"))
        assertTrue(MainActivityRefactorSource.member(MainActivityRefactorSource.destination, "resetForSearchEntry").contains("destinationSearchOrigin = null"))
    }

    private fun candidate(
        id: String,
        name: String,
        category: String?,
        road: String?,
        north: Double,
        distanceM: Int,
    ) = DestinationSearchResult(
        id = id,
        name = name,
        point = RoutePoint(37.5 + north / 111_320.0, 127.0),
        address = null,
        roadAddress = road,
        category = category,
        distanceM = distanceM,
    )
}

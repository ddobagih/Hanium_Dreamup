package kr.co.hanium.dreamup.walksafe.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Long spoken names keep the branch word when it fits. */
class DestinationVoiceLabelDistinguishingPartsTest {
    @Test
    fun longCandidateNamesStayDistinguishableByBranch() {
        val base = "스타벅스 리저브 강남대로 사거리 교보타워 건너편 대형 복합 쇼핑몰 매장"
        val (first, second) = parts(candidate("1", "$base 역삼점"), candidate("2", "$base 선릉점"))
        assertTrue(first, first.contains("… 역삼점"))
        assertTrue(second, second.contains("… 선릉점"))
        assertNotEquals(nameLabel(first), nameLabel(second))
        assertTrue(nameLabel(first).length <= 40)
    }

    @Test
    fun shortNamesAreUnchanged() {
        assertEquals(listOf("1번 스타벅스 역삼점, 약 100미터"), parts(candidate("1", "스타벅스 역삼점")))
    }

    @Test
    fun branchPreservationNeverSplitsAnEmojiOrCombiningMark() {
        val name = "가".repeat(30) + "\uD83D\uDE00" + "a".repeat(5) + "e\u0301" + " 역삼점"
        val text = parts(candidate("1", name)).single()
        assertTrue(text, text.contains("… 역삼점"))
        assertFalse(text.indices.any { i ->
            val c = text[i]
            (c.isHighSurrogate() && (i + 1 >= text.length || !text[i + 1].isLowSurrogate())) ||
                (c.isLowSurrogate() && (i == 0 || !text[i - 1].isHighSurrogate()))
        })
        assertFalse(text.contains("e…"))
    }

    @Test
    fun overlongBranchWordFallsBackToThePrefixRule() {
        val name = "짧은 " + "지".repeat(30) + "점"
        val text = parts(candidate("1", name + " 끝말이아주아주아주아주아주아주아주긴지점명")).single()
        assertEquals(40, nameLabel(text).length)
        assertTrue(nameLabel(text).endsWith("…"))
    }

    private fun candidate(id: String, name: String) =
        DestinationSearchResult(id, name, RoutePoint(37.0, 127.0), null, null, null, 120)

    private fun parts(vararg results: DestinationSearchResult): List<String> =
        DestinationSearchVoiceState("카페", results.toList()).voicePromptParts()

    private fun nameLabel(text: String): String = text.substringAfter("번 ").substringBefore(", ")
}

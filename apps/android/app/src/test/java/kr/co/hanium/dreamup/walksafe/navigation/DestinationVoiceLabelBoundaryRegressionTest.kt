package kr.co.hanium.dreamup.walksafe.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DestinationVoiceLabelBoundaryRegressionTest {
    @Test
    fun longNamesAreNeverCutInsideASurrogatePairOrCombiningSequence() {
        for (name in listOf(
            "가".repeat(38) + "\uD83D\uDE00" + "끝", // emoji straddles the 40-char cut
            "a".repeat(38) + "e\u0301" + "끝", // combining acute straddles the cut
        )) {
            val prompt = prompt(name)
            assertFalse(name, prompt.indices.any { i ->
                val c = prompt[i]
                (c.isHighSurrogate() && (i + 1 >= prompt.length || !prompt[i + 1].isLowSurrogate())) ||
                    (c.isLowSurrogate() && (i == 0 || !prompt[i - 1].isHighSurrogate()))
            })
            assertFalse(name, prompt.contains("e…"))
            assertTrue(name, prompt.contains("…"))
        }
    }

    @Test
    fun plainNamesKeepTheirExistingLengthLimit() {
        assertTrue(prompt("가".repeat(45)).startsWith("1번 " + "가".repeat(39) + "…, "))
        assertTrue(prompt("가".repeat(40)).startsWith("1번 " + "가".repeat(40) + ", "))
    }

    private fun prompt(name: String): String = DestinationSearchVoiceState(
        "카페",
        listOf(DestinationSearchResult("1", name, RoutePoint(37.0, 127.0), null, null, null, 120)),
    ).voicePrompt()
}

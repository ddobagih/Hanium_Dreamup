package kr.co.hanium.dreamup.walksafe.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DestinationCandidateRepeatDistanceBasisTest {
    @Test
    fun repeatKeepsNumbersOrderAndDistances() {
        val state = state()
        val first = state.voicePromptParts()
        state.completeVoicePrompt(state.beginVoicePrompt())
        val repeat = state.onCommand(DestinationSearchVoiceCommand.RepeatPage)
        assertTrue(repeat.accepted)
        assertSame(state, repeat.state)
        repeat.state.beginVoicePrompt()
        assertEquals(listOf("1번 가게, 약 100미터", "2번 나게, 약 80미터"), first)
        assertEquals(first, repeat.state.voicePromptParts())
    }

    private fun state() = DestinationSearchVoiceState(
        "카페",
        listOf(
            DestinationSearchResult("1", "가게", RoutePoint(37.0, 127.0), "서울 중구 세종대로 1", null, null, 120),
            DestinationSearchResult("2", "나게", RoutePoint(37.0, 127.0), "서울 중구 세종대로 2", null, null, 80),
        ),
    )
}

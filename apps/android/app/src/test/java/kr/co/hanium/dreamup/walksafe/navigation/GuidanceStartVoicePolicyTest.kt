package kr.co.hanium.dreamup.walksafe.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuidanceStartVoicePolicyTest {
    @Test fun outOfRangeConfidenceCannotConfirmAnyChoice() {
        for (score in listOf(1.0001f, 2f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            for (phrase in listOf("시작", "취소", "다시 듣기")) {
                assertNull(GuidanceStartVoicePolicy.parse(listOf(phrase), score, platform = false, extraAlternatives = false, gateway = true))
                assertNull(GuidanceStartVoicePolicy.parse(listOf(phrase), score, platform = true, extraAlternatives = false))
            }
        }
    }
    @Test fun explicitStartAndCancel() {
        assertEquals(GuidanceStartVoicePolicy.Choice.START,
            GuidanceStartVoicePolicy.parse(listOf("시작"), 0.9f, false, false))
        assertEquals(GuidanceStartVoicePolicy.Choice.CANCEL,
            GuidanceStartVoicePolicy.parse(listOf("시작하지 마"), 0.9f, false, false))
    }
    @Test fun exactGatewayStartAndCancelUseCandidateNumberConfidenceRule() {
        for (score in listOf(0f, 0.2f, 0.549f)) {
            assertEquals(GuidanceStartVoicePolicy.Choice.START,
                GuidanceStartVoicePolicy.parse(listOf("시작"), score, platform = false, extraAlternatives = false, gateway = true))
            assertEquals(GuidanceStartVoicePolicy.Choice.CANCEL,
                GuidanceStartVoicePolicy.parse(listOf("취소"), score, platform = false, extraAlternatives = false, gateway = true))
        }
    }
    @Test fun gatewayExceptionDoesNotAcceptAmbiguousOrUnrelatedReplies() {
        for (phrases in listOf(listOf("시작", "취소"), listOf("시작", "안내 시작"), listOf("다시 듣기"), listOf("시작하지 말고 기다려"))) {
            assertNull(GuidanceStartVoicePolicy.parse(phrases, 0.2f, platform = false, extraAlternatives = false, gateway = true))
        }
        assertNull(GuidanceStartVoicePolicy.parse(listOf("시작"), 0.2f, platform = false, extraAlternatives = true, gateway = true))
    }
    @Test fun zeroPlatformConfidenceNeedsUnambiguousExplicitChoice() {
        assertEquals(GuidanceStartVoicePolicy.Choice.START,
            GuidanceStartVoicePolicy.parse(listOf("길안내 시작", "길 안내 시작"), 0f, true, false))
        assertNull(GuidanceStartVoicePolicy.parse(listOf("시작", "취소"), 0f, true, false))
        assertNull(GuidanceStartVoicePolicy.parse(listOf("시작"), 0f, true, true))
        assertNull(GuidanceStartVoicePolicy.parse(listOf("시작"), 0f, false, false))
    }
    @Test fun unrelatedOrUncertainSpeechCannotStart() {
        for (phrase in listOf("네", "서울역", "시작하지 말고 기다려", "다음")) {
            assertNull(GuidanceStartVoicePolicy.parse(listOf(phrase), 1f, true, false))
        }
        assertNull(GuidanceStartVoicePolicy.parse(listOf("시작"), 0.2f, true, false))
        assertNull(GuidanceStartVoicePolicy.parse(emptyList(), null, true, false))
    }
}

package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import org.junit.Assert.*
import org.junit.Test

class WalkSafeFeedbackPendingRefreshTest {
    @Test
    fun unstartedStopDoesNotBlockTheCurrentWarningUntilItsOldLeaseExpires() {
        val policy = WalkSafeFeedbackPolicy()
        val stop = requireNotNull(policy.evaluate(candidate(MessageLevel.STOP, 1_000L), true, 1_000L))

        val warning = requireNotNull(policy.evaluate(candidate(MessageLevel.WARNING, 1_100L), true, 1_100L))

        assertEquals(MessageLevel.WARNING, warning.level)
        assertEquals(1_900L, warning.validUntilMs)
        assertFalse(policy.claimFeedbackDelivery(stop, 1_000L, 1_100L))
        assertTrue(policy.claimFeedbackDelivery(warning, 1_100L, 1_100L))
        assertTrue(policy.confirmFeedbackDelivery(warning, 1_100L, 1_200L))
    }

    @Test
    fun everyUnstartedDowngradeUsesTheCurrentEligibleLevel() {
        val levels = listOf(MessageLevel.STOP, MessageLevel.WARNING, MessageLevel.CAUTION, MessageLevel.INFO)
        for ((index, previous) in levels.withIndex()) {
            for (current in levels.drop(index + 1)) {
                val policy = WalkSafeFeedbackPolicy()
                val old = requireNotNull(policy.evaluate(candidate(previous, 1_000L), true, 1_000L))

                val refreshed = requireNotNull(policy.evaluate(candidate(current, 1_100L), true, 1_100L)) {
                    "$previous -> $current"
                }

                assertEquals(current, refreshed.level)
                assertFalse(policy.claimFeedbackDelivery(old, 1_000L, 1_100L))
                assertTrue(policy.claimFeedbackDelivery(refreshed, 1_100L, 1_100L))
            }
        }
    }

    @Test
    fun delayedCallbacksForTheRetiredReservationCannotConsumeItsReplacement() {
        val policy = WalkSafeFeedbackPolicy()
        val old = requireNotNull(policy.evaluate(candidate(MessageLevel.STOP, 1_000L), true, 1_000L))
        val current = requireNotNull(policy.evaluate(candidate(MessageLevel.WARNING, 1_100L), true, 1_100L))

        policy.rejectUndeliveredFeedback(old, 1_000L)

        assertFalse(policy.confirmFeedbackDelivery(old, 1_000L, 1_200L))
        assertTrue(policy.claimFeedbackDelivery(current, 1_100L, 1_200L))
        assertTrue(policy.confirmFeedbackDelivery(current, 1_100L, 1_300L))
    }

    @Test
    fun replacementWithinTheSameMillisecondStillRequiresItsOwnIssuedOwner() {
        val policy = WalkSafeFeedbackPolicy()
        val old = requireNotNull(policy.evaluate(candidate(MessageLevel.STOP, 1_000L), true, 1_000L))
        val current = requireNotNull(policy.evaluate(candidate(MessageLevel.WARNING, 1_000L), true, 1_000L))

        policy.rejectUndeliveredFeedback(old, 1_000L)

        assertFalse(policy.claimFeedbackDelivery(old, 1_000L, 1_000L))
        assertFalse(policy.confirmFeedbackDelivery(old, 1_000L, 1_000L))
        assertTrue(policy.claimFeedbackDelivery(current, 1_000L, 1_000L))
        assertTrue(policy.confirmFeedbackDelivery(current, 1_000L, 1_100L))
    }

    @Test
    fun cancellingAnUnstartedEscalationRestoresThePreviouslyDeliveredWarningCooldown() {
        val policy = WalkSafeFeedbackPolicy()
        val delivered = requireNotNull(policy.evaluate(candidate(MessageLevel.WARNING, 1_000L), true, 1_000L))
        assertTrue(policy.claimFeedbackDelivery(delivered, 1_000L, 1_000L))
        assertTrue(policy.confirmFeedbackDelivery(delivered, 1_000L, 1_000L))
        val stop = requireNotNull(policy.evaluate(candidate(MessageLevel.STOP, 1_100L), true, 1_100L))

        assertNull(policy.evaluate(candidate(MessageLevel.WARNING, 1_200L), true, 1_200L))
        assertFalse(policy.claimFeedbackDelivery(stop, 1_100L, 1_200L))
        assertNull(policy.evaluate(candidate(MessageLevel.WARNING, 3_499L), true, 3_499L))
        assertNotNull(policy.evaluate(candidate(MessageLevel.WARNING, 3_500L), true, 3_500L))
    }

    @Test
    fun aClaimedStopKeepsItsCompletionWhenTheLevelDrops() {
        val policy = WalkSafeFeedbackPolicy()
        val stop = requireNotNull(policy.evaluate(candidate(MessageLevel.STOP, 1_000L), true, 1_000L))
        assertTrue(policy.claimFeedbackDelivery(stop, 1_000L, 1_000L))

        assertNull(policy.evaluate(candidate(MessageLevel.WARNING, 1_100L), true, 1_100L))

        assertTrue(policy.hasClaimedFeedbackDelivery(stop))
        assertTrue(policy.confirmFeedbackDelivery(stop, 1_000L, 1_200L))
    }

    @Test
    fun sameLevelFramesDoNotContinuouslyRevokeAnUnstartedDelivery() {
        val policy = WalkSafeFeedbackPolicy()
        val stop = requireNotNull(policy.evaluate(candidate(MessageLevel.STOP, 1_000L), true, 1_000L))

        assertNull(policy.evaluate(candidate(MessageLevel.STOP, 1_100L).copy(message = "갱신된 거리 안내"), true, 1_100L))

        assertTrue(policy.claimFeedbackDelivery(stop, 1_000L, 1_100L))
    }

    private fun candidate(level: MessageLevel, nowMs: Long) = FeedbackCandidate(
        trackId = "person-1",
        message = "현재 안내: ${level.name}",
        level = level,
        source = DepthSource.ARCORE_RAW_DEPTH,
        confidence = .90f,
        timestampMs = nowMs,
        trackAgeFrames = 3,
        trackStableMs = 700L,
        stale = false,
        validUntilMs = nowMs + 800L,
        observedAtElapsedRealtimeMs = nowMs,
        observationMaxAgeMs = 800L,
    )
}

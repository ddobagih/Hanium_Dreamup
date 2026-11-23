package kr.co.hanium.dreamup.walksafe.depth

import org.junit.Assert.*
import org.junit.Test

class MessageHistoryReviewTest {
    private fun metric(distance: Float, confidence: Float = .9f, key: String = "same") =
        MetricDepthDecision("car", DepthSource.ARCORE_RAW_DEPTH, distance, Trend.STABLE, confidence, key)
    @Test fun awareHistoryCannotExpandTheEntryDistanceAndCreateAStop() {
        val policy = MessagePolicy().forFeedbackQueue()
        assertEquals(MessageLevel.AWARE, policy.evaluate(metric(10f).copy(trend = Trend.APPROACHING,
            timeToCollisionMs = 15_000L), 1_000L).userFacing.messageLevel)
        assertEquals(MessageLevel.NONE, policy.evaluate(metric(2.6f), 1_100L).userFacing.messageLevel)
    }
    @Test fun heldWarningCannotBecomeNewStopOutsideTheStopEntryDistance() {
        val policy = MessagePolicy().forFeedbackQueue()
        assertEquals(MessageLevel.WARNING, policy.evaluate(metric(2.4f, .6f), 1_000L).userFacing.messageLevel)
        assertEquals(MessageLevel.WARNING, policy.evaluate(metric(2.6f), 1_100L).userFacing.messageLevel)
    }
    @Test fun actualStopStillHasItsOwnReleaseHysteresis() {
        val policy = MessagePolicy().forFeedbackQueue()
        assertEquals(MessageLevel.STOP, policy.evaluate(metric(2.4f), 1_000L).userFacing.messageLevel)
        assertEquals(MessageLevel.STOP, policy.evaluate(metric(2.6f), 1_100L).userFacing.messageLevel)
    }
    @Test fun expiredTrackHistoryCannotEscalateANewObservationAndMemoryIsBounded() {
        val policy = MessagePolicy().forFeedbackQueue()
        repeat(2_000) { policy.evaluate(metric(1f, key = "track-$it"), 1_000L + it) }
        for (name in listOf("lastObservedAtByKey", "activeObstacleLevelByKey", "lastEmitAtByKey")) {
            val field = MessagePolicy::class.java.getDeclaredField(name).also { it.isAccessible = true }
            assertTrue(name, (field.get(policy) as Map<*, *>).size <= 512)
        }
        assertEquals(MessageLevel.NONE, policy.evaluate(metric(2.6f, key = "track-1999"), 100_000L).userFacing.messageLevel)
    }
}

package kr.co.hanium.dreamup.walksafe.depth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawPairClockSequenceTest {
    @Test fun keepsRecentPairsBeforeTheFirstClockMismatchAndStopsAfterABoundedWindow() {
        val sequence = RawPairClockSequence()
        val log = mutableListOf<String>()
        for (i in 1L..36L) {
            val timestamp = i * 100L
            assertTrue(sequence.begin(timestamp, timestamp - 5L))
            // A size-only rejection must not trigger the clock window.
            val confidenceTimestamp = if (i == 13L) timestamp - 40L else timestamp
            sequence.compared(timestamp, confidenceTimestamp, 2, 2, if (i == 10L) 3 else 2, 2,
                matches = i != 10L && i != 13L)
            assertEquals(i == 36L, sequence.end())
            if (i == 12L) {
                assertFalse(sequence.begin(timestamp, timestamp - 5L))
                sequence.logSealed(log::add)
                assertTrue(log.isEmpty())
            }
        }
        assertFalse(sequence.begin(3_700L, 3_695L))
        sequence.logSealed(log::add)
        assertTrue(log.first().contains("matched=34 rejected=2"))
        assertTrue(log.first().contains("skipped_frame=1 trigger=13 before=8 after=24"))
        assertEquals((5L..36L).toList(), log.drop(1).map { it.substringAfter("ordinal=").substringBefore(' ').toLong() })
        assertTrue(log[1 + 13 - 5].contains("pair_delta_ns=-40"))
    }
}

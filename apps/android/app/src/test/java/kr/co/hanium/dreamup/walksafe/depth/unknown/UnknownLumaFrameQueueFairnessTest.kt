package kr.co.hanium.dreamup.walksafe.depth.unknown

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.RejectedExecutionException

class UnknownLumaFrameQueueFairnessTest {
    @Test fun sustainedLumaLetsQueuedNamedWorkRunBeforeTheProducerStops() {
        val queue = UnknownLumaFrameQueue<Int>(32)
        val lane = ArrayDeque<() -> Unit>()
        val delivered = mutableListOf<Int>()
        val namedAt = mutableListOf<Int>()
        val limit = 64 // Stop even on the old monopolizing implementation.
        lateinit var offer: (Int) -> Unit
        offer = { value ->
            assertTrue(queue.enqueue(value, lane::addLast, { frame ->
                delivered += frame
                if (frame + 1 < limit) offer(frame + 1)
            }, { fail("No eviction of the sustained stream's next packet") }))
            assertTrue(queue.pendingCount <= 1)
        }
        offer(0)
        lane.addLast {
            namedAt += delivered.size
            lane.addLast { namedAt += delivered.size }
        }
        var maxLaneSize = lane.size
        while (lane.isNotEmpty()) {
            lane.removeFirst()()
            maxLaneSize = maxOf(maxLaneSize, lane.size)
        }
        assertEquals((0 until limit).toList(), delivered)
        assertEquals(2, maxLaneSize)
        assertEquals("Named jobs behind SAM must run while luma is still arriving", listOf(1, 2), namedAt)
        assertEquals(0, queue.pendingCount)
        offer(limit)
        assertEquals(1, lane.size)
        lane.removeFirst()()
        assertEquals(limit, delivered.last())
    }

    @Test fun cancellationOfPendingContinuationDiscardsEachRemainingPacketExactlyOnce() {
        val queue = UnknownLumaFrameQueue<Int>(2)
        val lane = ArrayDeque<() -> Unit>()
        val delivered = mutableListOf<Int>()
        val discarded = mutableListOf<Int>()
        repeat(3) { assertTrue(queue.enqueue(it, lane::addLast, delivered::add, discarded::add)) }
        assertEquals(1, lane.size)
        lane.removeFirst()()
        assertEquals(1, lane.size)
        queue.invalidate(discarded::add)
        lane.removeFirst()()
        assertEquals(listOf(1), delivered)
        assertEquals(listOf(0, 2), discarded)
        assertEquals(0, queue.pendingCount)
        assertFalse(queue.isAccepting)
    }

    @Test fun teardownAfterContinuationDecisionDoesNotEscapeTheWorker() {
        val queue = UnknownLumaFrameQueue<Int>(3)
        val lane = java.util.concurrent.Executors.newSingleThreadExecutor()
        val delivered = mutableListOf<Int>()
        val discarded = mutableListOf<Int>()
        lateinit var worker: () -> Unit
        var submissions = 0
        val schedule: (() -> Unit) -> Unit = { task ->
            if (++submissions == 1) worker = task else {
                // We are inside the repost, after drainOne observed pending work.
                assertEquals(2, queue.pendingCount)
                queue.invalidate(discarded::add)
                lane.shutdown()
                lane.execute(task)
            }
        }
        try {
            repeat(3) { assertTrue(queue.enqueue(it, schedule, delivered::add, discarded::add)) }
            worker()
            queue.invalidate(discarded::add)
            assertEquals(2, submissions)
            assertEquals(listOf(0), delivered)
            assertEquals(listOf(1, 2), discarded)
            assertEquals(0, queue.pendingCount)
            assertFalse(queue.isAccepting)
            assertFalse(queue.enqueue(3, schedule, delivered::add, discarded::add))
            assertEquals(2, submissions)
        } finally {
            lane.shutdown()
        }
    }

    @Test fun rejectedContinuationDiscardsPendingOwnershipWithoutEscaping() {
        val queue = UnknownLumaFrameQueue<Int>(3)
        val lane = ArrayDeque<() -> Unit>()
        val delivered = mutableListOf<Int>()
        val discarded = mutableListOf<Int>()
        val schedule: (() -> Unit) -> Unit = {
            if (delivered.isEmpty()) lane.addLast(it) else throw RejectedExecutionException("test lane shutdown")
        }
        repeat(3) { assertTrue(queue.enqueue(it, schedule, delivered::add, discarded::add)) }
        lane.removeFirst()()
        queue.invalidate(discarded::add)
        assertEquals(listOf(0), delivered)
        assertEquals(listOf(1, 2), discarded)
        assertEquals(0, queue.pendingCount)
        assertFalse(queue.isAccepting)
        assertTrue(lane.isEmpty())
    }

    @Test fun initialSubmissionRejectionStillReachesTheProducer() {
        val queue = UnknownLumaFrameQueue<Int>(2)
        val discarded = mutableListOf<Int>()
        val failure = RejectedExecutionException("test initial rejection")
        try {
            queue.enqueue(0, { throw failure }, { fail("Rejected work cannot run") }, discarded::add)
            fail("Expected initial rejection")
        } catch (observed: RejectedExecutionException) { assertSame(failure, observed) }
        assertEquals(listOf(0), discarded)
        assertEquals(0, queue.pendingCount)
        assertFalse(queue.isAccepting)
    }

    @Test fun nonRejectionContinuationFailureStillPreservesCause() {
        val queue = UnknownLumaFrameQueue<Int>(2)
        val lane = ArrayDeque<() -> Unit>()
        val delivered = mutableListOf<Int>()
        val discarded = mutableListOf<Int>()
        val failure = IllegalStateException("test continuation scheduler failure")
        val schedule: (() -> Unit) -> Unit = { if (delivered.isEmpty()) lane.addLast(it) else throw failure }
        repeat(2) { assertTrue(queue.enqueue(it, schedule, delivered::add, discarded::add)) }
        try {
            lane.removeFirst()()
            fail("Expected continuation scheduler failure")
        } catch (observed: IllegalStateException) { assertSame(failure, observed) }
        assertEquals(listOf(0), delivered)
        assertEquals(listOf(1), discarded)
        assertEquals(0, queue.pendingCount)
        assertFalse(queue.isAccepting)
    }
}

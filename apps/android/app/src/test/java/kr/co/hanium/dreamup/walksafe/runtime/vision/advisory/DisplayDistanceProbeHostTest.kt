package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import org.junit.Assert.*
import org.junit.Test

class DisplayDistanceProbeHostTest {
    private val token = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, 1, 1L, 1L, 1L, 1L, "test", 4, 4)

    @Test fun boundedExportKeepsCommittedEvidenceAndNeverExposesWriterStorage() {
        val probe = DisplayDistanceProbe()
        val epoch = kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch("display-test", 0L)
        probe.observe(1L, epoch, 0L)
        val window = probe.bind(1L, epoch)
        val cut = requireNotNull(probe.begin(window, token))
        assertTrue(probe.snapshot().single().all { it == -1 })
        cut.grouped.reliable = 7
        cut.publishGrouped()
        assertTrue(probe.snapshot().single().all { it == -1 })
        cut.recordSlot(End.AR_CLOCK)
        cut.grouped.end = End.SCAN_COMPLETE
        cut.grouped.projected = 5
        cut.publishGrouped()
        val row = probe.snapshot().single()
        assertEquals(listOf(End.AR_CLOCK.ordinal, End.SCAN_COMPLETE.ordinal, 7, 5), row.take(4))
        assertTrue(row.drop(4).all { it == -1 })
        row.fill(12345)
        repeat(15) { assertNotNull(probe.begin(window, token)) }
        assertEquals(16, probe.snapshot().size)
        assertEquals(7, probe.snapshot().first()[2])
    }

    @Test fun concurrentLanesMergeIntoOneRowAndClaimAdvisoryOnlyOnce() {
        val probe = DisplayDistanceProbe()
        val epoch = kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch("display-test", 0L)
        probe.observe(1L, epoch, 0L)
        val window = probe.bind(1L, epoch)
        val cut = requireNotNull(probe.begin(window, token))
        cut.recordSlot(End.SLOT_READY)
        val start = CountDownLatch(1)
        val grouped = thread {
            start.await()
            cut.grouped.reliable = 9
            cut.grouped.end = End.SCAN_COMPLETE
            cut.publishGrouped()
        }
        val advisory = List(4) { thread {
            start.await()
            if (cut.claimAdvisory()) {
                cut.advisory.reliable = 0
                cut.advisory.end = End.TOO_FEW_SUPPORT
                cut.publishAdvisory()
            }
        } }
        start.countDown()
        grouped.join(); advisory.forEach { it.join() }
        val row = probe.snapshot().single()
        assertEquals(End.SLOT_READY.ordinal, row[0]); assertEquals(9, row[2])
        assertEquals(End.TOO_FEW_SUPPORT.ordinal, row[10]); assertEquals(0, row[11])
        assertFalse(cut.claimAdvisory())
    }
}

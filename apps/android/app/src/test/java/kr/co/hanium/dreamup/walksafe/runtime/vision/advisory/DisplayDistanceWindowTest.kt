package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.*
import org.junit.Test

class DisplayDistanceWindowTest {
    private val epoch = WalkRuntimeEpoch("walk-1", 0)
    private fun token(i: Int) = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, 1,
        i.toLong(), i.toLong(), i.toLong(), 1000L + i, "fixture", 4, 4)

    @Test fun laterSymptomRemainsObservableAfterStartupFillsTheWindow() {
        val probe = DisplayDistanceProbe()
        probe.observe(1, epoch, 1000)
        val window = probe.bind(1, epoch)
        val first = requireNotNull(probe.begin(window, token(1)))
        for (i in 2..24) requireNotNull(probe.begin(window, token(i))).recordSlot(if (i == 24) End.AR_CLOCK else End.SLOT_READY)
        first.recordSlot(End.RETIRED) // old slot has already been reused
        val rows = probe.snapshot()
        assertEquals(16, rows.size)
        assertTrue(rows.dropLast(1).all { it[0] == End.SLOT_READY.ordinal })
        assertEquals("the later symptom must remain in the bounded export", End.AR_CLOCK.ordinal, rows.last()[0])
    }

    @Test fun queuedAndPartialOldWorkCannotCrossPanelOrEpochReplacements() {
        val probe = DisplayDistanceProbe()
        assertNull(probe.bind(1, epoch))
        probe.observe(1, epoch, 1000)
        val old = requireNotNull(probe.bind(1, epoch))
        probe.observe(1, epoch, 1100)
        assertSame(old, probe.bind(1, epoch)) // ordinary refresh does not clear evidence
        assertNull(probe.bind(2, epoch))
        assertNull(probe.bind(1, epoch.copy(recoveryGeneration = 1)))
        val partial = requireNotNull(probe.begin(old, token(1)))
        probe.retire()
        assertTrue(probe.snapshot().isEmpty())
        probe.observe(1, epoch, 1001) // same panel/key after a discontinuity
        val replacement = requireNotNull(probe.bind(1, epoch))
        assertNotSame(old, replacement)
        assertNull(probe.begin(old, token(2)))
        assertNotNull(probe.begin(replacement, token(2)))
        partial.recordSlot(End.RETIRED)
        assertTrue(probe.snapshot().single().all { it == -1 })
        val newEpoch = epoch.copy(walkSessionId = "walk-2")
        probe.observe(1, newEpoch, 1002)
        assertNull(probe.bind(1, epoch))
        assertNull(probe.begin(replacement, token(3)))
        assertTrue(probe.snapshot().isEmpty())
        probe.observe(2, newEpoch, 1003)
        assertNull(probe.bind(1, newEpoch))
    }

    @Test fun aPreWindowCaptureCannotAcquireAnEqualPanelBindingAfterQueueDelay() {
        val probe = DisplayDistanceProbe()
        probe.observe(1, epoch, 1010)
        val window = probe.bind(1, epoch)
        assertNull(probe.begin(window, token(9)))
        assertNull(probe.begin(null, token(10)))
        assertNotNull(probe.begin(window, token(10)))
        assertEquals(1, probe.snapshot().size)
    }
}

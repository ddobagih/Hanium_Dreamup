package kr.co.hanium.dreamup.walksafe.ui

import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecognitionWarningHoldTest {
    private val rect = RectNorm(12f, 32f, 50f, 70f)
    private val fastSam = RecognitionWarningBox(rect, SelectedMeasuredWarning.Model.FASTSAM, "track-1", 9_500L)
    private val yolo = RecognitionWarningBox(rect, SelectedMeasuredWarning.Model.YOLO, "track-1", 9_500L)
    private val otherYolo = yolo.copy(trackId = "track-2", sourceObservedAtMs = 9_600L)

    @Test fun startsEachHoldOnFirstPaintAndExpiresTracksIndependently() {
        val hold = RecognitionWarningHold()
        assertTrue(hold.admit(yolo) { true })
        assertTrue(hold.admit(fastSam) { true })
        assertPaint(hold, 10_400L, 1_000L, fastSam, yolo)

        assertTrue(hold.admit(otherYolo) { true })
        assertPaint(hold, 10_800L, 600L, fastSam, yolo, otherYolo)
        assertPaint(hold, 11_399L, 1L, fastSam, yolo, otherYolo)
        assertPaint(hold, 11_400L, 400L, otherYolo)
        assertPaint(hold, 11_799L, 1L, otherYolo)
        assertPaint(hold, 11_800L, null)
    }

    @Test fun sameTrackReceiptUpdatesGeometryAndRenewsOnlyThatModelAndTrack() {
        val hold = RecognitionWarningHold()
        assertTrue(hold.admit(fastSam) { true })
        assertTrue(hold.admit(yolo) { true })
        assertTrue(hold.admit(otherYolo) { true })
        assertPaint(hold, 10_000L, 1_000L, fastSam, yolo, otherYolo)

        val updated = yolo.copy(rect = RectNorm(28f, 40f, 80f, 65f), sourceObservedAtMs = 10_800L)
        assertTrue(hold.admit(updated) { true })
        assertPaint(hold, 10_900L, 100L, fastSam, updated, otherYolo)
        assertPaint(hold, 11_000L, 900L, updated)
        assertPaint(hold, 11_899L, 1L, updated)
        assertPaint(hold, 11_900L, null)
    }

    @Test fun duplicateAndOutOfOrderCapturesCannotRenewOrResurrectABox() {
        val hold = RecognitionWarningHold()
        assertTrue(hold.admit(yolo) { true })
        assertPaint(hold, 10_000L, 1_000L, yolo)

        val duplicate = yolo.copy(rect = RectNorm(0f, 0f, 5f, 5f))
        val older = duplicate.copy(sourceObservedAtMs = yolo.sourceObservedAtMs - 1L)
        assertFalse(hold.admit(duplicate) { true })
        assertFalse(hold.admit(older) { true })
        assertPaint(hold, 10_999L, 1L, yolo)
        assertPaint(hold, 11_000L, null)
        assertFalse(hold.admit(duplicate) { true })
        assertFalse(hold.admit(older) { true })
        assertPaint(hold, 11_001L, null)

        val newer = yolo.copy(sourceObservedAtMs = 11_100L)
        assertTrue(hold.admit(newer) { true })
        assertPaint(hold, 11_200L, 1_000L, newer)
    }

    @Test fun ownerRetirementRemovesOnlyItsTrackAndClearDiscardsEveryHold() {
        val hold = RecognitionWarningHold()
        var current = true
        assertTrue(hold.admit(fastSam) { current })
        assertTrue(hold.admit(yolo) { true })
        assertPaint(hold, 10_000L, 1_000L, fastSam, yolo)

        current = false
        assertPaint(hold, 10_001L, 999L, yolo)
        val newFastSam = fastSam.copy(sourceObservedAtMs = 10_001L)
        assertFalse(hold.admit(newFastSam) { current })
        assertFalse(hold.admit(yolo.copy(sourceObservedAtMs = 10_001L)) { current })
        current = true
        assertPaint(hold, 10_002L, 998L, yolo)

        assertTrue(hold.admit(newFastSam) { current })
        assertPaint(hold, 10_003L, 997L, newFastSam, yolo)
        assertTrue(hold.admit(otherYolo) { true })
        hold.clear()
        assertPaint(hold, 10_004L, null)
        assertTrue(hold.admit(fastSam) { true })
        assertPaint(hold, 10_005L, 1_000L, fastSam)
    }

    private fun assertPaint(
        hold: RecognitionWarningHold,
        nowMs: Long,
        expectedDelayMs: Long?,
        vararg expectedBoxes: RecognitionWarningBox,
    ) {
        val rendered = mutableListOf<RecognitionWarningBox>()
        val delayMs = hold.paint(nowMs) { rendered.add(it) }
        assertEquals(expectedBoxes.toList(), rendered)
        assertEquals(expectedDelayMs, delayMs)
    }
}

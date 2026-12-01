package kr.co.hanium.dreamup.walksafe.ui

import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecognitionWarningHoldTest {
    private val rect = RectNorm(.12f, .32f, .50f, .60f)
    private val fastSam = RecognitionWarningBox(rect, SelectedMeasuredWarning.Model.FASTSAM, "track-1", 9_500L)
    private val yolo = RecognitionWarningBox(rect, SelectedMeasuredWarning.Model.YOLO, "track-1", 9_500L)
    private val otherYolo = yolo.copy(trackId = "track-2", sourceObservedAtMs = 9_600L)

    @Test fun startsEachHoldOnFirstPaintAndExpiresTracksIndependently() {
        val hold = RecognitionWarningHold()
        assertTrue(hold.admit(yolo, 10_000L) { true })
        assertTrue(hold.admit(fastSam, 10_000L) { true })
        assertPaint(hold, 10_400L, 1_000L, fastSam, yolo)

        assertTrue(hold.admit(otherYolo, 10_600L) { true })
        assertPaint(hold, 10_800L, 600L, fastSam, yolo, otherYolo)
        assertPaint(hold, 11_399L, 1L, fastSam, yolo, otherYolo)
        assertPaint(hold, 11_400L, 400L, otherYolo)
        assertPaint(hold, 11_799L, 1L, otherYolo)
        assertPaint(hold, 11_800L, null)
    }

    @Test fun sameTrackReceiptUpdatesGeometryAndRenewsOnlyThatModelAndTrack() {
        val hold = RecognitionWarningHold()
        assertTrue(hold.admit(fastSam, 10_000L) { true })
        assertTrue(hold.admit(yolo, 10_000L) { true })
        assertTrue(hold.admit(otherYolo, 10_000L) { true })
        assertPaint(hold, 10_000L, 1_000L, fastSam, yolo, otherYolo)

        val updated = yolo.copy(rect = RectNorm(.28f, .40f, .65f, .55f), sourceObservedAtMs = 10_800L)
        assertTrue(hold.admit(updated, 10_800L) { true })
        assertPaint(hold, 10_900L, 100L, fastSam, updated, otherYolo)
        assertPaint(hold, 11_000L, 900L, updated)
        assertPaint(hold, 11_899L, 1L, updated)
        assertPaint(hold, 11_900L, null)
    }

    @Test fun duplicateAndOutOfOrderCapturesCannotRenewOrResurrectABox() {
        val hold = RecognitionWarningHold()
        assertTrue(hold.admit(yolo, 10_000L) { true })
        assertPaint(hold, 10_000L, 1_000L, yolo)

        val duplicate = yolo.copy(rect = RectNorm(0f, 0f, .5f, .5f))
        val older = duplicate.copy(sourceObservedAtMs = yolo.sourceObservedAtMs - 1L)
        assertFalse(hold.admit(duplicate, 10_500L) { true })
        assertFalse(hold.admit(older, 10_500L) { true })
        assertPaint(hold, 10_999L, 1L, yolo)
        assertPaint(hold, 11_000L, null)
        assertFalse(hold.admit(duplicate, 11_001L) { true })
        assertFalse(hold.admit(older, 11_001L) { true })
        assertPaint(hold, 11_001L, null)

        val newer = yolo.copy(sourceObservedAtMs = 11_100L)
        assertTrue(hold.admit(newer, 11_100L) { true })
        assertPaint(hold, 11_200L, 1_000L, newer)
    }

    @Test fun invalidSceneClearsBothLayersAndRecoveryCannotReviveOldCaptures() {
        val hold = RecognitionWarningHold()
        var valid = true
        fun sceneCurrent() = valid
        assertTrue(hold.admit(fastSam, 10_000L, ::sceneCurrent))
        assertTrue(hold.admit(yolo, 10_000L, ::sceneCurrent))
        assertPaint(hold, 10_000L, 1_000L, fastSam, yolo)

        valid = false
        assertPaint(hold, 10_001L, null)
        val fresh = fastSam.copy(sourceObservedAtMs = 10_001L)
        assertFalse(hold.admit(fresh, 10_001L, ::sceneCurrent))
        valid = true
        assertPaint(hold, 10_002L, null)
        assertFalse(hold.admit(fastSam, 10_002L, ::sceneCurrent))
        assertTrue(hold.admit(fresh, 10_002L, ::sceneCurrent))
        assertPaint(hold, 10_002L, 1_000L, fresh)

        hold.clear()
        assertPaint(hold, 10_003L, null)
        assertFalse(hold.admit(fresh, 10_003L, ::sceneCurrent))
        assertPaint(hold, 10_004L, null)
    }

    @Test fun slowRecognitionCanBeAdmittedAtTwoSecondsButNotAfterIt() {
        val hold = RecognitionWarningHold()
        assertTrue(hold.admit(yolo, 11_500L) { true })
        assertFalse(hold.admit(fastSam, 11_501L) { true })
        assertPaint(hold, 11_500L, 1_000L, yolo)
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

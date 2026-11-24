package kr.co.hanium.dreamup.walksafe.feedback.delivery

import kr.co.hanium.dreamup.walksafe.depth.DepthConfidenceBreakdown
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackBatch
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.PROXIMITY_WARNING_MESSAGE
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningBox
import kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningHold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real selection, delivery and actuator; only the device effects and UI owner are controlled. */
class RecognitionWarningDeliveryTest {
    @Test fun fastSamCanStartSpeakingAndAnOverlappingYoloTargetStillPaints() {
        val probe = DisplayProbe()
        val f = fixture(probe)
        val sam = measured(f, "unknown:1:sam").copy(
            className = UnknownObjectFeedbackPolicy.CLASS_NAME, walkingObstacleCandidate = true,
        )
        f.attach(sam)
        f.coordinator.dispatchFeedback(deliveryFrame(emptyList()), false, true, f.runtime.now,
            independentFreshOutputs = f.freshUnknown)
        val speech = f.runtime.spoken.single()
        assertEquals(PROXIMITY_WARNING_MESSAGE, speech.message)
        assertEquals(setOf(sam.trackId), probe.visible(f.runtime.now)) // Before START.
        f.runtime.start(speech.id)

        f.runtime.advanceBy(350L)
        val yolo = measured(f, "yolo", RectNorm(.41f, .3f, .25f, .4f))
        val both = f.coordinator.dispatchFeedback(deliveryFrame(listOf(yolo)), false, true, f.runtime.now,
            independentFreshOutputs = f.freshUnknown)
        assertNull(both.action)
        assertEquals(listOf(speech), f.runtime.spoken)
        assertEquals(setOf(sam.trackId, yolo.trackId), probe.visible(f.runtime.now))
        assertEquals(mapOf(sam.trackId to SelectedMeasuredWarning.Model.FASTSAM, yolo.trackId to SelectedMeasuredWarning.Model.YOLO),
            probe.published.associate { it.trackId to it.model })
        assertEquals(yolo.bboxNorm, probe.published.last().bboxNorm)
        f.runtime.done(speech.id)
    }

    @Test fun floorOnlyUnreliableStaleAndRetiredEvidenceDoNotPaint() {
        for (rejection in listOf("floor", "confidence", "stale", "receipt", "camera", "expired")) {
            val probe = DisplayProbe()
            val f = fixture(probe)
            val candidate = measured(f, "tile").let {
                when (rejection) {
                    "floor" -> it.copy(confirmedFloorOnly = true)
                    "confidence" -> it.copy(confidence = DepthConfidenceBreakdown(Math.nextDown(.50f), 1f, 1f, 1f, 1f, 1f, 1f, 1f))
                    else -> it
                }
            }
            val dispatch = f.coordinator.dispatchFeedback(deliveryFrame(listOf(candidate)), rejection == "stale",
                true, f.runtime.now, feedbackActuatorOverride = { })
            if (rejection == "camera") f.gate = false
            if (rejection == "expired") f.runtime.advanceBy(701L)
            f.controller.emitTactileFrameFeedback(dispatch, startIsCurrent = { rejection != "receipt" })
            assertTrue(rejection, probe.visible(f.runtime.now).isEmpty())
        }
    }

    @Test fun voiceOpensAtThreeSecondsButAnotherEligibleBoxDoesNotWait() {
        val probe = DisplayProbe()
        val f = fixture(probe)
        val firstAtMinimum = measured(f, "first").copy(
            confidence = DepthConfidenceBreakdown(.50f, 1f, 1f, 1f, 1f, 1f, 1f, 1f))
        f.coordinator.dispatchFeedback(deliveryFrame(listOf(firstAtMinimum)), false, true, f.runtime.now)
        val first = f.runtime.spoken.single()
        assertEquals(PROXIMITY_WARNING_MESSAGE, first.message)
        assertEquals(setOf("first"), probe.visible(f.runtime.now))
        f.runtime.advanceBy(120L)
        f.runtime.start(first.id)
        f.runtime.done(first.id)

        f.runtime.advanceBy(2_999L)
        val yolo = measured(f, "other")
        f.coordinator.dispatchFeedback(deliveryFrame(listOf(yolo)), false, true, f.runtime.now)
        assertEquals(setOf("other"), probe.visible(f.runtime.now))
        assertEquals(listOf(first), f.runtime.spoken)

        f.runtime.advanceBy(1L)
        f.coordinator.dispatchFeedback(deliveryFrame(listOf(yolo)), false, true, f.runtime.now)
        assertEquals(2, f.runtime.spoken.size)
        assertEquals(listOf("first", "other"), probe.published.map { it.trackId })
    }

    private class DisplayProbe {
        val hold = RecognitionWarningHold()
        val published = mutableListOf<SelectedMeasuredWarning>()

        fun visible(nowMs: Long): Set<String> = buildSet {
            hold.paint(nowMs) { add(it.trackId) }
        }

        fun publish(warning: SelectedMeasuredWarning, nowMs: Long) {
            val box = RecognitionWarningBox(warning.bboxNorm, warning.model, warning.trackId, warning.observedAtMs)
            if (hold.admit(box) { nowMs >= warning.observedAtMs }) published += warning
        }
    }

    private fun fixture(probe: DisplayProbe) = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true), probe::publish)
        .apply {
            actor.onValidatedObstacleSpeechStart = policy::noteObstacleSpeechStarted
            runtime.ready()
        }

    private fun measured(f: RiskFixture, track: String, box: RectNorm = RectNorm(.4f, .3f, .25f, .4f)) =
        deliveryRiskOutput().copy(trackId = track, bboxNorm = box, centerNorm = box.center,
            sourceObservedAtElapsedRealtimeMs = f.runtime.now,
            sourceValidUntilElapsedRealtimeMs = f.runtime.now + 700L)

    private fun RiskFixture.attach(sam: TrackedObjectDepth) {
        freshUnknown = listOf(UnknownObjectFeedbackBatch(sam.frameId, sam.timestampMs, runtime.now * 1_000_000L,
            runtime.now, requireNotNull(epoch), listOf(sam)))
    }
}

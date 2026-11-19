package kr.co.hanium.dreamup.walksafe.depth

import androidx.test.ext.junit.runners.AndroidJUnit4
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackCandidate
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.toFeedbackCandidate
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualFrameKey
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingMetrics
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingObservation
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingResult
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingStatus
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs copied, known depth samples through the live estimator, label and feedback policy on Android. */
@RunWith(AndroidJUnit4::class)
class DistanceWarningReplayAndroidTest {
    @Test
    fun approachingTrackShowsTheKnownDistanceAndOffersAnObstacleWarning() {
        val replay = Replay()
        val frames = listOf(2_500, 2_000, 1_500, 1_000).mapIndexed { index, distanceMm ->
            replay.frame(1_000L + index * 400L, raw = depth { distanceMm })
        }
        assertEquals(1, frames.map { it.output.trackId }.distinct().size)
        frames.zip(listOf(2.5f, 2f, 1.5f, 1f)).forEach { (frame, expected) ->
            assertEquals(DepthSource.ARCORE_RAW_DEPTH, frame.output.source)
            assertEquals(expected, requireNotNull(frame.item.distanceM), 0.001f)
        }
        val near = frames.last()
        val warning = requireNotNull(replay.feedback.evaluate(near.output.toFeedbackCandidate(), true, near.now))
        assertTrue(warning.level >= MessageLevel.WARNING)
        assertEquals(near.output.trackId, warning.trackId)
        assertTrue(near.item.label(near.now).contains("1.00m"))
    }

    @Test
    fun nearForegroundVetoesTheFarFullDepth() {
        val replay = Replay()
        val fullFar = depth { 2_200 }
        val mixedRaw = depth { x -> if (x in 7..10) 800 else 2_000 }
        val frame = replay.frame(1_000L, raw = mixedRaw, full = fullFar, box = RectNorm(0f, 0f, 1f, 1f))
        assertFalse(frame.output.source.metric)
        assertNull(frame.item.distanceM)
        assertTrue(frame.item.label(frame.now).contains("거리 미확인"))
        assertNull(replay.feedback.evaluate(frame.output.toFeedbackCandidate(), true, frame.now))
        val far = Replay().frame(1_000L, full = fullFar, box = RectNorm(0f, 0f, 1f, 1f))
        assertEquals(2.2f, requireNotNull(far.item.distanceM), 0.001f)
    }

    @Test
    fun thinNearSurfaceBetweenGridPointsWithholdsTheBackgroundDistance() {
        val imageWidth = 160
        val imageHeight = 120
        val box = RectNorm(.05f, .05f, .9f, .9f)
        val far = DepthImage16(imageWidth, imageHeight, IntArray(imageWidth * imageHeight) { 2_000 })
        for (vertical in listOf(true, false)) {
            val thinForeground = DepthImage16(imageWidth, imageHeight, IntArray(imageWidth * imageHeight) { index ->
                val onStrip = if (vertical) index % imageWidth in 80..81 else index / imageWidth in 60..61
                if (onStrip) 700 else 2_000
            })
            val frame = Replay().frame(1_000L, raw = thinForeground, full = far, box = box)
            assertFalse(frame.output.source.metric)
            assertNull(frame.item.distanceM)
            assertTrue(frame.item.label(frame.now).contains("거리 미확인"))
            assertNull(frame.output.userFacing.stepsAhead)
        }
        val clear = Replay().frame(1_000L, raw = far, full = far, box = box)
        assertEquals(DepthSource.ARCORE_RAW_DEPTH, clear.output.source)
        assertEquals(2f, requireNotNull(clear.item.distanceM), 0.001f)
    }

    @Test
    fun cameraSideAloneCannotReleaseStopForANearTrackedObject() {
        val depth = depth { 1_100 }
        for (left in listOf(.01f, .25f, .49f)) {
            val replay = Replay()
            val box = RectNorm(left, .10f, .50f, .80f)
            val near = (0..3).map { frame ->
                replay.frame(1_000L + frame * 400L, raw = depth, box = box)
            }.last()
            assertEquals(DepthSource.ARCORE_RAW_DEPTH, near.output.source)
            assertEquals(CollisionAssessment.UNKNOWN, near.output.collisionAssessment)
            assertEquals(1.1f, requireNotNull(near.item.distanceM), .001f)
            assertEquals(MessageLevel.STOP, near.output.userFacing.messageLevel)
            val stop = requireNotNull(replay.feedback.evaluate(near.output.toFeedbackCandidate(), true, near.now))
            assertEquals(MessageLevel.STOP, stop.level)
        }
    }

    @Test
    fun newRawEmergencyCanRepeatThePreviouslyDeliveredFullDepthStop() {
        val policy = WalkSafeFeedbackPolicy()
        val initial = FeedbackCandidate("same-track", "멈추세요.", MessageLevel.STOP, DepthSource.ARCORE_FULL_DEPTH,
            confidence = .75f, timestampMs = 51_000L, trackAgeFrames = 15, trackStableMs = 2_000L,
            stale = false, validUntilMs = 1_800L, riskDistanceM = .98f,
            observedAtElapsedRealtimeMs = 1_000L, observationMaxAgeMs = 800L)
        val original = requireNotNull(policy.evaluate(initial, true, 1_000L))
        assertTrue(policy.claimFeedbackDelivery(original, 1_000L, 1_000L))
        assertTrue(policy.confirmFeedbackDelivery(original, 1_000L))

        val emergency = initial.copy(source = DepthSource.ARCORE_RAW_DEPTH, confidence = .94f,
            timestampMs = 200L, validUntilMs = 2_600L, timeToCollisionMs = 250L, riskDistanceM = .80f,
            observedAtElapsedRealtimeMs = 1_800L)
        val repeated = requireNotNull(policy.evaluate(emergency, true, 1_800L))
        assertEquals(MessageLevel.STOP, repeated.level)
        assertTrue(policy.claimFeedbackDelivery(repeated, 1_800L, 1_800L))
        assertTrue(policy.confirmFeedbackDelivery(repeated, 1_800L))
        assertNull(policy.evaluate(emergency.copy(timestampMs = 1_000L, validUntilMs = 3_400L,
            observedAtElapsedRealtimeMs = 2_600L), true, 2_600L))
    }

    @Test
    fun missingDepthWithFreshVisualApproachHidesMetersAndRecoversOnANewCapture() {
        val replay = Replay()
        fun box(width: Float) = RectNorm(.5f - width / 2f, .35f, width, width)

        replay.frame(1_000L, raw = depth { 1_800 }, box = box(.30f))
        val measured = replay.frame(1_400L, raw = depth { 1_600 }, box = box(.34f))
        assertEquals(1.6f, requireNotNull(measured.item.distanceM), 0.001f)
        val gap = replay.frame(1_800L, box = box(.39f))
        assertEquals(measured.output.trackId, gap.output.trackId)
        assertFalse(gap.output.source.metric)
        assertNull(gap.item.distanceM)
        assertNull(gap.output.userFacing.stepsAhead)
        assertTrue(gap.item.label(gap.now).contains("거리 미확인"))
        assertTrue(gap.output.isCurrentQualitativeCaution(gap.now))
        val caution = requireNotNull(replay.feedback.evaluate(gap.output.toFeedbackCandidate(), true, gap.now))
        assertEquals(MessageLevel.CAUTION, caution.level)
        assertNull(replay.feedback.evaluate(
            gap.output.toFeedbackCandidate(), true, requireNotNull(gap.output.sourceValidUntilElapsedRealtimeMs) + 1L,
        ))
        assertTrue(measured.item.label(requireNotNull(measured.item.distanceUntilMs) + 1L).contains("거리 미확인"))

        val recovered = replay.frame(2_700L, raw = depth { 1_300 }, box = box(.45f))
        assertEquals(DepthSource.ARCORE_RAW_DEPTH, recovered.output.source)
        assertEquals(1.3f, requireNotNull(recovered.item.distanceM), 0.001f)
        assertTrue(recovered.item.label(recovered.now).contains("1.30m"))
    }

    @Test
    fun exportDisplayedRangesForKnownSyntheticPlanes() {
        val expectedMm = listOf(1_000, 2_000, 4_000)
        for (mm in expectedMm) {
            val scenes = listOf(
                "clean" to depth { mm },
                "noise" to depth { x -> mm + (x % 5 - 2) * 15 },
                "far_outliers" to depth { x -> if (x % 6 == 0) mm + 750 else mm },
                "bias_4" to depth { mm * 104 / 100 },
                "bias_8" to depth { mm * 108 / 100 },
                "missing" to null,
            )
            for ((scene, raw) in scenes) {
                val frame = Replay().frame(1_000L, raw = raw)
                val issued = frame.item.distanceM
                android.util.Log.i("WalkMateRange", "WM_RANGE ${mm} ${scene} ${issued ?: "NA"} ${frame.output.source.name}")
                if (scene == "missing") {
                    assertNull(issued)
                } else if (scene == "clean") {
                    assertEquals(mm / 1000f, requireNotNull(issued), .001f)
                }
            }
        }
    }

    private class Replay {
        val feedback = WalkSafeFeedbackPolicy()
        private val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        private val mapper = LetterboxCoordinateMapper(
            ModelInputTransform(SIDE, SIDE, SIDE, SIDE, 1f, 0f, 0f), ImageSize(SIDE, SIDE),
        )

        fun frame(atMs: Long, raw: DepthImage16? = null, full: DepthImage16? = null,
            box: RectNorm = RectNorm(.1f, .1f, .8f, .8f)): Observation {
            val key = VisualFrameKey(7L, atMs * 1_000_000L, atMs * 1_000_000L + 400_000L, atMs + 50_000L, 3L)
            val detection = DetectionCandidate("person", 1f, box)
            val result = VisualTrackingResult(
                key, key, listOf(VisualTrackingObservation(
                    0, key, key, VisualTrackingStatus.TRACKED, detection, 1f, null,
                    Point2(0f, 0f), 8, 8, 0f, false,
                )), VisualTrackingMetrics(0L, 1, 0L, false, 2, 0),
            )
            val tracked = requireNotNull(CurrentTrackedFrameObservation.fromTrackingResult(
                result, listOf(detection), true, key.capturedAtElapsedRealtimeMs,
            ))
            val rawClock = key.cameraTimestampNs.takeIf { raw != null }
            val snapshot = DepthFrameSnapshot(
                key.frameId, raw,
                raw?.let { ConfidenceImage8(it.width, it.height, ByteArray(it.width * it.height) { -1 }) },
                full,
                rawDepthTimestampNs = rawClock,
                fullDepthTimestampNs = key.cameraTimestampNs.takeIf { full != null },
                cameraImageTimestampNs = key.cameraTimestampNs,
                rawConfidenceTimestampNs = rawClock,
                cameraPoseEvidence = CameraPoseEvidence(42L, atMs, 0f, 0f, 0f, 0f, 0f, -1f,
                    CameraImageProjection(SIDE, SIDE, 14f, 14f, 10f, 10f, 1f, 0f, 0f, 0f, 1f, 0f)),
            )
            val now = key.capturedAtElapsedRealtimeMs
            val output = pipeline.processTrackedObservation(snapshot, tracked, mapper, key.frameId, now).single()
            val item = GuidanceRecognitionDisplay.item(detection.className, detection.detectionConfidence, box, now, output)
            return Observation(output, item, now)
        }
    }

    private data class Observation(val output: TrackedObjectDepth, val item: GuidanceRecognitionDisplay.Item, val now: Long)

    private companion object {
        const val SIDE = 20

        fun depth(mmAtColumn: (Int) -> Int) =
            DepthImage16(SIDE, SIDE, IntArray(SIDE * SIDE) { index -> mmAtColumn(index % SIDE) })
    }
}

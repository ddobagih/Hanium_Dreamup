package kr.co.hanium.dreamup.walksafe.depth

import kr.co.hanium.dreamup.walksafe.inference.tracking.*
import kr.co.hanium.dreamup.walksafe.navigation.UserMotionEstimate
import kr.co.hanium.dreamup.walksafe.navigation.positioning.WalkingSpeedObservation
import org.junit.Assert.*
import org.junit.Test

/** Real pipeline with distinct Frame, CPU Image and GNSS elapsed clock origins. */
class DepthGapUserSpeedClockRegressionTest {
    @Test fun freshFastGnssConstrainsBothClockOriginsAndBothPipelinePaths() {
        for (tracked in listOf(false, true)) for (offset in listOf(0L, 50_000L)) {
            val output = gap(offset, WalkingSpeedObservation(3.0, .2, offset + GAP_AT), tracked = tracked)
            assertEquals("tracked=$tracked offset=$offset", DepthAvailability.TEMPORARILY_UNAVAILABLE,
                output.depthAvailability)
            assertNull(output.prediction)
            assertNull(output.riskDistanceM)
            assertNull(output.approachTimeMs)
        }
    }

    @Test fun moderateFreshSpeedWidensErrorWithoutBlockingOrdinaryPrediction() {
        val ordinary = requireNotNull(gap(50_000L, null).prediction)
        val motion = requireNotNull(gap(50_000L,
            WalkingSpeedObservation(1.0, .2, 50_000L + GAP_AT)).prediction)
        assertEquals(ordinary.distanceM, motion.distanceM, .001f)
        assertTrue(motion.errorBoundM > ordinary.errorBoundM)
        assertEquals(ordinary.observedAtMs, motion.observedAtMs)
        assertEquals(ordinary.predictionAgeMs, motion.predictionAgeMs)
        assertEquals(ordinary.horizonMs, motion.horizonMs)
    }

    @Test fun staleFutureNegativeAndUnqualifiedGnssCannotBorrowTheFrameClock() {
        val ordinary = requireNotNull(gap(50_000L, null).prediction)
        val rejected = listOf(
            WalkingSpeedObservation(3.0, .2, GAP_AT), // Accidentally equals Frame time, but is stale elapsed.
            WalkingSpeedObservation(3.0, .2, 50_000L + GAP_AT - 2_001L),
            WalkingSpeedObservation(3.0, .2, 50_000L + GAP_AT + 1L),
            WalkingSpeedObservation(3.0, .2, -1L),
            WalkingSpeedObservation(3.6, .2, 50_000L + GAP_AT),
            WalkingSpeedObservation(3.0, .81, 50_000L + GAP_AT),
            WalkingSpeedObservation(3.0, null, 50_000L + GAP_AT),
        )
        for (speed in rejected) {
            val predicted = requireNotNull(gap(50_000L, speed).prediction)
            assertEquals(speed.toString(), ordinary.errorBoundM, predicted.errorBoundM, .001f)
            assertEquals(ordinary.observedAtMs, predicted.observedAtMs)
        }
    }

    @Test fun exactTwoSecondAgeIsIncludedButTheNextMillisecondIsNot() {
        assertNull(gap(50_000L, WalkingSpeedObservation(3.0, .2, 50_000L + GAP_AT - 2_000L)).prediction)
        assertNotNull(gap(50_000L, WalkingSpeedObservation(3.0, .2, 50_000L + GAP_AT - 2_001L)).prediction)
    }

    @Test fun missingCurrentElapsedReceiptCannotBeReplacedWithFrameOrDepthReceipt() {
        val ordinary = requireNotNull(gap(0L, null, publishGapReceipt = false).prediction)
        val predicted = requireNotNull(gap(0L, WalkingSpeedObservation(3.0, .2, GAP_AT),
            publishGapReceipt = false).prediction)
        assertEquals(ordinary.errorBoundM, predicted.errorBoundM, .001f)
        assertEquals(ordinary.observedAtMs, predicted.observedAtMs)
        assertEquals(ordinary.predictionAgeMs, predicted.predictionAgeMs)
    }

    private fun gap(
        offset: Long, speed: WalkingSpeedObservation?, tracked: Boolean = false, publishGapReceipt: Boolean = true,
    ): TrackedObjectDepth {
        val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        var result: TrackedObjectDepth? = null
        for (index in 0..4) {
            val at = 1_000L + index * 200L
            val key = VisualFrameKey(7L, at * 1_000_000L, CPU_BASE + at * 1_000_000L, offset + at, 3L)
            val available = index < 4
            val snapshot = DepthFrameSnapshot(key.frameId,
                if (available) DepthImage16(SIZE, SIZE, IntArray(SIZE * SIZE) { 3_000 }) else null,
                if (available) ConfidenceImage8(SIZE, SIZE, ByteArray(SIZE * SIZE) { 255.toByte() }) else null,
                null, rawDepthTimestampNs = key.cameraTimestampNs.takeIf { available },
                rawConfidenceTimestampNs = key.cameraTimestampNs.takeIf { available },
                cameraImageTimestampNs = key.cameraTimestampNs)
            val motion = MotionContext(userMotion = UserMotionEstimate(speed = speed.takeIf { !available }))
            val outputs = if (tracked) {
                val observation = requireNotNull(CurrentTrackedFrameObservation.fromTrackingResult(
                    VisualTrackingResult(key, key, listOf(VisualTrackingObservation(
                        0, key, key, VisualTrackingStatus.TRACKED, detection, .95f, null,
                        Point2(0f, 0f), 20, 20, 0f, false,
                    )), VisualTrackingMetrics(0L, 1, 0L, false, 2, 0)),
                    listOf(detection), true, key.capturedAtElapsedRealtimeMs))
                pipeline.processTrackedObservation(snapshot, observation, mapper, key.frameId,
                    key.capturedAtElapsedRealtimeMs, motion)
            } else pipeline.process(snapshot, key.frameId, at, listOf(detection),
                mapper = mapper, mapperFrameId = key.frameId, motionContext = motion,
                capturedAtElapsedRealtimeMs = key.capturedAtElapsedRealtimeMs.takeIf { available || publishGapReceipt })
            result = outputs.single()
            if (available) assertEquals(DepthAvailability.MEASURED, result.depthAvailability)
        }
        return requireNotNull(result)
    }

    private companion object {
        const val SIZE = 100
        const val GAP_AT = 1_800L
        const val CPU_BASE = 10_000_000_000_000L
        val detection = DetectionCandidate("car", .95f, RectNorm(0f, 0f, 1f, 1f))
        val mapper = LetterboxCoordinateMapper(ModelInputTransform(SIZE, SIZE, SIZE, SIZE, 1f, 0f, 0f), ImageSize(SIZE, SIZE))
    }
}

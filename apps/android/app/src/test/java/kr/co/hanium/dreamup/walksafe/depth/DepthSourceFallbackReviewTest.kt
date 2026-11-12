package kr.co.hanium.dreamup.walksafe.depth

import org.junit.Assert.*
import org.junit.Test

class DepthSourceFallbackReviewTest {
    private val polygon = bboxPolygon(RectNorm(0f, 0f, 1f, 1f), 0f)
    private val confidence = ConfidenceImage8(20, 20, ByteArray(400) { 255.toByte() })
    private fun image(pixel: (Int, Int) -> Int) = DepthImage16(20, 20, IntArray(400) { pixel(it % 20, it / 20) })
    private fun sample(depth: DepthImage16, confidence: ConfidenceImage8 = this.confidence) =
        DepthSampler().sampleObjectDepth(depth, confidence, polygon,
            DepthSampleOptions(polygonErosionRatio = 0f, maxSamples = 500))

    @Test fun supportedBelowRangeForegroundCannotBecomeFarBackground() {
        val stats = sample(image { x, _ -> if (x in 7..10) 150 else 2_000 })
        assertTrue(stats.foregroundAmbiguous)
        assertNull(stats.medianM)
        assertTrue(stats.rejectedSamples.tooNear > 0)
    }
    @Test fun isolatedBelowRangeSpikeDoesNotDisableTheDistance() {
        val stats = sample(image { x, y -> if (x == 8 && y == 8) 150 else 2_000 })
        assertFalse(stats.foregroundAmbiguous)
        assertEquals(2f, stats.medianM!!, 0f)
    }
    @Test fun lowConfidenceNearNoiseDoesNotVetoBackground() {
        val near = image { x, _ -> if (x in 7..10) 150 else 2_000 }
        val c = ConfidenceImage8(20, 20, ByteArray(400) { if (it % 20 in 7..10) 10 else 255.toByte() })
        val stats = sample(near, c)
        assertFalse(stats.foregroundAmbiguous)
        assertEquals(2f, stats.medianM!!, 0f)
    }
    @Test fun currentRawForegroundStillVetoesSmoothedFullBackground() {
        val f = Fixture()
        val out = f.estimator.estimate(f.input(image { x, _ -> if (x in 7..10) 800 else 2_000 }))
        assertFalse(out.source.metric)
        assertNull(out.riskDistanceM)
    }
    @Test fun expiredRawAmbiguityDoesNotBlockCurrentFullDepth() {
        val f = Fixture()
        val out = f.estimator.estimate(f.input(image { x, _ -> if (x in 7..10) 800 else 2_000 }, expired = true), 2_000L)
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, out.source)
        assertEquals(2.2f, out.riskDistanceM!!, .001f)
    }
    @Test fun nearRawBandIsNotReplacedByFarFullDepthAndKeepsItsWarningCap() {
        val f = Fixture()
        val out = f.estimator.estimate(f.input(image { _, y -> if (y < 5) 700 else 0 }))
        assertEquals(DepthSource.ARCORE_RAW_DEPTH, out.source)
        assertEquals(.7f, out.riskDistanceM!!, .001f)
        assertTrue(out.spatialCoverageLimited)
        assertEquals(MessageLevel.WARNING, out.userFacing.messageLevel)
        assertNull(out.timeToCollisionMs)
        assertTrue(f.track.distanceHistory.isEmpty())
    }
    @Test fun expiredRawBandAllowsCurrentFullToRecover() {
        val f = Fixture()
        val out = f.estimator.estimate(f.input(image { _, y -> if (y < 5) 700 else 0 }, expired = true), 2_000L)
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, out.source)
        assertFalse(out.spatialCoverageLimited)
    }
    @Test fun weakRawStillAllowsCurrentFull() {
        val f = Fixture()
        val out = f.estimator.estimate(f.input(image { _, _ -> 700 }).copy(rawDepthFreshnessQuality = .1f))
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, out.source)
    }
    @Test fun ordinaryTenPercentVariationKeepsMetricOutput() {
        val f = Fixture()
        val out = f.estimator.estimate(f.input(image { x, _ -> 1_000 + (x % 5 - 2) * 50 }))
        assertEquals(DepthSource.ARCORE_RAW_DEPTH, out.source)
        assertNotNull(out.riskDistanceM)
    }

    private class Fixture {
        val tracker = ObjectTracker()
        val estimator = ObjectDepthEstimator(tracker = tracker)
        val geometry = MaskPolygonExtractor().extract(DetectionCandidate("car", .95f, RectNorm(0f, 0f, 1f, 1f),
            bboxPolygon(RectNorm(0f, 0f, 1f, 1f), 0f)))
        val track = listOf(1_000L, 1_500L, 2_000L).map { tracker.update(listOf(geometry), it).single() }.last()
        fun input(raw: DepthImage16, expired: Boolean = false) = ObjectDepthInput(
            frameId = 2L, timestampMs = 2_000L, geometry = geometry, track = track,
            mapper = LetterboxCoordinateMapper(ModelInputTransform(20, 20, 20, 20, 1f, 0f, 0f), ImageSize(20, 20)),
            rawDepth = raw, rawConfidence = ConfidenceImage8(20, 20, ByteArray(400) { 255.toByte() }),
            fullDepth = DepthImage16(20, 20, IntArray(400) { 2_200 }),
            rawDepthMatchesCameraFrame = !expired, fullDepthMatchesCameraFrame = true,
            rawDepthTimestampNs = if (expired) 1_000_000_000L else 2_000_000_000L,
            fullDepthTimestampNs = 2_000_000_000L, requireIndependentDepthObservation = true,
            depthCaptureTimes = DepthCaptureTimes(
                DepthObservationTime(DepthSource.ARCORE_RAW_DEPTH, 1_000_000_000L, if (expired) 1_000L else 2_000L, if (expired) 1_000L else 2_000L),
                DepthObservationTime(DepthSource.ARCORE_FULL_DEPTH, 2_000_000_000L, 2_000L, 2_000L)),
        )
    }
}

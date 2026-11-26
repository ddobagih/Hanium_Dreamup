package kr.co.hanium.dreamup.walksafe

import kr.co.hanium.dreamup.walksafe.depth.ConfidenceImage8
import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthConfidenceBreakdown
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.DepthImage16
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.PredictedDepthEstimate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.Trend
import kr.co.hanium.dreamup.walksafe.depth.UserFacingDepth
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeCameraCaptionsTest {
    @Test fun missingOrPredictedDepthLeavesOnlyTheDetectedName() {
        val raw = measured()
        val predicted = raw.copy(depthAvailability = DepthAvailability.PREDICTED,
            prediction = PredictedDepthEstimate(1.24f, 950L, 50L, .2f, 400L))
        for (depth in listOf(null, predicted, raw.copy(riskDistanceM = Float.NaN),
            raw.copy(confidence = raw.confidence.copy(hardGate = 0f)))) {
            assertEquals("사람", HomeCameraCaptions.yolo("person", depth))
            if (depth != null) assertEquals("FastSAM 영역",
                HomeCameraCaptions.fastSam(CameraUnknownObservation.DisplayCandidate(null, depth)))
        }
    }

    @Test fun unmeasuredRangeCannotLookLikeARawMeasurement() {
        val raw = measured()
        val full = raw.copy(source = DepthSource.ARCORE_FULL_DEPTH)
        assertEquals("사람 · 1.24m", HomeCameraCaptions.yolo("person", raw))
        assertEquals("사람 · 약 1.24m (추정)", HomeCameraCaptions.yolo("person", full))
        assertEquals("FastSAM 영역 · 약 1.24m (추정)",
            HomeCameraCaptions.fastSam(CameraUnknownObservation.DisplayCandidate(null, full)))
    }

    @Test fun cameraReportsNoDepthOnlyWhenBothCurrentSourcesAreUnusable() {
        val empty = DepthImage16(1, 1, intArrayOf(0))
        val usable = DepthImage16(1, 1, intArrayOf(1_240))
        val cameraTimestamp = 9L
        val snapshot = DepthFrameSnapshot(cameraTimestamp, empty, ConfidenceImage8(1, 1, byteArrayOf(-1)), empty,
            rawDepthTimestampNs = cameraTimestamp, rawConfidenceTimestampNs = cameraTimestamp,
            fullDepthTimestampNs = cameraTimestamp, cameraImageTimestampNs = cameraTimestamp)
        val missing = "카메라 테스트\n거리 데이터 없음"
        assertEquals(missing, HomeCameraCaptions.status(true, snapshot))
        assertEquals(missing, HomeCameraCaptions.status(true, snapshot.copy(fullDepth = usable, fullDepthTimestampNs = 8L)))
        assertEquals(missing, HomeCameraCaptions.status(false, snapshot.copy(rawDepth = usable)))
        assertEquals("카메라 테스트", HomeCameraCaptions.status(true, snapshot.copy(rawDepth = usable)))
        assertEquals("카메라 테스트", HomeCameraCaptions.status(true, snapshot.copy(fullDepth = usable)))
    }

    private fun measured(): TrackedObjectDepth {
        val box = RectNorm(.2f, .3f, .4f, .4f)
        return TrackedObjectDepth(
            frameId = 1_000_000_000L, timestampMs = 1_000L, trackId = "person-1", className = "person",
            detectionConfidence = .85f, bboxNorm = box, polygonNorm = emptyList(), maskAreaNorm = box.area,
            centerNorm = box.center, bottomContactNorm = null, source = DepthSource.ARCORE_RAW_DEPTH,
            zDistanceM = 1.24f, rayDistanceM = 1.24f, groundDistanceM = null, riskDistanceM = 1.24f,
            validSampleCount = 20, validSampleRatio = .8f, depthMedianM = 1.24f, depthP20M = 1.24f, depthIqrM = .05f,
            trend = Trend.STABLE, approachScore = 0f, approachSpeedMps = null, timeToCollisionMs = null,
            confidence = DepthConfidenceBreakdown(1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f),
            userFacing = UserFacingDepth(null, MessageLevel.WARNING, "주의하세요."),
        )
    }
}

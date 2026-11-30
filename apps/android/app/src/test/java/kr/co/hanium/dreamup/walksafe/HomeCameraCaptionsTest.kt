package kr.co.hanium.dreamup.walksafe

import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthConfidenceBreakdown
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.DepthImage16
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.ImageSize
import kr.co.hanium.dreamup.walksafe.depth.LetterboxCoordinateMapper
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.ModelInputTransform
import kr.co.hanium.dreamup.walksafe.depth.MotionContext
import kr.co.hanium.dreamup.walksafe.depth.ObjectDepthRuntimePipeline
import kr.co.hanium.dreamup.walksafe.depth.Point2
import kr.co.hanium.dreamup.walksafe.depth.PredictedDepthEstimate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.Trend
import kr.co.hanium.dreamup.walksafe.depth.UserFacingDepth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun narrowSameCaptureFullDepthCanLabelACameraBoxButAnUnalignedImageCannot() {
        val gate = CameraTestDepthSourceGate()
        val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        val depth = DepthImage16(7, 7, IntArray(49) { 1_500 })
        val mapper = LetterboxCoordinateMapper(
            ModelInputTransform(7, 7, 7, 7, 1f, 0f, 0f), ImageSize(7, 7))
        val detection = DetectionCandidate("person", 1f, RectNorm(0f, 0f, 1f, 1f),
            polygonNorm = listOf(Point2(.01f, .01f), Point2(.99f, .01f), Point2(.99f, .99f), Point2(.01f, .99f)))
        fun output(frame: Long, image: Long, depthImage: Long, captureMs: Long): TrackedObjectDepth? {
            val snapshot = DepthFrameSnapshot(frame, null, null, depth,
                fullDepthTimestampNs = depthImage, cameraImageTimestampNs = image)
            val results = gate.measure(pipeline, snapshot, listOf(detection), mapper, frame, 0, captureMs)
            return cameraTestDepthByDetection(results, frame, 1)?.get(0)
        }
        val fresh = requireNotNull(output(1_000_000_000L, 1_000_400_000L, 1_000_400_000L, 9_100L))
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, fresh.source)
        assertTrue(fresh.validSampleCount in 24..49)
        assertEquals(9_100L, fresh.sourceObservedAtElapsedRealtimeMs)
        assertEquals("사람 · 약 1.50m (추정)", HomeCameraCaptions.yolo("person", fresh))
        val stale = output(1_200_000_000L, 1_200_400_000L, 1_000_400_000L, 9_300L)
        assertEquals("사람", HomeCameraCaptions.yolo("person", stale))
    }

    @Test fun weakerFullDepthDisplaysAnEstimateWithoutCreatingAMetricOutput() {
        val gate = CameraTestDepthSourceGate()
        val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        val depth = DepthImage16(7, 7, IntArray(49) { 1_500 })
        val mapper = LetterboxCoordinateMapper(
            ModelInputTransform(7, 7, 7, 7, 1f, 0f, 0f), ImageSize(7, 7))
        val detection = DetectionCandidate("person", .25f, RectNorm(0f, 0f, 1f, 1f),
            polygonNorm = listOf(Point2(.01f, .01f), Point2(.99f, .01f), Point2(.99f, .99f), Point2(.01f, .99f)))
        val frame = 1_000_000_000L
        val snapshot = DepthFrameSnapshot(frame, null, null, depth,
            fullDepthTimestampNs = frame + 1, cameraImageTimestampNs = frame + 1)
        val estimates = mutableMapOf<Int, Float>()
        val output = gate.measure(pipeline, snapshot, listOf(detection), mapper, frame, 0, 9_100L,
            homeFullEstimates = estimates).single()
        assertNull(output.riskDistanceM)
        assertEquals("사람 · 약 1.50m (추정)", HomeCameraCaptions.yolo("person", output, estimates[0]))
        val next = frame + 200_000_000L
        estimates.clear()
        gate.measure(pipeline, snapshot.copy(frameTimestampNs = next, cameraImageTimestampNs = next + 1),
            listOf(detection), mapper, next, 0, 9_300L, homeFullEstimates = estimates)
        assertTrue(estimates.isEmpty())
    }

    @Test fun lowConfidenceAlignedFullDepthIsStillAnEstimateAndNotARiskDistance() {
        val frame = 1_000_000_000L
        val image = frame + 1
        val depth = DepthImage16(7, 7, IntArray(49) { 1_500 })
        val snapshot = DepthFrameSnapshot(frame, null, null, depth,
            fullDepthTimestampNs = image, cameraImageTimestampNs = image)
        val mapper = LetterboxCoordinateMapper(
            ModelInputTransform(7, 7, 7, 7, 1f, 0f, 0f), ImageSize(7, 7))
        val detection = DetectionCandidate("person", .25f, RectNorm(0f, 0f, 1f, 1f),
            polygonNorm = listOf(Point2(.01f, .01f), Point2(.99f, .01f), Point2(.99f, .99f), Point2(.01f, .99f)))
        val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        val estimates = mutableMapOf<Int, Float>()
        val output = pipeline.processFrozenCapture(snapshot, frame, 1_000L, listOf(detection), mapper, frame,
            MotionContext(motionQuality = .20f, freshnessQuality = .15f), 0, 9_100L,
            sameCaptureOnly = false, captureClockOwner = pipeline, rejections = null,
            homeFullEstimates = estimates).single()
        assertNull(output.riskDistanceM)
        assertEquals("사람 · 약 1.50m (추정)", HomeCameraCaptions.yolo("person", output, estimates[0]))
    }

    @Test fun cameraLabelUsesAssignedDetectionEvenWhenTrackerPreservesAnotherClass() {
        val assigned = measured().copy(className = "passenger_car", source = DepthSource.ARCORE_FULL_DEPTH,
            sourceDetectionIndex = 1)
        val stale = assigned.copy(frameId = assigned.frameId - 1, sourceDetectionIndex = 0)
        val indexed = requireNotNull(cameraTestDepthByDetection(listOf(assigned, stale), assigned.frameId, 2))
        assertNull(indexed[0])
        assertEquals("차량 · 약 1.24m (추정)", HomeCameraCaptions.yolo("truck", indexed[1]))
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

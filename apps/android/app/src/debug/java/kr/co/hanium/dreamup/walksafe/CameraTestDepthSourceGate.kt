package kr.co.hanium.dreamup.walksafe

import kr.co.hanium.dreamup.walksafe.depth.CoordinateMapper
import kr.co.hanium.dreamup.walksafe.depth.DepthMeasurementRejection
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.MotionContext
import kr.co.hanium.dreamup.walksafe.depth.ObjectDepthRuntimePipeline
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth

/** Source-clock gate before the detector-only depth pipeline advances its distance history. */
internal class CameraTestDepthSourceGate {
    private var lastFrameTimestampNs = 0L
    private var lastImageTimestampNs = 0L

    fun measure(
        pipeline: ObjectDepthRuntimePipeline,
        snapshot: DepthFrameSnapshot,
        detections: List<DetectionCandidate>,
        mapper: CoordinateMapper,
        mapperFrameId: Long,
        imageQuarterTurns: Int,
        capturedAtMs: Long,
        rejections: MutableMap<Int, DepthMeasurementRejection>? = null,
        homeFullEstimates: MutableMap<Int, Float>? = null,
    ): List<TrackedObjectDepth> {
        val qualified = qualify(snapshot) ?: return emptyList()
        return pipeline.processFrozenCapture(
            snapshot = qualified, frameId = qualified.frameTimestampNs,
            timestampMs = qualified.frameTimestampNs / 1_000_000L, detections = detections,
            mapper = mapper, mapperFrameId = mapperFrameId, motionContext = MotionContext(),
            imageQuarterTurns = imageQuarterTurns, capturedAtElapsedRealtimeMs = capturedAtMs,
            sameCaptureOnly = false, captureClockOwner = pipeline, rejections = rejections,
            homeFullEstimates = homeFullEstimates,
        )
    }

    private fun qualify(snapshot: DepthFrameSnapshot): DepthFrameSnapshot? {
        val imageTimestamp = snapshot.cameraImageTimestampNs ?: return null
        if (snapshot.frameTimestampNs <= lastFrameTimestampNs || imageTimestamp <= lastImageTimestampNs) return null
        lastFrameTimestampNs = snapshot.frameTimestampNs
        lastImageTimestampNs = imageTimestamp
        // Reprojected Raw may still be displayed diagnostically, but is not another distance
        // observation. A fresh Full image remains usable when Raw is missing or reused.
        val rawFresh = snapshot.hasFreshMetricRawDepth && snapshot.rawConfidenceMatchesRawDepth
        return snapshot.copy(
            rawDepth = snapshot.rawDepth.takeIf { rawFresh },
            rawConfidence = snapshot.rawConfidence.takeIf { rawFresh },
            fullDepth = snapshot.fullDepth.takeIf { snapshot.hasFreshFullDepth },
        )
    }
}

/** Bind through the producer's detection assignment, not a stabilized class name or box equality. */
internal fun cameraTestDepthByDetection(
    outputs: List<TrackedObjectDepth>, frameId: Long, detectionCount: Int,
): Array<TrackedObjectDepth?>? {
    if (outputs.isEmpty()) return null
    val indexed = arrayOfNulls<TrackedObjectDepth>(detectionCount)
    for (output in outputs) {
        val index = output.sourceDetectionIndex ?: continue
        if (output.frameId == frameId && index in indexed.indices) indexed[index] = output
    }
    return indexed
}

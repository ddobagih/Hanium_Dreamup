package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.feedback.AndroidNonMetricObstacleAdvisoryPolicy
import kr.co.hanium.dreamup.walksafe.feedback.NonMetricObstacleAdvisoryAction
import kr.co.hanium.dreamup.walksafe.feedback.DEMO_MEASURED_WARNING_MAX_AGE_MS
import kr.co.hanium.dreamup.walksafe.feedback.confirmedDemoRange
import kr.co.hanium.dreamup.walksafe.feedback.usesMeasuredProximity
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

/** Recognition-only warning evidence. Never adds an invented range or geometry to other features. */
internal class DepthlessVisualObstacleAdvisory {
    val policy = AndroidNonMetricObstacleAdvisoryPolicy()
    private var epoch: WalkRuntimeEpoch? = null
    private var arGeneration = -1L
    private var detectionGeneration = -1
    private var geometryVersion = -1L
    private var acceptedFrameId = 0L

    @Synchronized
    fun observe(
        scope: FramePresentationScope<*>, geometry: Long, snapshot: DetectionSnapshot,
        depth: List<TrackedObjectDepth>, nowMs: Long,
    ): NonMetricObstacleAdvisoryAction? {
        val evidence = snapshot.frameEvidence ?: return null
        val frameId = snapshot.captureFrameId ?: return null
        val captured = snapshot.capturedAtElapsedRealtimeMs ?: return null
        if (snapshot.partial || snapshot.completedAtMs == null || !snapshot.hasImageSize() ||
            evidence.geometryVersion != geometry || evidence.frameId != frameId || frameId <= 0L ||
            snapshot.frameTimestampMs != frameId / 1_000_000L || evidence.frameTimestampMs != snapshot.frameTimestampMs ||
            scope.originalFrameTimestampNs < frameId || scope.originalFrameTimestampNs - frameId > MAX_AGE_MS * 1_000_000L ||
            captured < 0L || captured > scope.elapsedMs || nowMs - captured !in 0L..MAX_AGE_MS ||
            evidence.imageQuarterTurns !in 0..3
        ) return null
        if (epoch != scope.walkEpoch || arGeneration != scope.arGeneration ||
            detectionGeneration != scope.frameGeneration || geometryVersion != geometry
        ) {
            policy.reset()
            epoch = scope.walkEpoch
            arGeneration = scope.arGeneration
            detectionGeneration = scope.frameGeneration
            geometryVersion = geometry
            acceptedFrameId = 0L
        }
        if (frameId <= acceptedFrameId) return null
        acceptedFrameId = frameId
        val unmeasured = snapshot.detections.withIndex().any { (index, candidate) ->
            usesMeasuredProximity(candidate.className) && depth.none { output ->
                output.sourceDetectionIndex == index && output.confirmedDemoRange(nowMs) != null
            }
        }
        return if (unmeasured) policy.reserveRecognition(frameId, captured, nowMs) else null
    }

    private companion object { const val MAX_AGE_MS = DEMO_MEASURED_WARNING_MAX_AGE_MS }
}

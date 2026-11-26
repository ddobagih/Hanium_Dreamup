package kr.co.hanium.dreamup.walksafe.report

import android.graphics.Bitmap
import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import java.io.ByteArrayOutputStream
import kr.co.hanium.dreamup.walksafe.AndroidRiskSelectionPolicy
import kr.co.hanium.dreamup.walksafe.depth.ArCoreFrameProvider
import kr.co.hanium.dreamup.walksafe.depth.CameraImageConsumer
import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.MotionContext
import kr.co.hanium.dreamup.walksafe.depth.ObjectDepthRuntimePipeline
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.toSnapshotAndClose
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.ConflictingStateGrouping
import kr.co.hanium.dreamup.walksafe.inference.OwnedYuvFrame
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualFrameKey
import kr.co.hanium.dreamup.walksafe.navigation.AndroidDetectionSnapshotFrameIdentity
import kr.co.hanium.dreamup.walksafe.navigation.LocalRouteMode
import kr.co.hanium.dreamup.walksafe.navigation.TactileProjectionContext
import kr.co.hanium.dreamup.walksafe.navigation.TactileRouteDecision
import kr.co.hanium.dreamup.walksafe.navigation.TactileRouteGuidanceResult
import kr.co.hanium.dreamup.walksafe.navigation.TactileSnapshotFrameResult
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.ArFrameGeometryFreezer
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.FrameRecognitionAdmission
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.ReportFrameCaptureFacts
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

/** A user-requested still capture. No frame is published to walking, recognition, or feedback. */
internal class StationaryReportCapture(
    private val geometry: ArFrameGeometryFreezer,
    private val elapsedRealtimeMs: () -> Long,
    private val encodeJpeg: (OwnedYuvFrame) -> ByteArray? = ::encodeStationaryReportJpeg,
) {
    class Frozen internal constructor(
        val generation: Int,
        val epoch: WalkRuntimeEpoch,
        internal val key: VisualFrameKey,
        internal val image: OwnedYuvFrame,
        internal val evidence: DetectionFrameEvidence?,
        internal val quarterTurns: Int,
        internal val capturedAtMs: Long,
        internal val reportCaptureFacts: ReportFrameCaptureFacts?,
    ) {
        val geometryVersion: Long get() = key.geometryVersion
    }

    sealed interface Result {
        data class Ready(
            val depth: TrackedObjectDepth,
            val capture: Pair<DetectionSnapshot, TactileSnapshotFrameResult>,
        ) : Result
        data object NoDamage : Result
        data object DepthUnavailable : Result
        data object Unavailable : Result
    }

    /** GL only. Close the CPU image before acquiring depth; nothing native leaves this call. */
    fun freeze(
        frame: Frame,
        provider: ArCoreFrameProvider,
        generation: Int,
        epoch: WalkRuntimeEpoch,
        geometryVersion: Long,
        quarterTurns: Int,
        capturedAtMs: Long,
        capturedAtElapsedRealtimeMs: Long,
        reportCaptureFacts: ReportFrameCaptureFacts? = null,
    ): Frozen? {
        if (quarterTurns !in 0..3 || capturedAtMs <= 0L || !isFresh(capturedAtElapsedRealtimeMs, elapsedRealtimeMs()) ||
            reportCaptureFacts?.let { it.walkEpoch != epoch || it.capturedAtElapsedRealtimeMs != capturedAtElapsedRealtimeMs } == true
        ) return null
        return try {
            val frameId = frame.timestamp
            val packet = provider.acquireRecognitionCameraImageOrNull(frame, CameraImageConsumer.DEPTH) ?: return null
            val cameraTimestampNs: Long
            val native = packet.image
            val image = try {
                cameraTimestampNs = native.timestamp
                // The encoder, detector and AR image-to-depth mapping must use the full sensor image.
                val crop = native.cropRect
                if (crop.left != 0 || crop.top != 0 || crop.right != native.width || crop.bottom != native.height) return null
                OwnedYuvFrame.copyOf(native, crop)
            } finally {
                native.close()
            }
            if (frameId <= 0L || cameraTimestampNs <= 0L) return null
            val key = VisualFrameKey(epoch.recoveryGeneration, frameId, cameraTimestampNs,
                capturedAtElapsedRealtimeMs, geometryVersion)
            val evidence = try {
                val depth = provider.acquireDepthBundle(frame, packet.timestampEvidence).toSnapshotAndClose()
                if (FrameRecognitionAdmission.matchesDepth(cameraTimestampNs, frameId, depth) &&
                    (depth.hasFreshMetricRawDepth || depth.hasFreshFullDepth)
                ) {
                    // Stationary reports use new metric observations, not a reprojected Raw map.
                    // Drop it before choosing mapper dimensions or letting it compete with fresh Full.
                    val currentDepth = if (depth.rawDepth != null && !depth.hasFreshMetricRawDepth) {
                        depth.copy(rawDepth = null, rawConfidence = null,
                            rawDepthTimestampNs = null, rawConfidenceTimestampNs = null)
                    } else depth
                    geometry.createFrozenDepthMapper(frame, frameId, image.width, image.height, currentDepth)?.let { mapper ->
                        DetectionFrameEvidence(frameId, frameId / 1_000_000L, currentDepth, mapper,
                            TactileProjectionContext(frameId, null, null, null, null, null, null, null,
                                capturedAtElapsedRealtimeMs),
                            MotionContext(), navigationActive = false, tmapOnRoute = false, visualFrameKey = key,
                            imageQuarterTurns = quarterTurns, geometryVersion = geometryVersion)
                    }
                } else null
            } catch (_: RuntimeException) {
                // The camera capture can still distinguish "no damage" from missing metric evidence.
                null
            }
            if (frame.timestamp != frameId || frame.camera.trackingState != TrackingState.TRACKING) return null
            Frozen(generation, epoch, key, image, evidence, quarterTurns, capturedAtMs, reportCaptureFacts)
        } catch (_: RuntimeException) {
            null
        }
    }

    /** Existing verified model lane only. [isCurrent] fences request, camera, account and model ownership. */
    fun evaluate(
        frozen: Frozen,
        modelKey: String,
        isCurrent: () -> Boolean,
        infer: (OwnedYuvFrame, Long, Int) -> AndroidDetectionResult,
    ): Result {
        val classIds = AndroidReportCandidatePolicy.REPORT_CLASS_IDS[modelKey] ?: return Result.Unavailable
        val capturedElapsed = frozen.key.capturedAtElapsedRealtimeMs
        val started = elapsedRealtimeMs()
        if (!isCurrent() || !isFresh(capturedElapsed, started)) return Result.Unavailable
        val frameTimestampMs = frozen.key.frameId / 1_000_000L
        val result = infer(frozen.image, frameTimestampMs, frozen.quarterTurns)
        val completed = elapsedRealtimeMs()
        if (!isCurrent() || !isFresh(capturedElapsed, completed) || !result.inferenceCompleted || result.partial) {
            return Result.Unavailable
        }
        var sawDamage = false
        val reportDetections = result.detections.filter { row ->
            if (!AndroidReportCandidatePolicy.isReportableDamageClass(row.className)) return@filter false
            sawDamage = true
            val classId = classIds[row.className] ?: return@filter false
            row.rawYoloClassId == classId && result.detections.none { other ->
                ConflictingStateGrouping.isConflictingStatePair(row.className, row.bboxNorm, other.className, other.bboxNorm)
            }
        }
        if (reportDetections.isEmpty()) return if (sawDamage) Result.Unavailable else Result.NoDamage

        val evidence = frozen.evidence ?: return Result.DepthUnavailable
        val mapper = evidence.depthMapper ?: return Result.DepthUnavailable
        val depth = evidence.depthSnapshot
        if (evidence.visualFrameKey !== frozen.key || evidence.frameId != frozen.key.frameId ||
            !FrameRecognitionAdmission.matchesDepth(frozen.key.cameraTimestampNs, frozen.key.frameId, depth)
        ) return Result.DepthUnavailable
        // A new pipeline per request prevents this still from advancing any walking tracks, and
        // prevents their history or prior depth observations from improving this still's result.
        val outputs = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true).process(
            snapshot = depth, frameId = evidence.frameId, timestampMs = frameTimestampMs,
            detections = reportDetections, mapper = mapper, mapperFrameId = mapper.frameId,
            motionContext = evidence.motionContext, imageQuarterTurns = frozen.quarterTurns,
            capturedAtElapsedRealtimeMs = capturedElapsed,
        )
        val measuredAt = elapsedRealtimeMs()
        val output = AndroidRiskSelectionPolicy.selectReportOutput(outputs.filter { row ->
            row.depthAvailability == DepthAvailability.MEASURED &&
                row.riskDistanceM?.let { it.isFinite() && it > 0f } == true &&
                row.sourceValidUntilElapsedRealtimeMs?.let { measuredAt <= it } == true &&
                when (row.source) {
                    DepthSource.ARCORE_RAW_DEPTH -> depth.hasFreshMetricRawDepth
                    DepthSource.ARCORE_FULL_DEPTH -> depth.hasFreshFullDepth
                    else -> false
                }
        }) ?: return Result.DepthUnavailable
        if (!isCurrent() || !isFresh(capturedElapsed, measuredAt)) return Result.Unavailable
        val jpeg = encodeJpeg(frozen.image)?.takeIf { it.isNotEmpty() } ?: return Result.Unavailable
        val finished = elapsedRealtimeMs()
        if (!isCurrent() || !isFresh(capturedElapsed, finished)) return Result.Unavailable
        if (finished > requireNotNull(output.sourceValidUntilElapsedRealtimeMs)) return Result.DepthUnavailable

        val snapshot = DetectionSnapshot.published(
            result = result.copy(detections = reportDetections),
            identity = AndroidDetectionSnapshotFrameIdentity(evidence.frameId, frameTimestampMs),
            capturedAtMs = frozen.capturedAtMs,
            startedAtMs = frozen.capturedAtMs + (started - capturedElapsed),
            completedAtMs = frozen.capturedAtMs + (completed - capturedElapsed),
            imageWidth = frozen.image.width, imageHeight = frozen.image.height,
            reportImageJpeg = jpeg, frameEvidence = evidence, capturedAtElapsedRealtimeMs = capturedElapsed,
            reportCaptureFacts = frozen.reportCaptureFacts,
        )
        // This is an evidence envelope only. No route policy is evaluated, and no feedback is prepared.
        val capture = snapshot to TactileSnapshotFrameResult(evidence, reportDetections, true,
            TactileRouteGuidanceResult(listOf(output), null, TactileRouteDecision(LocalRouteMode.TMAP, null, "report_only", null)))
        if (AndroidReportCandidatePolicy.frozenFrameCoordinateGateStatus(output, frozen.capturedAtMs, jpeg, capture,
                currentGeometryVersion = { frozen.geometryVersion }) == null
        ) return Result.Unavailable
        return Result.Ready(output, capture)
    }

    private fun isFresh(capturedAt: Long, now: Long): Boolean = capturedAt >= 0L && now >= capturedAt &&
        now - capturedAt <= AndroidReportCandidatePolicy.REPORT_MAX_DETECTION_AGE_MS
}

/** Keep the original sensor orientation since the report box is in sensor coordinates. */
private fun encodeStationaryReportJpeg(frame: OwnedYuvFrame): ByteArray? {
    return try {
        val argb = frame.toArgb()
        val bitmap = Bitmap.createBitmap(argb.pixels, argb.width, argb.height, Bitmap.Config.ARGB_8888)
        try {
            val scale = 320f / maxOf(argb.width, argb.height)
            val outputBitmap = if (scale < 1f) Bitmap.createScaledBitmap(bitmap,
                (argb.width * scale).toInt().coerceAtLeast(1), (argb.height * scale).toInt().coerceAtLeast(1), true) else bitmap
            try {
                ByteArrayOutputStream().use { bytes ->
                    if (outputBitmap.compress(Bitmap.CompressFormat.JPEG, 80, bytes)) bytes.toByteArray() else null
                }
            } finally {
                if (outputBitmap !== bitmap) outputBitmap.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    } catch (_: RuntimeException) {
        null
    }
}

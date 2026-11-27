package kr.co.hanium.dreamup.walksafe.report

import android.graphics.Bitmap
import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import java.io.ByteArrayOutputStream
import kr.co.hanium.dreamup.walksafe.depth.ArCoreFrameProvider
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.ConflictingStateGrouping
import kr.co.hanium.dreamup.walksafe.inference.OwnedYuvFrame
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.ReportFrameCaptureFacts

/** A user-requested still capture. No frame is published to walking, recognition, or feedback. */
internal class StationaryReportCapture(
    private val elapsedRealtimeMs: () -> Long,
    private val encodeJpeg: (OwnedYuvFrame) -> ByteArray? = ::encodeStationaryReportJpeg,
) {
    class Frozen internal constructor(
        internal val frameId: Long,
        internal val image: OwnedYuvFrame,
        internal val quarterTurns: Int,
        internal val capturedAtMs: Long,
        internal val facts: ReportFrameCaptureFacts,
    )

    sealed interface Result {
        data class Ready(
            val frameId: Long,
            val detection: DetectionCandidate,
            val modelKey: String,
            val jpeg: ByteArray,
            val capturedAtMs: Long,
            val facts: ReportFrameCaptureFacts,
        ) : Result
        data object NoDamage : Result
        data object Unavailable : Result
    }

    /** GL only. Freeze just the camera image; no depth is acquired. */
    fun freeze(
        frame: Frame,
        provider: ArCoreFrameProvider,
        quarterTurns: Int,
        capturedAtMs: Long,
        facts: ReportFrameCaptureFacts,
    ): Frozen? {
        if (quarterTurns !in 0..3 || capturedAtMs <= 0L ||
            !isFresh(facts.capturedAtElapsedRealtimeMs, elapsedRealtimeMs()) ||
            frame.camera.trackingState != TrackingState.TRACKING
        ) return null
        return try {
            val frameId = frame.timestamp
            if (frameId <= 0L) return null
            val native = provider.acquireCameraImageOrNull(frame) ?: return null
            val image = try {
                if (native.timestamp <= 0L) return null
                // The JPEG and detector boxes must refer to the same full sensor image.
                val crop = native.cropRect
                if (crop.left != 0 || crop.top != 0 || crop.right != native.width || crop.bottom != native.height) return null
                OwnedYuvFrame.copyOf(native, crop)
            } finally {
                native.close()
            }
            if (frame.timestamp != frameId || frame.camera.trackingState != TrackingState.TRACKING) return null
            Frozen(frameId, image, quarterTurns, capturedAtMs, facts)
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
        val capturedElapsed = frozen.facts.capturedAtElapsedRealtimeMs
        if (!isCurrent() || !isFresh(capturedElapsed, elapsedRealtimeMs())) return Result.Unavailable
        val result = infer(frozen.image, frozen.frameId / 1_000_000L, frozen.quarterTurns)
        val completed = elapsedRealtimeMs()
        if (!isCurrent() || !isFresh(capturedElapsed, completed) || !result.inferenceCompleted || result.partial) {
            return Result.Unavailable
        }
        var sawDamage = false
        var best: DetectionCandidate? = null
        for (row in result.detections) {
            if (!AndroidReportCandidatePolicy.isReportableDamageClass(row.className)) continue
            sawDamage = true
            val classId = classIds[row.className] ?: continue
            val score = row.detectionConfidence
            if (row.rawYoloClassId != classId || !score.isFinite() || score !in 0f..1f ||
                result.detections.any { other ->
                    ConflictingStateGrouping.isConflictingStatePair(row.className, row.bboxNorm, other.className, other.bboxNorm)
                }
            ) continue
            if (best == null || score > best.detectionConfidence) best = row
        }
        if (best == null) return if (sawDamage) Result.Unavailable else Result.NoDamage
        val jpeg = encodeJpeg(frozen.image)?.takeIf { it.isNotEmpty() } ?: return Result.Unavailable
        if (!isCurrent() || !isFresh(capturedElapsed, elapsedRealtimeMs())) return Result.Unavailable
        return Result.Ready(frozen.frameId, best, modelKey, jpeg, frozen.capturedAtMs, frozen.facts)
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

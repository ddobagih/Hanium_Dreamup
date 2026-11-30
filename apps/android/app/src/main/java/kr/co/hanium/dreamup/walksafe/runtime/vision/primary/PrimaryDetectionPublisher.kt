package kr.co.hanium.dreamup.walksafe.runtime.vision.primary

import kr.co.hanium.dreamup.walksafe.inference.NativeDetectorFlight
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.runtime.vision.ObstacleRecognitionLog
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.FrameSynthesisController
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.RecognitionStageReason
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.note
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

internal fun interface PrimaryPublicationAuthority {
    /** Exactly the original epoch-current && camera-environment branch; not a stronger work gate. */
    fun epochAllowsPublication(epoch: WalkRuntimeEpoch): Boolean
}

/** Native/gen/geometry gates plus the same actual frame peer's snapshot/source transaction. */
internal class PrimaryDetectionPublisher(
    private val frameStateLock: Any,
    private val detectorOwner: PrimaryDetectorExecutionOwner,
    private val frameOwner: FrameSynthesisController,
    private val authority: PrimaryPublicationAuthority,
    warningLog: ((String) -> Unit)? = null,
) : PrimarySnapshotPublisher {
    private data class RecognitionScope(val epoch: WalkRuntimeEpoch?, val detector: Int, val camera: Long?,
        val geometry: Long?, val quarterTurns: Int)
    private val recognition = warningLog?.let { ObstacleRecognitionLog(it, "AR") }

    override fun publish(event: PrimarySnapshotPublication): DetectionSnapshot? {
        var stalledFlight: NativeDetectorFlight? = null
        val published = synchronized(frameStateLock) {
            fun reject(reason: RecognitionStageReason): Nothing? {
                if (!event.result.partial && event.result.inferenceCompleted) {
                    detectorOwner.recognitionDiagnostics.note(event.generation.toLong(), reason)
                }
                return null
            }
            if (event.generation != detectorOwner.projection().frameGeneration)
                return@synchronized reject(RecognitionStageReason.PRIMARY_PUBLISH_OWNER_REJECTED)
            if (detectorOwner.nativeWorkBlocked())
                return@synchronized reject(RecognitionStageReason.PRIMARY_PUBLISH_WATCHDOG_REJECTED)
            if (event.frameEvidence.geometryVersion != null && event.frameEvidence.geometryVersion != frameOwner.geometryVersion)
                return@synchronized reject(RecognitionStageReason.PRIMARY_PUBLISH_GEOMETRY_REJECTED)
            if (event.expectedEpoch != null && !authority.epochAllowsPublication(event.expectedEpoch))
                return@synchronized reject(RecognitionStageReason.PRIMARY_PUBLISH_CAMERA_REJECTED)
            val snapshot = DetectionSnapshot.published(event.result, event.identity, event.capturedAtWallTimeMs,
                event.startedAtWallTimeMs, event.completedAtWallTimeMs, event.imageWidth, event.imageHeight,
                event.reportImage, event.frameEvidence, event.capturedAtElapsedRealtimeMs,
                event.reportCaptureFacts?.takeIf { it.walkEpoch == event.expectedEpoch })
            if (event.warningOnly) {
                val epoch = event.expectedEpoch ?: return@synchronized null
                if (event.nativeFlight != null || !event.result.inferenceCompleted) return@synchronized null
                return@synchronized frameOwner.publishLatePrimaryWarning(snapshot, event.generation, epoch)
            }
            fun install() = frameOwner.publishSourceSnapshot(snapshot, event.frameEvidence.visualFrameKey,
                event.visualSourceLease, allowOriginalCaptureOnly = event.allowOriginalCaptureOnly &&
                    event.expectedEpoch != null && event.nativeFlight == null && event.result.inferenceCompleted)
            val flight = event.nativeFlight
            if (flight != null) {
                var installed = false
                if (!detectorOwner.publishNativeIfCurrent(flight) { installed = install() } || !installed) {
                    if (detectorOwner.nativeWorkBlocked()) stalledFlight = flight
                    return@synchronized null
                }
            } else if (!install()) return@synchronized reject(RecognitionStageReason.PRIMARY_PUBLISH_SOURCE_REJECTED)
            frameOwner.detectionSnapshot
        }
        stalledFlight?.let(detectorOwner::requestNativeStall)
        if (!event.warningOnly && !event.result.partial && event.result.inferenceCompleted) {
            val stage = when {
                published == null -> RecognitionStageReason.DISPLAY_FINAL_PUBLISH_REJECTED
                published.originalCaptureOnly -> RecognitionStageReason.DISPLAY_FINAL_ORIGINAL_CAPTURE_ONLY
                published.detections.isEmpty() -> RecognitionStageReason.DISPLAY_FINAL_INSTALLED_EMPTY
                else -> RecognitionStageReason.DISPLAY_FINAL_INSTALLED_NONEMPTY
            }
            detectorOwner.recognitionDiagnostics.note(event.generation.toLong(), stage)
        }
        if (published != null && !published.partial && event.result.inferenceCompleted) {
            recognition?.let { log ->
                val capturedAt = published.capturedAtElapsedRealtimeMs ?: return@let
                val frameId = published.captureFrameId ?: return@let
                val evidence = event.frameEvidence
                val scope = RecognitionScope(event.expectedEpoch, event.generation, evidence.visualFrameKey?.epoch,
                    evidence.geometryVersion, evidence.imageQuarterTurns)
                log.yolo(scope, frameId, capturedAt, published.detections)
            }
        }
        return published
    }
}

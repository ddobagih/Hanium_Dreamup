package kr.co.hanium.dreamup.walksafe.runtime.vision.primary

import kr.co.hanium.dreamup.walksafe.runtime.vision.CausalVisionTrace
import kr.co.hanium.dreamup.walksafe.runtime.vision.ObstacleRecognitionLog
import kr.co.hanium.dreamup.walksafe.runtime.vision.VisionCause
import kr.co.hanium.dreamup.walksafe.runtime.vision.VisionResetOrigin

import kr.co.hanium.dreamup.walksafe.inference.NativeDetectorFlight
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.FrameSynthesisController
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

internal fun interface PrimaryPublicationAuthority {
    /** Exactly the original epoch-current && camera-environment branch; not a stronger work gate. */
    fun epochAllowsPublication(epoch: WalkRuntimeEpoch): Boolean
    fun diagnosticDenial(epoch: WalkRuntimeEpoch): VisionCause? =
        if (epochAllowsPublication(epoch)) null else VisionCause.YOLO_AUTHORITY
}

private data class ArRecognitionScope(
    val epoch: WalkRuntimeEpoch?, val detectorGeneration: Int, val cameraGeneration: Long,
    val geometryVersion: Long?, val quarterTurns: Int,
)

/** Native/gen/geometry gates plus the same actual frame peer's snapshot/source transaction. */
internal class PrimaryDetectionPublisher(
    private val frameStateLock: Any,
    private val detectorOwner: PrimaryDetectorExecutionOwner,
    private val frameOwner: FrameSynthesisController,
    private val authority: PrimaryPublicationAuthority,
    private val causal: CausalVisionTrace? = null,
    warningLog: ((String) -> Unit)? = null,
) : PrimarySnapshotPublisher {
    private val recognition = warningLog?.let { ObstacleRecognitionLog(it, "AR") }

    override fun publish(event: PrimarySnapshotPublication): DetectionSnapshot? {
        var stalledFlight: NativeDetectorFlight? = null
        val published = synchronized(frameStateLock) {
            val trace = causal?.takeIf { event.finalArDisplay }
            val id = trace?.nextId() ?: 0L
            // Additional metadata reads are only immutable inputs or geometry under the existing lock.
            val captureGeometry = event.frameEvidence.geometryVersion
            val arGeneration = event.diagnosticArGeneration
            fun mark(kind: VisionCause, detail: Long = 0) = trace?.record(kind, id, event.generation.toLong(),
                arGeneration, event.visualSourceLease?.diagnosticId ?: 0L, captureGeometry ?: -1L,
                frameOwner.geometryVersion, detail)
            mark(VisionCause.YOLO_ATTEMPT)
            val currentGeneration = detectorOwner.projection().frameGeneration
            if (event.generation != currentGeneration) {
                mark(VisionCause.YOLO_GENERATION, currentGeneration.toLong()); return@synchronized null
            }
            if (detectorOwner.nativeWorkBlocked()) { mark(VisionCause.YOLO_NATIVE_BLOCKED); return@synchronized null }
            if (captureGeometry != null && captureGeometry != frameOwner.geometryVersion) {
                mark(VisionCause.YOLO_GEOMETRY); return@synchronized null
            }
            if (event.expectedEpoch != null) {
                if (trace == null) {
                    if (!authority.epochAllowsPublication(event.expectedEpoch)) return@synchronized null
                } else {
                    val denial = authority.diagnosticDenial(event.expectedEpoch)
                    if (denial != null) { mark(denial); return@synchronized null }
                }
            }
            val snapshot = DetectionSnapshot.published(event.result, event.identity, event.capturedAtWallTimeMs,
                event.startedAtWallTimeMs, event.completedAtWallTimeMs, event.imageWidth, event.imageHeight,
                event.reportImage, event.frameEvidence, event.capturedAtElapsedRealtimeMs,
                event.reportCaptureFacts?.takeIf { it.walkEpoch == event.expectedEpoch })
            fun install() = frameOwner.publishSourceSnapshot(snapshot, event.frameEvidence.visualFrameKey,
                event.visualSourceLease, id)
            val flight = event.nativeFlight
            if (flight != null) {
                var installed = false
                if (!detectorOwner.publishNativeIfCurrent(flight) { installed = install() } || !installed) {
                    if (detectorOwner.nativeWorkBlocked()) stalledFlight = flight
                    return@synchronized null
                }
            } else if (!install()) { mark(VisionCause.YOLO_SOURCE_REJECTED); return@synchronized null }
            mark(VisionCause.YOLO_INSTALLED)
            snapshot
        }
        stalledFlight?.let(detectorOwner::requestNativeStall)
        if (published != null && !published.partial && event.finalArDisplay) {
            recognition?.let { log ->
                val capturedAt = published.capturedAtElapsedRealtimeMs ?: return@let
                val frameId = published.captureFrameId ?: return@let
                val scope = ArRecognitionScope(event.expectedEpoch, event.generation, event.diagnosticArGeneration,
                    event.frameEvidence.geometryVersion, event.frameEvidence.imageQuarterTurns)
                log.yolo(scope, frameId, capturedAt, published.detections)
            }
        }
        return published
    }
}

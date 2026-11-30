package kr.co.hanium.dreamup.walksafe.runtime.vision.primary

import java.nio.ByteBuffer
import kr.co.hanium.dreamup.walksafe.device.AndroidLocalTactileTier
import kr.co.hanium.dreamup.walksafe.device.CameraFrameQualityObservation
import kr.co.hanium.dreamup.walksafe.feedback.NonMetricAdvisoryGate
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.DetectorRuntimeFailureAction
import kr.co.hanium.dreamup.walksafe.inference.DetectorRuntimeSupervisor
import kr.co.hanium.dreamup.walksafe.inference.DetectorWorkClaim
import kr.co.hanium.dreamup.walksafe.inference.DetectorValidOutputExpired
import kr.co.hanium.dreamup.walksafe.inference.InferencePacingTicket
import kr.co.hanium.dreamup.walksafe.runtime.camera.CameraFallbackBoxProjection
import kr.co.hanium.dreamup.walksafe.runtime.camera.CameraFallbackFrameCapture
import kr.co.hanium.dreamup.walksafe.runtime.vision.ObstacleRecognitionLog
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.RecognitionStageReason
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.note

internal interface PrimaryFallbackWorkAuthority<R> {
    fun obstacleFeatureEnabled(): Boolean
    fun captureIsCurrent(epoch: WalkRuntimeEpoch, fallbackGeneration: Int): Boolean
    fun captureDeliveryOwner(): R
    fun cameraOutputsAllowed(): Boolean
    fun completionIsCurrent(epoch: WalkRuntimeEpoch, fallbackGeneration: Int,
        deliveryOwner: R, detectorGeneration: Int): Boolean
    fun advisoryGate(nowElapsedRealtimeMs: Long): NonMetricAdvisoryGate
    fun tactileTier(gate: NonMetricAdvisoryGate): AndroidLocalTactileTier
}

internal interface PrimaryFallbackFrameObservation : PrimaryCameraWorkQuality {
    fun load(timestampNs: Long, observedAtElapsedRealtimeMs: Long)
    fun luma(epoch: WalkRuntimeEpoch, observedAtElapsedRealtimeMs: Long,
        width: Int, height: Int, bytes: ByteBuffer?, rowStride: Int?, pixelStride: Int?): CameraFrameQualityObservation?
}

internal interface PrimaryFallbackRecording<R> {
    fun analyzed(epoch: WalkRuntimeEpoch, fallbackGeneration: Int, deliveryOwner: R)
    fun completed(event: PrimaryCompletedInference)
    fun sample(result: AndroidDetectionResult, tier: AndroidLocalTactileTier,
        gate: NonMetricAdvisoryGate, observedAtElapsedRealtimeMs: Long)
    fun observeAdvisory(epoch: WalkRuntimeEpoch, fallbackGeneration: Int, deliveryOwner: R,
        detectorGeneration: Int, result: AndroidDetectionResult, gate: NonMetricAdvisoryGate,
        frameId: Long, observedAtMs: Long)
    fun recognitionDisplayGeneration(): Long? = null
    fun recognition(result: AndroidDetectionResult, projection: CameraFallbackBoxProjection?,
        observedAtMs: Long, displayGeneration: Long, sourceIsCurrent: () -> Boolean) {}
}

/** Owns the actual CameraX analysis body, including all early returns and source close/finally. */
internal class PrimaryCameraFallbackDetectorWorker<R>(
    private val detectorOwner: PrimaryDetectorExecutionOwner,
    private val invocationWorker: PrimaryDetectorInvocationWorker,
    private val authority: PrimaryFallbackWorkAuthority<R>,
    private val observation: PrimaryFallbackFrameObservation,
    private val supervisor: DetectorRuntimeSupervisor,
    private val timing: PrimaryDetectorTimingEffects,
    private val recording: PrimaryFallbackRecording<R>,
    private val completion: PrimaryWorkCompletion,
    private val elapsedRealtimeMs: () -> Long,
    warningLog: ((String) -> Unit)? = null,
) {
    private data class RecognitionScope(val epoch: WalkRuntimeEpoch, val camera: Int, val detector: Int, val quarterTurns: Int)
    private val recognition = warningLog?.let { ObstacleRecognitionLog(it, "CAMERAX") }

    fun analyze(frameCapture: CameraFallbackFrameCapture, expectedEpoch: WalkRuntimeEpoch,
        fallbackGeneration: Int) {
        var pacingTicket: InferencePacingTicket? = null
        var invocation: PrimaryDetectorInvocation? = null
        var freshOutput = false
        val timestampNs = frameCapture.imageTimestampNs
        val quarterTurns = frameCapture.imageQuarterTurns
        fun denied(reason: RecognitionStageReason) {
            detectorOwner.recognitionDiagnostics.note(detectorOwner.projection().frameGeneration.toLong(), reason)
        }
        try {
            if (!authority.obstacleFeatureEnabled()) { denied(RecognitionStageReason.PRIMARY_FEATURE); return }
            val now = elapsedRealtimeMs()
            if (!authority.captureIsCurrent(expectedEpoch, fallbackGeneration)) { denied(RecognitionStageReason.CAPTURE_MISMATCH); return }
            val sourceAt = frameCapture.analyzerQueuedAtElapsedMs ?: now
            if (sourceAt !in 0L..now) return
            observation.load(frameCapture.imageTimestampNs, sourceAt)
            val ticket = detectorOwner.tryStartWork(now) ?: return
            pacingTicket = ticket
            val deliveryOwner = authority.captureDeliveryOwner()
            val detectorGeneration = detectorOwner.projection().frameGeneration
            if (!frameCapture.hasImage()) { denied(RecognitionStageReason.PRIMARY_INPUT); return }
            val quality = frameCapture.inspectLuma { bytes, rowStride, pixelStride ->
                observation.luma(expectedEpoch, sourceAt, frameCapture.width, frameCapture.height,
                    bytes, rowStride, pixelStride)
            } ?: run { denied(RecognitionStageReason.CAMERA_DENIED); return }
            if (!authority.cameraOutputsAllowed()) { denied(RecognitionStageReason.CAMERA_DENIED); return }
            val displayGeneration = recording.recognitionDisplayGeneration()
            val projection = if (displayGeneration == null) null else frameCapture.captureBoxProjection()
            val prepared = invocationWorker.prepare(PrimaryInvocationRequest(expectedEpoch, detectorGeneration,
                ticket, sourceAt, now, now, timestampNs / NANOS_PER_MILLISECOND, quarterTurns, quality,
                observation.approvedProfile()))
            invocation = prepared
            invocationWorker.invoke(prepared, { frameCapture.copyOwnedInputAndClose()?.cameraFrame }, null,
                onNativeOutput = { output ->
                    val decision = supervisor.onDetectorOutput(DetectorWorkClaim(detectorGeneration, expectedEpoch, ticket),
                        output.result, sourceAt, output.completedAtElapsedRealtimeMs)
                    freshOutput = decision.freshOutputAccepted
                    decision.action == DetectorRuntimeFailureAction.SAFE_STOP
                }, onRuntimeFailure = { timing.failure(it, detectorGeneration, expectedEpoch) })
            val observed = prepared.observe()
            if (observed.admission?.detectorInvocationAllowed != true) { denied(RecognitionStageReason.CAMERA_DENIED); return }
            if (observed.detectorOutputExpired) {
                timing.failure(DetectorValidOutputExpired(), detectorGeneration, expectedEpoch)
                return
            }
            if (!observed.result.inferenceCompleted) { denied(RecognitionStageReason.PRIMARY_NATIVE_FAILURE); return }
            if (!freshOutput) { denied(RecognitionStageReason.DISPLAY_FINAL_EXPIRED); return }
            prepared.preferReportedInferenceDuration()
            if (observed.detectorSucceeded) {
                val at = elapsedRealtimeMs()
                if (!timing.observe(expectedEpoch, sourceAt, at,
                        observed.result.timing.totalMs ?: (at - observed.detectorStartedAtElapsedRealtimeMs))) return
            }
            if (!authority.completionIsCurrent(expectedEpoch, fallbackGeneration, deliveryOwner, detectorGeneration)) {
                denied(RecognitionStageReason.GENERATION_RETIRED)
                return
            }
            if (observed.detectorSucceeded) {
                recognition?.yolo(RecognitionScope(expectedEpoch, fallbackGeneration, detectorGeneration, quarterTurns),
                    timestampNs, sourceAt, observed.result.detections)
                recording.analyzed(expectedEpoch, fallbackGeneration, deliveryOwner)
                recording.completed(PrimaryCompletedInference(expectedEpoch, observed.result,
                    observed.result.timing.totalMs ?: (elapsedRealtimeMs() - observed.detectorStartedAtElapsedRealtimeMs).coerceAtLeast(0L)))
            }
            val gate = authority.advisoryGate(elapsedRealtimeMs())
            val tier = authority.tactileTier(gate)
            if (observed.detectorSucceeded) {
                recording.sample(observed.result, tier, gate, sourceAt)
                recording.observeAdvisory(expectedEpoch, fallbackGeneration, deliveryOwner, detectorGeneration,
                    observed.result, gate, timestampNs, sourceAt)
                if (displayGeneration != null) recording.recognition(observed.result, projection,
                    sourceAt, displayGeneration) {
                    authority.completionIsCurrent(expectedEpoch, fallbackGeneration, deliveryOwner, detectorGeneration)
                }
            }
        } finally {
            try { frameCapture.close() } finally {
                pacingTicket?.let { ticket ->
                    val observed = invocation?.observe()
                    completion.finish(ticket, observed?.detectorInvoked == true,
                        observed?.inferenceDurationMs, freshOutput)
                }
            }
        }
    }

    private companion object { const val NANOS_PER_MILLISECOND = 1_000_000L }
}

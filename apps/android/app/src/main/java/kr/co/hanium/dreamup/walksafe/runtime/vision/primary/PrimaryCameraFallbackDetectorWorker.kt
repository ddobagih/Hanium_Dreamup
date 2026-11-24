package kr.co.hanium.dreamup.walksafe.runtime.vision.primary

import java.nio.ByteBuffer
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.device.AndroidLocalTactileTier
import kr.co.hanium.dreamup.walksafe.device.CameraFrameQualityObservation
import kr.co.hanium.dreamup.walksafe.feedback.AndroidNonMetricObstacleAdvisoryPolicy
import kr.co.hanium.dreamup.walksafe.feedback.NonMetricAdvisoryGate
import kr.co.hanium.dreamup.walksafe.feedback.NonMetricObstacleAdvisoryAction
import kr.co.hanium.dreamup.walksafe.feedback.usesMeasuredProximity
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.DetectorRuntimeFailureAction
import kr.co.hanium.dreamup.walksafe.inference.DetectorRuntimeSupervisor
import kr.co.hanium.dreamup.walksafe.inference.DetectorWorkClaim
import kr.co.hanium.dreamup.walksafe.inference.DetectorValidOutputExpired
import kr.co.hanium.dreamup.walksafe.inference.InferencePacingTicket
import kr.co.hanium.dreamup.walksafe.runtime.camera.CameraFallbackBoxProjection
import kr.co.hanium.dreamup.walksafe.runtime.camera.CameraFallbackFrameCapture
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.runtime.vision.ObstacleRecognitionLog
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
    fun controlledSourceActive(): Boolean = false
    fun controlledSource(result: AndroidDetectionResult, timestampNs: Long, capturedAtElapsedRealtimeMs: Long) {}
    fun analyzed(epoch: WalkRuntimeEpoch, fallbackGeneration: Int, deliveryOwner: R)
    fun completed(event: PrimaryCompletedInference)
    fun sample(result: AndroidDetectionResult, tier: AndroidLocalTactileTier,
        gate: NonMetricAdvisoryGate, observedAtElapsedRealtimeMs: Long)
    fun recognitionDisplayGeneration(): Long? = null
    fun recognition(result: AndroidDetectionResult, projection: CameraFallbackBoxProjection?,
        observedAtMs: Long, epoch: WalkRuntimeEpoch, fallbackGeneration: Int, displayGeneration: Long) {}
}

internal fun interface PrimaryFallbackPresentation<R> {
    fun advisory(action: NonMetricObstacleAdvisoryAction, epoch: WalkRuntimeEpoch,
        fallbackGeneration: Int, deliveryOwner: R)
}

private data class CameraXRecognitionScope(
    val epoch: WalkRuntimeEpoch, val cameraGeneration: Int, val detectorGeneration: Int, val quarterTurns: Int,
)

/** Owns the actual CameraX analysis body, including all early returns and source close/finally. */
internal class PrimaryCameraFallbackDetectorWorker<R>(
    private val detectorOwner: PrimaryDetectorExecutionOwner,
    private val invocationWorker: PrimaryDetectorInvocationWorker,
    private val authority: PrimaryFallbackWorkAuthority<R>,
    private val observation: PrimaryFallbackFrameObservation,
    private val supervisor: DetectorRuntimeSupervisor,
    private val timing: PrimaryDetectorTimingEffects,
    private val recording: PrimaryFallbackRecording<R>,
    private val advisoryPolicy: AndroidNonMetricObstacleAdvisoryPolicy,
    private val completion: PrimaryWorkCompletion,
    private val presentation: PrimaryFallbackPresentation<R>,
    private val mainDispatcher: (() -> Unit) -> Unit,
    private val elapsedRealtimeMs: () -> Long,
    warningLog: ((String) -> Unit)? = null,
) {
    private val recognitionLog = warningLog?.let { ObstacleRecognitionLog(it, "CAMERAX") }

    fun analyze(frameCapture: CameraFallbackFrameCapture, expectedEpoch: WalkRuntimeEpoch,
        fallbackGeneration: Int) {
        var pacingTicket: InferencePacingTicket? = null
        var invocation: PrimaryDetectorInvocation? = null
        val timestampNs = frameCapture.imageTimestampNs
        val quarterTurns = frameCapture.imageQuarterTurns
        fun denied(reason: RecognitionStageReason) {
            detectorOwner.recognitionDiagnostics.note(detectorOwner.projection().frameGeneration.toLong(), reason)
        }
        try {
            if (!authority.obstacleFeatureEnabled()) { denied(RecognitionStageReason.PRIMARY_FEATURE); return }
            val now = elapsedRealtimeMs()
            if (!authority.captureIsCurrent(expectedEpoch, fallbackGeneration)) { denied(RecognitionStageReason.CAPTURE_MISMATCH); return }
            observation.load(frameCapture.imageTimestampNs, now)
            val ticket = detectorOwner.tryStartWork(now) ?: return
            pacingTicket = ticket
            val deliveryOwner = authority.captureDeliveryOwner()
            val detectorGeneration = detectorOwner.projection().frameGeneration
            if (!frameCapture.hasImage()) { denied(RecognitionStageReason.PRIMARY_INPUT); return }
            val quality = frameCapture.inspectLuma { bytes, rowStride, pixelStride ->
                observation.luma(expectedEpoch, now, frameCapture.width, frameCapture.height,
                    bytes, rowStride, pixelStride)
            } ?: run { denied(RecognitionStageReason.CAMERA_DENIED); return }
            if (!authority.cameraOutputsAllowed()) { denied(RecognitionStageReason.CAMERA_DENIED); return }
            val displayGeneration = recording.recognitionDisplayGeneration()
            val projection = if (displayGeneration == null) null else frameCapture.captureBoxProjection()
            val prepared = invocationWorker.prepare(PrimaryInvocationRequest(expectedEpoch, detectorGeneration,
                ticket, now, now, now, timestampNs / NANOS_PER_MILLISECOND, quarterTurns, quality,
                observation.approvedProfile()))
            invocation = prepared
            invocationWorker.invoke(prepared, { frameCapture.copyOwnedInputAndClose()?.cameraFrame }, null,
                onNativeOutput = { output ->
                    supervisor.onDetectorOutput(DetectorWorkClaim(detectorGeneration, expectedEpoch, ticket),
                        output.result, now, output.completedAtElapsedRealtimeMs)
                        .let { if (kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK) !it.freshOutputAccepted
                            else it.action == DetectorRuntimeFailureAction.SAFE_STOP }
                }, onRuntimeFailure = { timing.failure(it, detectorGeneration, expectedEpoch) })
            val observed = prepared.observe()
            if (observed.admission?.detectorInvocationAllowed != true) { denied(RecognitionStageReason.CAMERA_DENIED); return }
            // Opted-in mock distance has its own capture-age budget. Normal outputs still stop below.
            if (kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK && observed.detectorSucceeded &&
                recording.controlledSourceActive() &&
                authority.completionIsCurrent(expectedEpoch, fallbackGeneration, deliveryOwner, detectorGeneration)) {
                recording.controlledSource(observed.result, timestampNs, now)
            }
            if (observed.detectorOutputExpired) {
                if (!kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK)
                    timing.failure(DetectorValidOutputExpired(), detectorGeneration, expectedEpoch)
                else timing.outputUnavailable(detectorGeneration, expectedEpoch)
                return
            }
            if (!observed.result.inferenceCompleted) { denied(RecognitionStageReason.PRIMARY_NATIVE_FAILURE); return }
            prepared.preferReportedInferenceDuration()
            if (observed.detectorSucceeded) {
                val at = elapsedRealtimeMs()
                if (!timing.observe(expectedEpoch, now, at,
                        observed.result.timing.totalMs ?: (at - observed.detectorStartedAtElapsedRealtimeMs))) return
            }
            if (!authority.completionIsCurrent(expectedEpoch, fallbackGeneration, deliveryOwner, detectorGeneration)) { denied(RecognitionStageReason.GENERATION_RETIRED); return }
            if (observed.detectorSucceeded) {
                recognitionLog?.yolo(CameraXRecognitionScope(expectedEpoch, fallbackGeneration, detectorGeneration,
                    quarterTurns), timestampNs, now, observed.result.detections)
                recording.analyzed(expectedEpoch, fallbackGeneration, deliveryOwner)
                recording.completed(PrimaryCompletedInference(expectedEpoch, observed.result,
                    observed.result.timing.totalMs ?: (elapsedRealtimeMs() - observed.detectorStartedAtElapsedRealtimeMs).coerceAtLeast(0L)))
            }
            val gate = authority.advisoryGate(elapsedRealtimeMs())
            val tier = authority.tactileTier(gate)
            if (observed.detectorSucceeded) {
                recording.sample(observed.result, tier, gate, now)
                if (displayGeneration != null) recording.recognition(observed.result, projection,
                    now, expectedEpoch, fallbackGeneration, displayGeneration)
            }
            val demo = BuildConfig.NO_DEVICE_CHECK
            val action = if (demo) {
                if (observed.detectorSucceeded && gate.cameraPermissionGranted && gate.cameraFallbackRunning &&
                    gate.detectorAvailable && observed.result.detections.any { usesMeasuredProximity(it.className) })
                    advisoryPolicy.reserveRecognition(timestampNs, now, elapsedRealtimeMs()) else null
            } else advisoryPolicy.evaluate(observed.result.detections, gate, timestampNs, now)
            if (!authority.completionIsCurrent(expectedEpoch, fallbackGeneration, deliveryOwner, detectorGeneration)) {
                advisoryPolicy.reset()
                return
            }
            if ((demo || tier == AndroidLocalTactileTier.CAMERA_IMU_NON_METRIC) && action != null) mainDispatcher {
                presentation.advisory(action, expectedEpoch, fallbackGeneration, deliveryOwner)
            }
        } finally {
            try { frameCapture.close() } finally {
                pacingTicket?.let { ticket ->
                    val observed = invocation?.observe()
                    completion.finish(ticket, observed?.detectorInvoked == true,
                        observed?.inferenceDurationMs, observed?.detectorSucceeded == true)
                }
            }
        }
    }

    private companion object { const val NANOS_PER_MILLISECOND = 1_000_000L }
}

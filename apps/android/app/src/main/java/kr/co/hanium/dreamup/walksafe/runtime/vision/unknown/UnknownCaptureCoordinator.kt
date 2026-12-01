package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownLumaFrameQueue
import kr.co.hanium.dreamup.walksafe.navigation.TactileMaskCaptureJoin
import kr.co.hanium.dreamup.walksafe.navigation.TactileMaskCaptureBundle
import kr.co.hanium.dreamup.walksafe.inference.RuntimeLoadCompletion
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingConfig
import kr.co.hanium.dreamup.walksafe.inference.tracking.UnknownMaterialPointTracker
import kr.co.hanium.dreamup.walksafe.inference.tracking.UnknownMaterialPointCaptureLease
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.FastSamDecoder
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import kr.co.hanium.dreamup.walksafe.device.CameraDetectorAdmissionPolicy
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.inference.TactileSemanticCapture
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.AdaptiveInferencePacingPolicy
import kr.co.hanium.dreamup.walksafe.inference.AUXILIARY_LOAD_RECOVERY_INTERVAL_MS
import kr.co.hanium.dreamup.walksafe.inference.AuxiliaryInferenceAdmission
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.GroupedSamDisplay
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.GroupedSamJoin
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.GroupedSamLane
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.GroupedSamPanel
import kr.co.hanium.dreamup.walksafe.runtime.vision.ObstacleRecognitionLog
import kr.co.hanium.dreamup.walksafe.runtime.vision.loggedDistanceConfidence
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.UnknownRuntimeAttachment
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackBatch
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.DEMO_MEASURED_WARNING_MAX_AGE_MS
import kr.co.hanium.dreamup.walksafe.feedback.checkedObstacleFeedbackAllowed
import kr.co.hanium.dreamup.walksafe.feedback.PROXIMITY_WARNING_MESSAGE
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.RecognitionStageDiagnostics
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.RecognitionStageReason
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.note
import kr.co.hanium.dreamup.walksafe.CameraUnknownObservation
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownDepthFrameResult
import kr.co.hanium.dreamup.walksafe.depth.unknown.sameCapture
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownObjectDepthPipeline
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

internal class UnknownCaptureCoordinator(
    private val frameStateLock: Any,
    private val detectorExecutor: Executor,
    private val mainDispatcher: (() -> Unit) -> Unit,
    private val scopeReader: UnknownCaptureScopeReader,
    private val clock: UnknownCaptureClock,
    private val observer: UnknownCaptureObserver,
    private val services: UnknownRuntimeServiceOwner,
    private val diagnostics: RecognitionStageDiagnostics = RecognitionStageDiagnostics.NONE,
    private val warningLog: ((String) -> Unit)? = null,
    private val exactCaptureProximity: Boolean = false,
    private val groupedSamPanel: () -> GroupedSamPanel? = { null },
    private val loadRecoveryIntervalMs: Long = AUXILIARY_LOAD_RECOVERY_INTERVAL_MS,
    private val detectionInFlight: () -> Boolean,
) {
    private val recognitionLog = warningLog?.let { ObstacleRecognitionLog(it, "AR") }
    private val groupedLane = GroupedSamLane(clock::elapsedRealtimeNanos)

    fun groupedSamDisplay(panel: Long, cameraTimestampNs: Long): GroupedSamDisplay? =
        groupedLane.display(panel, cameraTimestampNs)

    fun clearGroupedSamPanel() = synchronized(frameStateLock) {
        unknownProcessingContext?.grouped?.join?.retire()
        unknownProcessingContext?.grouped = null
        unknownProcessingContext?.recognitionDistances = null
        groupedLane.clear()
    }
    @Volatile private var unknownFrameCopyOwner: UnknownFrameCopyClaim? = null
    @Volatile private var physicalFrameCopyOwner: UnknownFrameCopyClaim? = null
    @Volatile private var recoveryClaim: UnknownFrameCopyClaim? = null
    private var lastAuxiliaryClaimAtMs = -1L // frameStateLock
    @Volatile private var unknownProcessingContext: UnknownProcessingContext? = null
    @Volatile private var latestUnknownFeedback: UnknownFeedbackObservation? = null
    private var unknownRuntimeStatus: String
        get() = services.status
        set(value) { services.reportCaptureStatus(value) }
    private val unknownContextSequence = AtomicLong(0L)
    private val unknownRuntimeService get() = services.currentService
    private val isActivityForeground get() = scopeReader.runtime().foreground
    private val detectorClosing get() = scopeReader.runtime().detectorClosing
    private val detectorLoadGeneration get() = scopeReader.runtime().modelGeneration
    private val visualGeometryVersion get() = scopeReader.runtime().geometryVersion
    private val arSessionGeneration get() = scopeReader.runtime().arGeneration
    private val feedbackLifecycleGeneration get() = scopeReader.runtime().feedbackLifecycleGeneration
    private val reportRuntimeConfig get() = scopeReader.runtime().runtimeConfig
    private val latestInferenceThermalThrottled get() = scopeReader.execution().thermalThrottled
    private val latestUnknownLoadObservation get() = services.latestLoadObservation
    private val activeCameraFrameQualityProfile get() = scopeReader.cameraProfile()
    val status: String get() = unknownRuntimeStatus
    val frameCopyInFlight: Boolean get() = unknownFrameCopyOwner != null
    val blocksPrimaryAdmission: Boolean get() = frameCopyInFlight || physicalFrameCopyOwner != null ||
        recoveryClaim?.let { !it.consumerHasDrained } == true
    private val callbackMaxAgeMs
        get() = if (exactCaptureProximity) MAX_HISTORICAL_SAM_AGE_MS else MAX_DEPTH_DETECTION_SOURCE_AGE_MS

    private fun note(reason: RecognitionStageReason, generation: Int? = null) {
        if (diagnostics !== RecognitionStageDiagnostics.NONE)
            diagnostics.note((generation ?: scopeReader.runtime().detectorGeneration).toLong(), reason)
    }

    /** Count only: this is neither current-frame geometry nor measured warning authority. */
    data class HistoricalSamDisplay(val capturedAtElapsedRealtimeMs: Long, val maskCount: Int)

    private data class HistoricalSamObservation(val modelGeneration: Long, val geometryVersion: Long,
        val display: HistoricalSamDisplay)

    private data class SamRecognitionDistances(val panel: Long, val model: Long, val geometry: Long,
        val feedbackGeneration: Int, val frame: GuidanceRecognitionDisplay.Frame)

    fun recognitionDistances(panel: Long, nowMs: Long): List<GuidanceRecognitionDisplay.Item> {
        val context = unknownProcessingContext ?: return emptyList()
        val observation = context.recognitionDistances ?: return emptyList()
        val runtime = scopeReader.runtime()
        return if (observation.panel == panel && runtime.modelGeneration == observation.model &&
            runtime.geometryVersion == observation.geometry && runtime.feedbackLifecycleGeneration == observation.feedbackGeneration &&
            isUnknownCaptureOwnerCurrent(context)
        ) observation.frame.visibleItems(nowMs).filter { it.hasDistance(nowMs) } else emptyList()
    }

    fun historicalSamDisplay(): HistoricalSamDisplay? {
        val context = unknownProcessingContext ?: return null
        val observation = context.historicalSam ?: return null
        val scope = scopeReader.runtime()
        return observation.display.takeIf {
            clock.elapsedRealtimeMs() - it.capturedAtElapsedRealtimeMs in 0L..MAX_HISTORICAL_SAM_AGE_MS &&
                scope.epoch == context.walkEpoch && scope.geometryVersion == observation.geometryVersion &&
                scope.modelGeneration == observation.modelGeneration && isUnknownCaptureOwnerCurrent(context)
        }
    }

    fun feedbackTrackIsCurrent(trackId: String): Boolean =
        if (trackId.startsWith("unknown:")) unknownProcessingContext?.let { context ->
            trackId.startsWith("unknown:${context.identity}:") && isUnknownContextCurrent(context)
        } == true else true

    private fun isCurrentFrameGeneration(generation: Int, epoch: WalkRuntimeEpoch): Boolean =
        scopeReader.ownsFrame(generation, epoch)
    private fun currentRuntimeMetricOutputAllowsWork(arGeneration: Long): Boolean =
        scopeReader.metricOutputAllowsWork(arGeneration)
    private fun runtimeRecognitionMatchesDepth(cameraTimestampNs: Long?, frameId: Long, snapshot: DepthFrameSnapshot): Boolean =
        cameraTimestampNs != null && cameraTimestampNs > 0L && frameId > 0L &&
            snapshot.frameTimestampNs == frameId && snapshot.cameraImageTimestampNs == cameraTimestampNs
    fun invalidateUnknownObjectObservations() = invalidateUnknownObjectObservations(mainDispatcher)


    /** Each service/camera/walk lease owns its history; a late callback can only mutate its old copy. */
    private class UnknownProcessingContext(
        val identity: Long,
        val service: FastSamRuntimeService<UnknownRuntimeAttachment>,
        val detectorGeneration: Int,
        val walkEpoch: WalkRuntimeEpoch,
        val arSessionGeneration: Long,
        val geometryId: String,
        val imageQuarterTurns: Int,
        stepLengthM: Float,
        clock: UnknownCaptureClock,
        minimumIntervalMs: Long?,
        exactCaptureProximity: Boolean,
    ) {
        val pipeline = UnknownObjectDepthPipeline(
            maximumSourceAgeMs = MAX_DEPTH_DETECTION_SOURCE_AGE_MS,
            elapsedRealtimeMs = clock::elapsedRealtimeMs,
            exactCaptureProximity = exactCaptureProximity,
        ).also { it.setUserStepLength(stepLengthM) }
        // Late results cannot alter the checked tracker history or checked region retention.
        val lateWarningPipeline = if (exactCaptureProximity) UnknownObjectDepthPipeline(
            elapsedRealtimeMs = clock::elapsedRealtimeMs,
            maximumSourceAgeMs = DEMO_MEASURED_WARNING_MAX_AGE_MS,
            exactCaptureProximity = true,
        ) else null
        val materialPointTrackingConfig = VisualTrackingConfig()
        val materialPointTracker = UnknownMaterialPointTracker(materialPointTrackingConfig)
        val frameQueue = UnknownLumaFrameQueue<UnknownQueuedLumaFrame>(materialPointTrackingConfig.maxHistoryFrames)
        val feedback = UnknownObjectFeedbackPolicy(stepLengthM)
        val pacing = AdaptiveInferencePacingPolicy(MAX_DEPTH_DETECTION_SOURCE_AGE_MS).also { pacing ->
            minimumIntervalMs?.let(pacing::configureMinimumInterval)
        }
        @Volatile var activeAttempt: UnknownCaptureAttempt? = null
        var tactileJoin: UnknownTactileJoin? = null
        @Volatile var grouped: GroupedCapture? = null
        @Volatile var historicalSam: HistoricalSamObservation? = null
        @Volatile var recognitionDistances: SamRecognitionDistances? = null
    }

    private data class UnknownTactileJoin(
        val context: UnknownProcessingContext,
        val processingLease: UnknownCaptureProcessingLease,
        val modelGeneration: Long,
        val captureLease: UnknownMaterialPointCaptureLease,
        val capture: TactileMaskCaptureJoin,
        val geometryVersion: Long,
    )

    private class GroupedCapture(val panel: GroupedSamPanel, val join: GroupedSamJoin, val current: () -> Boolean)

    private data class UnknownFrameAttachment(
        val context: UnknownProcessingContext,
        val capture: FrozenUnknownDepthCapture,
        val attempt: UnknownCaptureAttempt,
        val processingLease: UnknownCaptureProcessingLease,
        val captureLease: UnknownMaterialPointCaptureLease,
        val feedbackGeneration: Int,
        val geometryVersion: Long,
        val modelGeneration: Long,
        val tactileJoin: UnknownTactileJoin? = null,
        val grouped: GroupedCapture? = null,
    ) : UnknownRuntimeAttachment

    private class UnknownFrameCopyClaim(
        val context: UnknownProcessingContext,
        val feedbackGeneration: Int,
        val recovery: Boolean,
        val panel: GroupedSamPanel?,
    ) {
        @Volatile var consumerDrain: CompletableFuture<Void>? = null
        val consumerHasDrained get() = consumerDrain?.let { it.isDone && !it.isCompletedExceptionally } == true
    }

    private data class UnknownFrameSubmission(
        val input: UnknownCaptureFrameInput,
        val evidence: UnknownCaptureEvidence,
        val claim: UnknownFrameCopyClaim,
    )

    private data class UnknownQueuedLumaFrame(
        val input: UnknownCaptureLumaInput,
        val processingLease: UnknownCaptureProcessingLease,
        // Only the one admitted submission retains RGB and frozen depth/motion evidence.
        val submission: UnknownFrameSubmission?,
    )

    private data class SupplementalObservation(val batch: UnknownObjectFeedbackBatch, val sourceIsCurrent: () -> Boolean)

    private data class UnknownFeedbackObservation(
        val context: UnknownProcessingContext,
        val batches: List<UnknownObjectFeedbackBatch>,
        val supplemental: SupplementalObservation? = null,
    )

    fun unknownFrameCaptureIsDue(nowMs: Long): Boolean = synchronized(frameStateLock) {
        unknownFrameCaptureAdmissionLocked(nowMs) != null
    }

    private fun unknownFrameCaptureAdmissionLocked(nowMs: Long): AuxiliaryInferenceAdmission? {
        if (detectionInFlight()) { note(RecognitionStageReason.SAM_PRIMARY_BUSY); return null }
        if (blocksPrimaryAdmission) { note(RecognitionStageReason.SAM_COPY_BUSY); return null }
        val service = unknownRuntimeService ?: run { note(RecognitionStageReason.SAM_NO_SERVICE); return null }
        val state = service.stats()
        if (state.stopping || state.inflight || state.pending || state.copying) {
            note(if (state.stopping) RecognitionStageReason.SAM_STOPPING else RecognitionStageReason.SAM_SERVICE_BUSY)
            return null
        }
        val execution = scopeReader.execution()
        val recovery = execution.admission == AuxiliaryInferenceAdmission.LOAD_RECOVERY
        if (!execution.permits(recovery)) { note(RecognitionStageReason.SAM_AUXILIARY_HOLD); return null }
        if (recovery && lastAuxiliaryClaimAtMs >= 0L &&
            nowMs - lastAuxiliaryClaimAtMs < loadRecoveryIntervalMs) return null
        val context = unknownProcessingContext?.takeIf { it.service === service } ?: return execution.admission
        // Backstop for an owner that terminated without a result callback. Do not invent a latency
        // sample; normal discards carry their actual completion time through onDiscard below.
        context.activeAttempt?.takeIf {
            nowMs - it.ticket.startedAtElapsedRealtimeMs > callbackMaxAgeMs
        }?.let { cancelAttempt(context, it) }
        return execution.admission.takeIf { context.pacing.isDue(nowMs) }
    }

    /** Qualified intermediate frames still enter the luma queue without claiming RGB work. */
    internal fun selectUnknownAvailableFrameForQueue(
        captureIsDue: Boolean,
        claimSubmission: () -> Boolean,
    ): Boolean? = captureIsDue && claimSubmission()

    private fun getOrCreateUnknownProcessingContext(
        input: UnknownCaptureFrameInput, generation: Int, epoch: WalkRuntimeEpoch, arGeneration: Long,
    ): UnknownProcessingContext? {
        val bound = input.unknownLuma ?: return null
        val token = bound.capture.token
        return synchronized(frameStateLock) {
            if (unknownRuntimeService !== bound.service || !isCurrentFrameGeneration(generation, epoch) ||
                visualGeometryVersion != input.geometryVersion || arSessionGeneration != arGeneration ||
                token.sessionEpoch != bound.service.sessionEpoch || token.cpuImageTimestampNs != input.cameraTimestampNs ||
                token.geometryId != "$arGeneration:${input.geometryVersion}:${token.width}x${token.height}:q${input.imageQuarterTurns}"
            ) return null
            unknownProcessingContext?.takeIf {
                it.service === bound.service && it.detectorGeneration == generation && it.walkEpoch == epoch &&
                    it.arSessionGeneration == arGeneration && it.geometryId == token.geometryId &&
                    it.imageQuarterTurns == input.imageQuarterTurns && it.frameQueue.isAccepting
            } ?: run {
                invalidateUnknownObjectObservations()
                UnknownProcessingContext(unknownContextSequence.incrementAndGet(), bound.service, generation,
                    epoch, arGeneration, token.geometryId, input.imageQuarterTurns, scopeReader.runtime().stepLengthM,
                    clock, services.minimumAuxiliaryIntervalMs(bound.service), exactCaptureProximity)
                    .also { unknownProcessingContext = it; latestUnknownFeedback = null }
            }
        }
    }

    private fun releaseUnknownFrameCopyClaim(claim: UnknownFrameCopyClaim?) = synchronized(frameStateLock) {
        if (claim != null && unknownFrameCopyOwner === claim) unknownFrameCopyOwner = null
        if (claim != null && recoveryClaim === claim && physicalFrameCopyOwner !== claim && claim.consumerDrain == null) {
            recoveryClaim = null
        }
    }

    /** The existing detector owner may wait for LK; the GL/UI queue and cancellation never do. */
    private fun processQueuedUnknownLumaFrame(context: UnknownProcessingContext, frame: UnknownQueuedLumaFrame) {
        try {
            if (frame.input.service !== context.service || !isUnknownCaptureContextCurrent(context, frame.processingLease)) return
            val admission = context.materialPointTracker.offerOwnedLuma(frame.input.capture, clock.elapsedRealtimeMs())
            if (!admission.accepted || !isUnknownCaptureContextCurrent(context, frame.processingLease)) return
            val submission = frame.submission ?: return
            val input = submission.input
            val qualityObservation = input.qualityObservation
            observer.observeCamera(qualityObservation)
            CameraDetectorAdmissionPolicy.admit(context.walkEpoch, clock.elapsedRealtimeMs(),
                qualityObservation, activeCameraFrameQualityProfile) {
                val claim = submission.claim
                synchronized(frameStateLock) {
                    if (unknownFrameCopyOwner !== claim ||
                        !isUnknownCaptureContextCurrent(context, frame.processingLease)) return@admit
                    physicalFrameCopyOwner = claim
                }
                try {
                    submitUnknownObjectFrame(context, input, submission.evidence,
                        context.detectorGeneration, context.walkEpoch, context.arSessionGeneration,
                        frame.input.capture.token.capturedElapsedNs / 1_000_000L, input.geometryVersion, claim)
                } finally {
                    synchronized(frameStateLock) {
                        if (physicalFrameCopyOwner === claim) physicalFrameCopyOwner = null
                        releaseUnknownFrameCopyClaim(claim)
                    }
                }
            }
        } finally { releaseUnknownFrameCopyClaim(frame.submission?.claim) }
    }

    /** A rejected/throwing service callback cannot strand this exact reservation. */
    internal fun submitReservedUnknownFrame(
        captureLease: UnknownMaterialPointCaptureLease,
        submit: () -> FastSamRuntimeService.Admission,
    ): FastSamRuntimeService.Admission {
        var transferred = false
        try {
            val admission = submit()
            transferred = admission == FastSamRuntimeService.Admission.ACCEPTED ||
                admission == FastSamRuntimeService.Admission.REPLACED_PENDING
            return admission
        } finally { if (!transferred) captureLease.close() }
    }

    /** Converts only admitted auxiliary frames from the same owned YUV pixels as primary input. */
    private fun submitUnknownObjectFrame(
        context: UnknownProcessingContext,
        input: UnknownCaptureFrameInput,
        evidence: UnknownCaptureEvidence,
        generation: Int,
        epoch: WalkRuntimeEpoch,
        arGeneration: Long,
        capturedElapsedMs: Long,
        geometryVersion: Long,
        claim: UnknownFrameCopyClaim,
    ) {
        val service = context.service
        if (unknownRuntimeService !== service) return
        val cameraFrame = input.cameraFrame
        val cameraTimestampNs = input.cameraTimestampNs ?: return
        if (!runtimeRecognitionMatchesDepth(cameraTimestampNs, evidence.frameId, evidence.depthSnapshot)) return
        // Preserve the service's existing full-image geometry admission for LIVE_CAMERA.
        if (cameraFrame.cropRect != kr.co.hanium.dreamup.walksafe.inference.YuvCropRect.full(
                cameraFrame.width, cameraFrame.height,
            )
        ) return
        if (service.stats().stopping) {
            latestUnknownFeedback = null
            unknownRuntimeStatus = "추가 물체 인식 확인 필요"
            return
        }
        if (!isCurrentFrameGeneration(generation, epoch) ||
            !currentUnknownCaptureProcessingAllowsWork(evidence.processingLease) || !isActivityForeground
        ) return
        val token = input.unknownLuma?.takeIf { it.service === service }?.capture?.token ?: return
        if (token.frameId != evidence.frameId || token.cpuImageTimestampNs != cameraTimestampNs ||
            token.geometryId != context.geometryId || context.imageQuarterTurns != evidence.imageQuarterTurns
        ) return
        // A service can discard an expired capture without calling the depth consumer. Do not let
        // its old pacing ticket prevent all later fresh work; never cancel an active native flight.
        context.activeAttempt?.let { old ->
            val state = service.stats()
            if (!state.inflight && !state.pending && !state.copying &&
                clock.elapsedRealtimeMs() - old.ticket.startedAtElapsedRealtimeMs > callbackMaxAgeMs
            ) {
                cancelAttempt(context, old)
            }
        }
        // This walking owner never replaces an existing pending/whole consumer flight.
        val serviceState = service.stats()
        if (serviceState.stopping || serviceState.inflight || serviceState.pending || serviceState.copying) return
        if (!scopeReader.execution().permits(claim.recovery)) {
            note(RecognitionStageReason.SAM_AUXILIARY_HOLD, generation)
            return
        }
        val ticket = context.pacing.tryStart(capturedElapsedMs) ?: return
        val attempt = UnknownCaptureAttempt(token, ticket, context.pacing)
        synchronized(frameStateLock) {
            if (unknownFrameCopyOwner !== claim || !isUnknownCaptureContextCurrent(context, evidence.processingLease)) {
                attempt.cancel()
                return
            }
            context.activeAttempt = attempt
        }
        var submitted = false
        var unattachedLease: UnknownMaterialPointCaptureLease? = null
        var tactileJoin: UnknownTactileJoin? = null
        var grouped: GroupedCapture? = null
        try {
            if (!token.isFreshAt(clock.elapsedRealtimeNanos(), MAX_DEPTH_DETECTION_SOURCE_AGE_MS)) {
                handleUnknownFrameDiscard(token, "stale_before_copy")
                return
            }
            val capture = FrozenUnknownDepthCapture.freeze(
                token, evidence.depthSnapshot,
                evidence.depthMapper?.imagePixelsToDepthUvMatrix(cameraFrame.width, cameraFrame.height),
                evidence.depthMapper?.frameId ?: evidence.frameId,
                evidence.motionContext,
                imageQuarterTurns = evidence.imageQuarterTurns,
            ) ?: return
            if (!isUnknownCaptureContextCurrent(context, evidence.processingLease)) return
            val reserved = context.materialPointTracker.reserveCapture(token, evidence.imageQuarterTurns,
                clock.elapsedRealtimeMs()).lease ?: return
            unattachedLease = reserved
            synchronized(frameStateLock) {
                if (!isUnknownCaptureContextCurrent(context, evidence.processingLease) ||
                    context.activeAttempt !== attempt || !attempt.attachLease(reserved)
                ) return
                unattachedLease = null // The attempt now owns release on every terminal path.
                val receipt = input.timestampEvidence
                val panel = claim.panel
                if (panel != null && panel.current()) {
                    val model = evidence.modelGeneration
                    val join = GroupedSamJoin(receipt, token, evidence.imageQuarterTurns, geometryVersion)
                    grouped = GroupedCapture(panel, join) {
                        val scope = scopeReader.runtime()
                        panel.current() && isUnknownCaptureOwnerCurrent(context) && scope.epoch == epoch &&
                            scope.modelGeneration == model && scope.geometryVersion == geometryVersion &&
                            latestInferenceThermalThrottled != true
                    }
                    context.grouped?.join?.retire()
                    context.grouped = grouped
                }
                val config = reportRuntimeConfig
                if (receipt != null && config != null && evidence.modelGeneration == detectorLoadGeneration &&
                    receipt.cameraImageTimestampNs == token.cpuImageTimestampNs
                ) {
                    val deadline = token.capturedElapsedNs + MAX_DEPTH_DETECTION_SOURCE_AGE_MS * 1_000_000L
                    val captureKey = TactileSemanticCapture(receipt, token, evidence.imageQuarterTurns, deadline)
                    context.tactileJoin?.capture?.cancel()
                    tactileJoin = UnknownTactileJoin(context, evidence.processingLease, evidence.modelGeneration,
                        reserved, TactileMaskCaptureJoin(captureKey, capture, config), visualGeometryVersion)
                        .also { context.tactileJoin = it }
                }
            }
            val rgb = input.cameraFrame.toArgb()
            if (!isUnknownCaptureContextCurrent(context, evidence.processingLease) ||
                !scopeReader.execution().permits(claim.recovery)) return
            val admission = submitReservedUnknownFrame(reserved) {
                service.submitArgbIfCurrent(rgb.width, rgb.height, rgb.pixels, token,
                    UnknownFrameAttachment(context, capture, attempt, evidence.processingLease, reserved,
                        claim.feedbackGeneration, geometryVersion, evidence.modelGeneration, tactileJoin, grouped), attempt.admissionFence)
            }
            submitted = admission == FastSamRuntimeService.Admission.ACCEPTED ||
                admission == FastSamRuntimeService.Admission.REPLACED_PENDING
            if (submitted && claim.recovery) {
                val drain = service.consumerIdleFuture()
                claim.consumerDrain = drain
                drain.whenComplete { _, error ->
                    if (error == null) synchronized(frameStateLock) { if (recoveryClaim === claim) recoveryClaim = null }
                }
            }
            if (admission == FastSamRuntimeService.Admission.STALE) {
                handleUnknownFrameDiscard(token, "stale_during_copy")
            }
        } catch (error: RuntimeException) {
            if (isUnknownCaptureContextCurrent(context, evidence.processingLease)) {
                unknownRuntimeStatus = "추가 물체 프레임 확인 실패: ${error.javaClass.simpleName}"
            }
        } finally {
            if (!submitted) {
                tactileJoin?.let(::cancelUnknownTactileJoin)
                grouped?.join?.retire()
                // A reservation rejected before attachment still belongs to this submit scope.
                unattachedLease?.close()
                cancelAttempt(context, attempt)
            }
        }
    }

    /**
     * FastSAM CPU-post owns this work, independently of the GL primary-tracker cadence.
     * Its one deadline starts at the actual callback entrance; checks and producer-monitor wait
     * consume that same allowance. Source age always uses the original capture's elapsed time.
     */
    internal fun processUnknownMaterialPointCapture(
        pipeline: UnknownObjectDepthPipeline,
        materialPointTracker: UnknownMaterialPointTracker,
        capture: FrozenUnknownDepthCapture,
        token: FastSamFrameToken,
        masks: List<InstanceMask>,
        nowElapsedRealtimeMs: Long,
        callbackStartedNs: Long,
        maximumExecutionNs: Long,
        clockNanos: () -> Long = clock::cpuNanos,
        captureLease: UnknownMaterialPointCaptureLease? = null,
        contextIsCurrent: () -> Boolean = { true },
        elapsedRealtimeMs: () -> Long = { nowElapsedRealtimeMs },
    ): UnknownDepthFrameResult {
        fun inactive() = UnknownDepthFrameResult(token, emptyList(), emptyList(), "capture_context_invalidated")
        var dispatchedToProducer = false
        try {
            if (!contextIsCurrent()) return inactive()
            // A foreign result cannot advance the material-point tracker's original capture.
            if (!sameCapture(capture.token, token)) {
                return pipeline.process(capture, token, masks, elapsedRealtimeMs())
            }
            val tracked = synchronized(materialPointTracker) {
                if (!contextIsCurrent()) return inactive()
                val maximum = maximumExecutionNs.coerceAtLeast(0L)
                val consumedAtElapsedRealtimeMs = elapsedRealtimeMs()
                val remaining = (maximum - (clockNanos() - callbackStartedNs).coerceAtLeast(0L))
                    .coerceIn(0L, maximum)
                dispatchedToProducer = true
                materialPointTracker.consume(token, capture.imageQuarterTurns, masks,
                    consumedAtElapsedRealtimeMs, remaining, captureLease)
            }
            if (!contextIsCurrent()) return inactive()
            return pipeline.process(capture, token, masks, elapsedRealtimeMs(),
                materialPointsByMaskIndex = tracked.materialPointsByMaskIndex)
        } finally {
            // Once dispatched, the producer closes only its own lease, including on failure.
            // Before dispatch the caller releases its canceled attachment. isClosed is no gate.
            if (!dispatchedToProducer) captureLease?.let(materialPointTracker::closeCaptureLeaseIfOwned)
        }
    }

    /** Runs on FastSAM's CPU post owner, including the complete mask/depth/consumer flight. */
    fun consumeUnknownObjectResult(result: FastSamResult<UnknownRuntimeAttachment>) {
        val callbackStartedNs = clock.cpuNanos()
        val attachment = result.attachment as? UnknownFrameAttachment ?: return
        val context = attachment.context
        if (!attachment.attempt.claimResult()) {
            note(RecognitionStageReason.SAM_COMPLETION_DUPLICATE, context.detectorGeneration)
            return
        }
        val started = clock.elapsedRealtimeMs()
        val token = result.token
        val capturedAtMs = token.capturedElapsedNs / 1_000_000L
        val strict = started - capturedAtMs in 0L..MAX_DEPTH_DETECTION_SOURCE_AGE_MS
        var processed: UnknownDepthFrameResult? = null
        var obstacleMasks: List<InstanceMask> = emptyList()
        var recognized = false
        var warned = false
        try {
            if (token.source != FastSamFrameToken.Source.LIVE_CAMERA || !sameCapture(attachment.capture.token, token) ||
                !attachment.attempt.matches(token) || result.masks.any { it.imageWidth() != token.width || it.imageHeight() != token.height } ||
                context.activeAttempt !== attachment.attempt || !isHistoricalResultOwnerCurrent(context, attachment) ||
                (exactCaptureProximity && !token.isFreshAt(clock.elapsedRealtimeNanos(), callbackMaxAgeMs))
            ) {
                note(RecognitionStageReason.SAM_COMPLETION_RETIRED, context.detectorGeneration)
                return
            }
            note(RecognitionStageReason.SAM_COMPLETED, context.detectorGeneration)
            recognized = true
            obstacleMasks = walkingObstacleMasks(result.masks)
            if (exactCaptureProximity) context.historicalSam = HistoricalSamObservation(
                attachment.modelGeneration, attachment.geometryVersion, HistoricalSamDisplay(capturedAtMs, obstacleMasks.size))
            attachment.grouped?.let { grouping ->
                try {
                    val input = grouping.join.takeMasks(attachment.capture, token, result.masks)
                    if (input != null) groupedLane.offer(grouping.panel.id, input, grouping.current) {
                        note(it, context.detectorGeneration)
                    }
                } catch (_: RuntimeException) {
                    note(RecognitionStageReason.SAM_GROUP_FAILURE, context.detectorGeneration)
                }
            }
            if ((!strict && !exactCaptureProximity) || !completionOwnerIsCurrent(context, attachment,
                    if (strict) MAX_DEPTH_DETECTION_SOURCE_AGE_MS else DEMO_MEASURED_WARNING_MAX_AGE_MS)) return
            if (strict) attachment.tactileJoin?.let { join ->
                if (join.capture.recordMasks(result.token, result.masks)) scheduleUnknownTactileJoin(join)
            }
            val strictDepth = if (!strict) null else processUnknownMaterialPointCapture(
                context.pipeline, context.materialPointTracker,
                attachment.capture, result.token, obstacleMasks, started,
                callbackStartedNs, context.materialPointTrackingConfig.maxExecutionNs,
                captureLease = attachment.captureLease,
                contextIsCurrent = { isUnknownCaptureContextCurrent(context, attachment.processingLease) },
                elapsedRealtimeMs = clock::elapsedRealtimeMs,
            )
            val depth = if (strictDepth == null || (exactCaptureProximity &&
                    strictDepth.rejectionReason != null &&
                    clock.elapsedRealtimeMs() - capturedAtMs > MAX_DEPTH_DETECTION_SOURCE_AGE_MS &&
                    completionOwnerIsCurrent(context, attachment, DEMO_MEASURED_WARNING_MAX_AGE_MS)))
                requireNotNull(context.lateWarningPipeline).process(attachment.capture, token, obstacleMasks, clock.elapsedRealtimeMs())
            else strictDepth
            processed = depth
            val completed = clock.elapsedRealtimeMs()
            val strictOutput = strict && completed - capturedAtMs in 0L..MAX_DEPTH_DETECTION_SOURCE_AGE_MS &&
                completionOwnerIsCurrent(context, attachment, MAX_DEPTH_DETECTION_SOURCE_AGE_MS)
            if (!strictOutput && (!exactCaptureProximity || !completionOwnerIsCurrent(context, attachment,
                    DEMO_MEASURED_WARNING_MAX_AGE_MS))) {
                if (depth.independentWarningObjectsByMaskIndex.isNotEmpty()) {
                    val reason = if (completed - capturedAtMs > DEMO_MEASURED_WARNING_MAX_AGE_MS)
                        "DEPTH_CAPTURE_EXPIRED" else "CAPTURE_OWNER_CHANGED"
                    traceRiskCapture(token.frameId, reason, completed - capturedAtMs)
                }
                return
            }
            if (!isUnknownContextCurrent(context)) {
                if (depth.independentWarningObjectsByMaskIndex.isNotEmpty())
                    traceRiskCapture(token.frameId, "METRIC_OR_CAPTURE_GATE_BLOCKED", completed - capturedAtMs)
                unknownRuntimeStatus = "추가 영역 ${obstacleMasks.size}개 · Depth 일시 공백 · 거리 안내 대기"
                return
            }
            val batch = if (!strictOutput) null else context.feedback.admit(
                outputs = (depth.objects + depth.proximityObjects).map { output ->
                    output.copy(trackId = "unknown:${context.identity}:${output.trackId}")
                },
                sourceFrameId = result.token.frameId,
                sourceTimestampMs = attachment.capture.frameTimestampMs,
                sourceCapturedAtElapsedRealtimeNs = result.token.capturedElapsedNs,
                completedAtElapsedRealtimeMs = completed,
                sourceEpoch = context.walkEpoch,
                currentEpoch = scopeReader.runtime().epoch,
                nowElapsedRealtimeMs = completed,
            )
            val trustedTracks = if (!exactCaptureProximity) emptySet() else batch?.outputs.orEmpty()
                .mapNotNullTo(hashSetOf()) { output ->
                    output.trackId.takeIf { output.userFacing.messageLevel >= MessageLevel.CAUTION &&
                        output.confidence.finalScore >= .55f && output.checkedObstacleFeedbackAllowed(completed) }
                }
            val supplemental = if (!exactCaptureProximity || depth.rejectionReason != null) null else {
                val prefix = "unknown:${context.identity}:"
                val candidates = depth.independentWarningObjectsByMaskIndex.mapNotNull { (index, output) ->
                    val observation = depth.observations.getOrNull(index)?.takeIf { it.sourceDetectionIndex == index }
                    if (prefix + output.trackId in trustedTracks ||
                        observation?.trackId?.let { prefix + it in trustedTracks } == true ||
                        observation?.proximityRegionId?.let { prefix + it in trustedTracks } == true
                    ) null else output.copy(trackId = "${prefix}exact:${output.trackId}")
                }
                UnknownObjectFeedbackBatch.exactProximity(token.frameId, attachment.capture.frameTimestampMs,
                    token.capturedElapsedNs, completed, context.walkEpoch, candidates)
            }
            val supplementalObservation = supplemental?.let { candidate ->
                val lease = attachment.processingLease
                val generation = attachment.feedbackGeneration
                val geometry = attachment.geometryVersion
                val model = attachment.modelGeneration
                SupplementalObservation(candidate) {
                    completionOwnerIsCurrent(context, lease, generation, geometry, model,
                        DEMO_MEASURED_WARNING_MAX_AGE_MS)
                }
            }
            warned = supplemental != null || trustedTracks.isNotEmpty()
            if (!warned && depth.independentWarningObjectsByMaskIndex.isNotEmpty())
                traceRiskCapture(token.frameId, "MEASUREMENT_NOT_ADMITTED", completed - capturedAtMs)
            synchronized(frameStateLock) {
                if (!isUnknownContextCurrent(context)) {
                    if (warned) traceRiskCapture(token.frameId, "CONTEXT_RETIRED_BEFORE_PUBLISH", completed - capturedAtMs)
                    return
                }
                val prior = latestUnknownFeedback?.takeIf { it.context === context }?.batches.orEmpty()
                val batches = if (!strictOutput) prior.filter { it.isFreshAt(completed) } else
                    UnknownObjectFeedbackPolicy.mergeRetainedRegions(
                        previous = prior, fresh = batch,
                        retainedTrackIds = depth.retainedProximityRegionIds.mapTo(hashSetOf()) {
                            "unknown:${context.identity}:$it"
                        },
                        currentEpoch = context.walkEpoch, nowMs = completed,
                    )
                latestUnknownFeedback = if (batches.isEmpty() && supplemental == null) null
                    else UnknownFeedbackObservation(context, batches, supplementalObservation)
                if (strictOutput) {
                    val measured = (depth.objects + depth.proximityObjects).count { it.source.metric && it.riskDistanceM != null }
                    unknownRuntimeStatus = "추가 영역 ${obstacleMasks.size}개 · 유효 거리 ${measured}개 · " +
                        "${completed - capturedAtMs}ms · ${result.runtime.actualBackend}"
                }
            }
            if (batch != null && batch.outputs.any { it.userFacing.messageLevel >= MessageLevel.CAUTION }) {
                scheduleCompletedRisk(batch, context, attachment.processingLease, attachment.feedbackGeneration,
                    attachment.geometryVersion, attachment.modelGeneration)
            }
            if (supplemental != null) scheduleCompletedRisk(supplemental, context, attachment.processingLease,
                attachment.feedbackGeneration, attachment.geometryVersion, attachment.modelGeneration)
            val panel = attachment.grouped
            if (panel != null && panel.current() &&
                completed - capturedAtMs in 0L..GuidanceRecognitionDisplay.DISTANCE_MAX_AGE_MS) {
                val selected = CameraUnknownObservation.selectForDisplay(depth.observations,
                    depth.objects + depth.proximityObjects, emptyList(), limit = 3, homeCaptions = true)
                val rows = selected.map { GuidanceRecognitionDisplay.samRangeItem(it, capturedAtMs, token.cpuImageTimestampNs) }
                val frame = GuidanceRecognitionDisplay.Frame(capturedAtMs, rows.size, rows, "")
                synchronized(frameStateLock) {
                    val previous = context.recognitionDistances?.takeIf { it.panel == panel.panel.id &&
                        it.model == attachment.modelGeneration && it.geometry == attachment.geometryVersion &&
                        it.feedbackGeneration == attachment.feedbackGeneration }
                    if (panel.current() && isUnknownContextCurrent(context) &&
                        (previous == null || previous.frame.capturedAtMs < capturedAtMs)) {
                        context.recognitionDistances = SamRecognitionDistances(panel.panel.id, attachment.modelGeneration,
                            attachment.geometryVersion, attachment.feedbackGeneration,
                            frame.retainDistancesFrom(previous?.frame, completed))
                    }
                }
            }
        } finally {
            val completed = attachment.attempt.complete(
                clock.elapsedRealtimeMs(),
                inferenceDurationMs = result.inferenceMs.toLong().coerceAtLeast(0L),
                thermalThrottled = latestInferenceThermalThrottled,
                loadObservation = latestUnknownLoadObservation?.takeIf {
                    clock.elapsedRealtimeMs() - it.observedAtElapsedRealtimeMs in 0L..1_000L
                },
            )
            if (completed && isUnknownCaptureContextCurrent(context, attachment.processingLease, callbackMaxAgeMs)) {
                val now = clock.elapsedRealtimeMs()
                val age = now - result.token.capturedElapsedNs / 1_000_000L
                val normal = latestInferenceThermalThrottled == false &&
                    runCatching { !scopeReader.powerSaveMode() }.getOrDefault(false)
                observer.observeLoad(now, normal, RuntimeLoadCompletion(
                    age, staleOrDropped = age > MAX_DEPTH_DETECTION_SOURCE_AGE_MS,
                ))
            }
            clearAttempt(context, attachment.attempt)
            if (recognized && completed) {
                recognitionLog?.fastSam(context.identity, token, result.masks)
                logUnknownDepth(result, obstacleMasks, processed, warned)
            }
        }
    }

    private fun logUnknownDepth(result: FastSamResult<UnknownRuntimeAttachment>, obstacleMasks: List<InstanceMask>,
                                depth: UnknownDepthFrameResult?, warned: Boolean) {
        val log = warningLog ?: return
        val frame = result.token.frameId
        var obstacleIndex = 0
        result.masks.forEachIndexed { rawIndex, mask ->
            val qualifies = obstacleMasks.getOrNull(obstacleIndex) === mask
            val index = if (qualifies) obstacleIndex++ else -1
            val observation = depth?.observations?.getOrNull(index)?.takeIf { it.sourceDetectionIndex == index }
                ?: depth?.observations?.firstOrNull { it.sourceDetectionIndex == index }
            val output = depth?.independentWarningObjectsByMaskIndex?.get(index)
                ?: observation?.proximityRegionId?.let { id -> depth?.proximityObjects?.firstOrNull { it.trackId == id } }
                ?: observation?.trackId?.let { id -> depth?.objects?.firstOrNull { it.trackId == id } }
            val reason = when {
                !qualifies -> "MODEL_SCORE_BELOW_WALKING_THRESHOLD"
                depth == null -> "NO_DEPTH_RESULT"
                else -> depth.rejectionReason ?: observation?.suppressionReason
                    ?: observation?.walkingSelection?.reason ?: observation?.depth?.reason ?: "NO_OBSERVATION"
            }
            runCatching {
                log("model=FASTSAM stage=measurement camera=AR frame=$frame mask_index=$rawIndex " +
                    "track=${output?.trackId ?: "-"} range_m=${output?.riskDistanceM ?: "-"} " +
                    "depth_confidence=${output.loggedDistanceConfidence() ?: "-"} source=${output?.source ?: "-"} " +
                    "reason=$reason")
            }
        }
        runCatching {
            log("model=FASTSAM stage=summary camera=AR frame=$frame masks=${result.masks.size} " +
                "measured=${depth?.independentWarningObjectsByMaskIndex?.size ?: 0} " +
                "reason=${depth?.rejectionReason ?: if (warned) "WARNING_CANDIDATE" else "NO_MEASURED_WARNING"}")
        }
    }

    fun handleUnknownFrameDiscard(token: FastSamFrameToken, reason: String) {
        if (token.source != FastSamFrameToken.Source.LIVE_CAMERA) return
        val now = clock.elapsedRealtimeMs()
        val context = synchronized(frameStateLock) {
            val active = unknownProcessingContext ?: return
            active.grouped?.join?.takeIf { sameCapture(it.token, token) }?.retire()
            active.tactileJoin?.takeIf { sameCapture(it.capture.semanticCapture.token, token) }
                ?.let(::cancelUnknownTactileJoin)
            val attempt = active.activeAttempt ?: return
            if (active.service.sessionEpoch != token.sessionEpoch || active.geometryId != token.geometryId ||
                !attempt.matches(token)
            ) return
            val finished = if (reason.startsWith("stale")) {
                attempt.complete(now, thermalThrottled = latestInferenceThermalThrottled,
                    loadObservation = latestUnknownLoadObservation?.takeIf {
                        now - it.observedAtElapsedRealtimeMs in 0L..1_000L
                    })
            } else attempt.cancel()
            clearAttempt(active, attempt)
            if (!finished) return

            active
        }
        note(RecognitionStageReason.SAM_DISCARDED, context.detectorGeneration)
        if (reason.startsWith("stale") && isUnknownContextCurrent(context)) {
            unknownRuntimeStatus = "추가 물체 입력 지연 · 다음 촬영 프레임으로 재시도"
            observer.observeLoad(now,
                normal = latestInferenceThermalThrottled == false &&
                    runCatching { !scopeReader.powerSaveMode() }.getOrDefault(false),
                completion = RuntimeLoadCompletion(
                    now - token.capturedElapsedNs / 1_000_000L, staleOrDropped = true))
        }
    }

    private fun clearAttempt(context: UnknownProcessingContext, attempt: UnknownCaptureAttempt) = synchronized(frameStateLock) {
        if (context.activeAttempt === attempt) context.activeAttempt = null
    }

    private fun cancelAttempt(context: UnknownProcessingContext, attempt: UnknownCaptureAttempt) {
        attempt.cancel()
        clearAttempt(context, attempt)
    }

    private fun isUnknownCaptureOwnerCurrent(context: UnknownProcessingContext): Boolean =
        unknownProcessingContext === context && unknownRuntimeService === context.service && context.frameQueue.isAccepting &&
            isActivityForeground && !detectorClosing &&
            isCurrentFrameGeneration(context.detectorGeneration, context.walkEpoch) &&
            arSessionGeneration == context.arSessionGeneration

    private fun isUnknownContextCurrent(context: UnknownProcessingContext): Boolean =
        isUnknownCaptureOwnerCurrent(context) && currentRuntimeMetricOutputAllowsWork(context.arSessionGeneration)

    private fun isHistoricalResultOwnerCurrent(context: UnknownProcessingContext, attachment: UnknownFrameAttachment): Boolean {
        val scope = scopeReader.runtime()
        return scope.epoch == context.walkEpoch && scope.geometryVersion == attachment.geometryVersion &&
            scope.modelGeneration == attachment.modelGeneration && isUnknownCaptureOwnerCurrent(context)
    }

    private fun completionOwnerIsCurrent(context: UnknownProcessingContext, attachment: UnknownFrameAttachment, maxAgeMs: Long) =
        context.activeAttempt === attachment.attempt && completionOwnerIsCurrent(context, attachment.processingLease,
            attachment.feedbackGeneration, attachment.geometryVersion, attachment.modelGeneration, maxAgeMs)

    private fun completionOwnerIsCurrent(context: UnknownProcessingContext, lease: UnknownCaptureProcessingLease,
        feedbackGeneration: Int, geometry: Long, model: Long, maxAgeMs: Long): Boolean {
        val scope = scopeReader.runtime()
        return scope.epoch == context.walkEpoch && scope.feedbackLifecycleGeneration == feedbackGeneration &&
            scope.geometryVersion == geometry && scope.modelGeneration == model &&
            isUnknownCaptureContextCurrent(context, lease, maxAgeMs)
    }

    private fun traceRiskCapture(frameId: Long, reason: String, ageMs: Long) {
        warningLog?.invoke("model=FASTSAM frame=$frameId stage=risk_capture reason=$reason age_ms=$ageMs")
    }

    private fun scheduleCompletedRisk(batch: UnknownObjectFeedbackBatch, context: UnknownProcessingContext,
        lease: UnknownCaptureProcessingLease, generation: Int, geometry: Long, model: Long) {
        val supplemental = batch.outputs.firstOrNull()?.userFacing?.message == PROXIMITY_WARNING_MESSAGE
        val maxAgeMs = if (supplemental) DEMO_MEASURED_WARNING_MAX_AGE_MS else MAX_DEPTH_DETECTION_SOURCE_AGE_MS
        // Keep only the source lease and measured outputs across dispatch, never the captured planes.
        fun blockedReason(): String? {
            val scope = scopeReader.runtime()
            if (scope.feedbackLifecycleGeneration != generation || scope.epoch != batch.sourceEpoch ||
                scope.geometryVersion != geometry || scope.modelGeneration != model) return "CAPTURE_SCOPE_CHANGED"
            if (!batch.isFreshAt(clock.elapsedRealtimeMs())) return "DEPTH_CAPTURE_EXPIRED"
            if (!isUnknownCaptureContextCurrent(context, lease, maxAgeMs)) return "CAPTURE_OWNER_CHANGED"
            if (!isUnknownContextCurrent(context)) return "METRIC_OR_CAPTURE_GATE_BLOCKED"
            val current = latestUnknownFeedback?.let { observation ->
                observation.context === context && if (supplemental) observation.supplemental?.batch === batch
                else observation.batches.any { candidate ->
                    candidate.sharesCaptureWith(batch) && candidate.outputs.any { it.userFacing.messageLevel >= MessageLevel.CAUTION }
                }
            } == true
            return if (current) null else "FASTSAM_BATCH_REPLACED"
        }
        mainDispatcher {
            val reason = blockedReason()
            if (warningLog != null) traceRiskCapture(batch.sourceFrameId, reason ?: "FORWARDED",
                clock.elapsedRealtimeMs() - batch.sourceCapturedAtElapsedRealtimeNs / 1_000_000L)
            if (reason == null) observer.evaluateCompletedRisk(batch, generation, context.arSessionGeneration) {
                blockedReason() == null
            }
        }
    }

    private fun cancelUnknownTactileJoin(join: UnknownTactileJoin) = synchronized(frameStateLock) {
        join.capture.cancel()
        if (join.context.tactileJoin === join) join.context.tactileJoin = null
    }

    fun recordCompletedNamedTactileCapture(
        input: UnknownCaptureFrameInput, snapshot: DetectionSnapshot, result: AndroidDetectionResult,
    ) {
        val context = unknownProcessingContext
        if (context != null && input.unknownLuma?.service === context.service) context.grouped?.let { grouping ->
            try {
                if (grouping.current()) grouping.join.recordNamed(input.timestampEvidence, snapshot, result)
            } catch (_: RuntimeException) {
                note(RecognitionStageReason.SAM_GROUP_FAILURE, context.detectorGeneration)
            }
        }
        val join = synchronized(frameStateLock) { unknownProcessingContext?.tactileJoin } ?: return
        if (input.timestampEvidence !== join.capture.semanticCapture.imageReceipt ||
            input.unknownLuma?.service !== join.context.service
        ) return
        if (join.capture.recordNamed(snapshot, result)) scheduleUnknownTactileJoin(join)
    }

    fun recordFrozenTactileCaptureOutputs(snapshot: DetectionSnapshot, outputs: List<TrackedObjectDepth>) {
        val join = synchronized(frameStateLock) { unknownProcessingContext?.tactileJoin } ?: return
        if (join.capture.recordOutputs(snapshot, outputs)) scheduleUnknownTactileJoin(join)
    }

    private fun unknownTactileResultOwnerIsCurrent(
        join: UnknownTactileJoin, bundle: TactileMaskCaptureBundle, decisionNs: Long,
    ): Boolean = !join.capture.isCancelled() && join.modelGeneration == detectorLoadGeneration &&
        join.geometryVersion == visualGeometryVersion &&
        isUnknownCaptureContextCurrent(join.context, join.processingLease) && isUnknownContextCurrent(join.context) &&
        decisionNs >= bundle.semanticCapture.token.capturedElapsedNs &&
        decisionNs <= bundle.semanticCapture.originalDeadlineElapsedNs

    private fun isUnknownCaptureContextCurrent(
        context: UnknownProcessingContext,
        capture: UnknownCaptureProcessingLease,
        maxAgeMs: Long = MAX_DEPTH_DETECTION_SOURCE_AGE_MS,
    ): Boolean = unknownProcessingContext === context && unknownRuntimeService === context.service && context.frameQueue.isAccepting &&
        isActivityForeground && !detectorClosing &&
        isCurrentFrameGeneration(context.detectorGeneration, context.walkEpoch) &&
        context.arSessionGeneration == capture.arLease.generation &&
        currentUnknownCaptureProcessingAllowsWork(capture, maxAgeMs)

    fun freshUnknownFeedbackBatches(nowMs: Long): List<UnknownObjectFeedbackBatch> {
        val observation = latestUnknownFeedback ?: return emptyList()
        if (!isUnknownContextCurrent(observation.context)) return emptyList()
        val epoch = scopeReader.runtime().epoch
        val strict = observation.batches.filter { it.sourceEpoch == epoch && it.isFreshAt(nowMs) }
        val supplemental = observation.supplemental?.takeIf {
            it.batch.sourceEpoch == epoch && it.batch.isFreshAt(nowMs) && it.sourceIsCurrent()
        }?.batch
        return if (supplemental == null) strict else strict + supplemental
    }

    fun currentUnknownCaptureProcessingAllowsWork(capture: UnknownCaptureProcessingLease): Boolean =
        currentUnknownCaptureProcessingAllowsWork(capture, MAX_DEPTH_DETECTION_SOURCE_AGE_MS)

    private fun currentUnknownCaptureProcessingAllowsWork(capture: UnknownCaptureProcessingLease, maxAgeMs: Long): Boolean =
    scopeReader.withDepthAuthority(capture) { authority ->
        val nowMs = clock.elapsedRealtimeMs()
        capture.frameId > 0L && capture.frameId <= authority.latestFrameTimestampNs &&
            nowMs - capture.capturedAtElapsedRealtimeMs in 0L..maxAgeMs &&
            (capture.gapDeadlineElapsedRealtimeMs == null || nowMs <= capture.gapDeadlineElapsedRealtimeMs) &&
            authority.visualFrameTracking && authority.visualOutputAllowsWork()
    }

    fun scheduleUnknownDetectionIfDue(
        recognitionInput: UnknownCaptureFrameInput?, snapshot: DepthFrameSnapshot,
        frameId: Long, capturedElapsedMs: Long, generation: Int, epoch: WalkRuntimeEpoch,
        processingLease: UnknownCaptureProcessingLease,
        evidenceSupplier: () -> UnknownCaptureEvidence,
    ) {
        val input = recognitionInput ?: return
        val luma = input.unknownLuma ?: return
        if (!runtimeRecognitionMatchesDepth(input.cameraTimestampNs, frameId, snapshot)) return
        if (luma.capture.token.frameId != frameId ||
            luma.capture.token.capturedElapsedNs != capturedElapsedMs * 1_000_000L) return
        if (!currentUnknownCaptureProcessingAllowsWork(processingLease)) return
        val context = getOrCreateUnknownProcessingContext(input, generation, epoch, processingLease.arLease.generation) ?: return
        var claim: UnknownFrameCopyClaim? = null
        var queued = false
        try {
            val selected = synchronized(frameStateLock) {
                if (!isUnknownCaptureContextCurrent(context, processingLease)) return
                val admission = unknownFrameCaptureAdmissionLocked(capturedElapsedMs)
                selectUnknownAvailableFrameForQueue(admission != null) {
                    val recovery = admission == AuxiliaryInferenceAdmission.LOAD_RECOVERY
                    claim = UnknownFrameCopyClaim(context, feedbackLifecycleGeneration, recovery, groupedSamPanel()).also {
                        unknownFrameCopyOwner = it
                        lastAuxiliaryClaimAtMs = capturedElapsedMs
                        if (recovery) recoveryClaim = it
                    }
                    true
                } ?: return
            }
            // This supplier runs before enqueue and is never retained by the non-GL queue.
            val submission = if (selected) UnknownFrameSubmission(input, evidenceSupplier(), requireNotNull(claim)) else null
            queued = context.frameQueue.enqueue(UnknownQueuedLumaFrame(luma, processingLease, submission),
                schedule = { detectorExecutor.execute(it) },
                process = { processQueuedUnknownLumaFrame(context, it) },
                discard = { releaseUnknownFrameCopyClaim(it.submission?.claim) })
        } catch (error: RuntimeException) {
            if (isCurrentFrameGeneration(generation, epoch)) {
                unknownRuntimeStatus = "추가 물체 프레임 대기: ${error.javaClass.simpleName}"
            }
        } finally { if (!queued) releaseUnknownFrameCopyClaim(claim) }
    }

    private fun scheduleUnknownTactileJoin(join: UnknownTactileJoin) {
        val bundle = synchronized(frameStateLock) {
            if (join.context.tactileJoin !== join || join.modelGeneration != detectorLoadGeneration ||
                !isUnknownCaptureContextCurrent(join.context, join.processingLease) ||
                !isUnknownContextCurrent(join.context)
            ) { cancelUnknownTactileJoin(join); return }
            join.capture.claim(clock.elapsedRealtimeNanos())
        } ?: return
        try {
            detectorExecutor.execute {
                var finished = false
                try {
                    val surfaces = observer.projectTactile(bundle, clock.elapsedRealtimeNanos())
                    val decisionNs = clock.elapsedRealtimeNanos()
                    val publication = synchronized(frameStateLock) {
                        if (join.context.tactileJoin !== join || !unknownTactileResultOwnerIsCurrent(join, bundle, decisionNs)) null
                        else UnknownTactilePublication(join.context.walkEpoch, join.context.detectorGeneration,
                            join.context.arSessionGeneration, feedbackLifecycleGeneration, join.geometryVersion,
                            join.context.geometryId, join.processingLease)
                    }
                    if (publication != null) {
                        finished = observer.publishTactile(bundle, surfaces, publication, decisionNs,
                            admissionIsCurrent = {
                                join.context.tactileJoin === join &&
                                    publication.feedbackLifecycleGeneration == feedbackLifecycleGeneration &&
                                    unknownTactileResultOwnerIsCurrent(join, bundle, decisionNs)
                            },
                            outputIsCurrent = { unknownTactileResultOwnerIsCurrent(join, bundle, clock.elapsedRealtimeNanos()) },
                        )
                    }
                } finally {
                    synchronized(frameStateLock) {
                        if (!finished) join.capture.cancel()
                        if (join.context.tactileJoin === join) join.context.tactileJoin = null
                    }
                }
            }
        } catch (_: RuntimeException) { cancelUnknownTactileJoin(join) }
    }

    /** Same-call cleanup body; only Android UI dispatch is supplied by the actual caller. */
    internal fun invalidateUnknownObjectObservations(
        scheduleTerminalFeedbackCleanup: (() -> Unit) -> Unit,
    ) = synchronized(frameStateLock) {
        val invalidatedContext = unknownProcessingContext
        invalidatedContext?.tactileJoin?.let(::cancelUnknownTactileJoin)
        invalidatedContext?.grouped?.join?.retire()
        groupedLane.clear()
        unknownProcessingContext = null
        latestUnknownFeedback = null
        var resetSchedulingFailure: RuntimeException? = null
        invalidatedContext?.let { context ->
            context.frameQueue.invalidate { releaseUnknownFrameCopyClaim(it.submission?.claim) }
            context.activeAttempt?.retireCaptureLease()
            unknownFrameCopyOwner?.takeIf { it.context === context }?.let(::releaseUnknownFrameCopyClaim)
            // Queue reset on the existing owner; never wait for the native tracker on UI/GL.
            try { detectorExecutor.execute { context.materialPointTracker.reset() } }
            catch (error: RuntimeException) { resetSchedulingFailure = error }
            val trackPrefix = "unknown:${context.identity}:"
            observer.cancelFeedbackForTrackPrefix(trackPrefix)
            // A producer restart invalidates its accepted output, while a reused depth frame
            // merely retains old evidence until its original deadline.
            scheduleTerminalFeedbackCleanup { observer.retireTerminalFeedbackForTrackPrefix(trackPrefix) }
        }
        // Cancellation is immediate for the withdrawing owner. Queued old resets never touch a
        // reused service or a newer context's pending submission.
        invalidatedContext?.service?.discardPending("runtime_evidence_invalidated")
        invalidatedContext?.service?.resetTemporalDiagnostics()
        resetSchedulingFailure?.let { throw it }
    }

    companion object {
        private const val MAX_DEPTH_DETECTION_SOURCE_AGE_MS = 800L
        internal const val MAX_HISTORICAL_SAM_AGE_MS = 2_500L
    }
}

internal fun walkingObstacleMasks(masks: List<InstanceMask>): List<InstanceMask> {
    if (masks.all { it.score() > FastSamDecoder.CONFIDENCE }) return masks
    return masks.filter { it.score() > FastSamDecoder.CONFIDENCE }
}

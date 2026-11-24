package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import kr.co.hanium.dreamup.walksafe.runtime.vision.CausalVisionTrace
import kr.co.hanium.dreamup.walksafe.runtime.vision.ObstacleRecognitionLog
import kr.co.hanium.dreamup.walksafe.runtime.vision.loggedDistanceConfidence
import kr.co.hanium.dreamup.walksafe.runtime.vision.VisionCause
import kr.co.hanium.dreamup.walksafe.runtime.vision.VisionResetOrigin

import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.runtime.vision.advisory.*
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
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.inference.TactileSemanticCapture
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.AdaptiveInferencePacingPolicy
import kr.co.hanium.dreamup.walksafe.inference.AUXILIARY_LOAD_RECOVERY_INTERVAL_MS
import kr.co.hanium.dreamup.walksafe.inference.AuxiliaryInferenceAdmission
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.UnknownRuntimeAttachment
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackBatch
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownDepthFrameResult
import kr.co.hanium.dreamup.walksafe.depth.unknown.sameCapture
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownObjectDepthPipeline
import kr.co.hanium.dreamup.walksafe.feedback.measuredProximityRejection
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.*

internal class UnknownCaptureCoordinator(
    private val frameStateLock: Any,
    private val detectorExecutor: Executor,
    private val mainDispatcher: (() -> Unit) -> Unit,
    private val scopeReader: UnknownCaptureScopeReader,
    private val clock: UnknownCaptureClock,
    private val observer: UnknownCaptureObserver,
    private val services: UnknownRuntimeServiceOwner,
    private val diagnostics: RecognitionStageDiagnostics = RecognitionStageDiagnostics.NONE,
    private val distanceCut: DisplayDistanceProbe? = null,
    private val groupedSamPanel: () -> GroupedSamPanel? = { null },
    private val causal: CausalVisionTrace? = null,
    private val warningLog: ((String) -> Unit)? = null,
    private val detectionInFlight: () -> Boolean,
) {
    private val recognitionLog = warningLog?.let { ObstacleRecognitionLog(it, "AR") }
    private val unknownFrameCopyInFlight = AtomicBoolean(false)
    private var unknownFrameCopyOwner: UnknownFrameCopyClaim? = null // queued RGB intent; frameStateLock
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
    val frameCopyInFlight: Boolean get() = physicalFrameCopyOwner != null
    val blocksPrimaryAdmission: Boolean get() = frameCopyInFlight || recoveryClaim != null
    internal val frameCopyReserved: Boolean get() = unknownFrameCopyInFlight.get()

    private fun note(reason: RecognitionStageReason, generation: Int? = null) {
        runCatching { diagnostics.record((generation ?: scopeReader.runtime().detectorGeneration).toLong(), reason) }
    }

    fun feedbackTrackIsCurrent(trackId: String): Boolean =
        if (trackId.startsWith("unknown:")) unknownProcessingContext?.let { context ->
            trackId.startsWith("unknown:${context.identity}:") && isUnknownContextCurrent(context)
        } == true else true

    /** A started warning keeps its painted hold through ordinary gaps, not producer retirement. */
    internal fun ownsFeedbackTrack(trackId: String): Boolean = unknownProcessingContext?.let { context ->
        trackId.startsWith("unknown:${context.identity}:") &&
            unknownRuntimeService === context.service && context.frameQueue.isAccepting
    } == true

    private fun isCurrentFrameGeneration(generation: Int, epoch: WalkRuntimeEpoch): Boolean =
        scopeReader.ownsFrame(generation, epoch)
    private fun currentRuntimeMetricOutputAllowsWork(arGeneration: Long): Boolean =
        scopeReader.metricOutputAllowsWork(arGeneration)
    private fun runtimeRecognitionMatchesDepth(cameraTimestampNs: Long?, frameId: Long, snapshot: DepthFrameSnapshot): Boolean =
        cameraTimestampNs != null && cameraTimestampNs > 0L && frameId > 0L &&
            snapshot.frameTimestampNs == frameId && snapshot.cameraImageTimestampNs == cameraTimestampNs
    fun invalidateUnknownObjectObservations() = invalidateUnknownObjectObservations(mainDispatcher)
    internal fun invalidateForCausalOrigin(origin: VisionResetOrigin, resetId: Long = 0) =
        invalidateUnknownObjectObservations(mainDispatcher, origin, resetId)


    /** Each service/camera/walk lease owns its history; a late callback can only mutate its old copy. */
    private class UnknownProcessingContext(
        val identity: Long,
        val service: FastSamRuntimeService<UnknownRuntimeAttachment>,
        val detectorGeneration: Int,
        val walkEpoch: WalkRuntimeEpoch,
        val arSessionGeneration: Long,
        val geometryId: String,
        val imageQuarterTurns: Int,
        val diagnosticGeometry: Long,
        stepLengthM: Float,
        clock: UnknownCaptureClock,
        minimumIntervalMs: Long?,
    ) {
        val pipeline = UnknownObjectDepthPipeline(
            maximumSourceAgeMs = liveSourceMaxAgeMs,
            elapsedRealtimeMs = clock::elapsedRealtimeMs,
            frozenProximityOnly = BuildConfig.NO_DEVICE_CHECK,
        ).also { it.setUserStepLength(stepLengthM) }
        val materialPointTrackingConfig = VisualTrackingConfig()
        val materialPointTracker = UnknownMaterialPointTracker(materialPointTrackingConfig)
        val frameQueue = UnknownLumaFrameQueue<UnknownQueuedLumaFrame>(materialPointTrackingConfig.maxHistoryFrames)
        val feedback = UnknownObjectFeedbackPolicy(stepLengthM, maximumSourceAgeMs = liveSourceMaxAgeMs,
            frozenProximityOnly = BuildConfig.NO_DEVICE_CHECK)
        val pacing = AdaptiveInferencePacingPolicy(liveSourceMaxAgeMs).also { pacing ->
            minimumIntervalMs?.let(pacing::configureMinimumInterval)
        }
        @Volatile var activeAttempt: UnknownCaptureAttempt? = null
        var tactileJoin: UnknownTactileJoin? = null
        @Volatile var grouped: GroupedCapture? = null
        @Volatile var historicalSam: HistoricalSamObservation? = null
    }

    private data class UnknownTactileJoin(
        val context: UnknownProcessingContext,
        val processingLease: UnknownCaptureProcessingLease,
        val modelGeneration: Long,
        val captureLease: UnknownMaterialPointCaptureLease,
        val capture: TactileMaskCaptureJoin,
        val geometryVersion: Long,
    )

    private class GroupedCapture(val panel: GroupedSamPanel, val join: GroupedSamJoin,
        val advisoryDepth: AdvisoryRawDepthSlot,
        val distanceWindow: DisplayDistanceProbe.Window?,
        val current: () -> Boolean)

    private val groupedLane = GroupedSamLane(clock::elapsedRealtimeNanos)

    fun groupedSamDisplay(panel: Long, cameraTimestampNs: Long): GroupedSamDisplay? =
        groupedLane.display(panel, cameraTimestampNs)

    /** Original capture summary only: no current-frame masks, metric depth or warning authority. */
    data class HistoricalSamDisplay(val capturedAtElapsedRealtimeMs: Long, val maskCount: Int)

    private class HistoricalSamObservation(val modelGeneration: Long, val frameId: Long, val display: HistoricalSamDisplay)

    fun historicalSamDisplay(): HistoricalSamDisplay? {
        if (!BuildConfig.NO_DEVICE_CHECK) return null
        val context = unknownProcessingContext ?: return null
        val observation = context.historicalSam ?: return null
        return observation.display.takeIf {
            clock.elapsedRealtimeMs() - it.capturedAtElapsedRealtimeMs in 0L..MAX_HISTORICAL_SAM_AGE_MS &&
                historicalSamOwnerIsCurrent(context, observation.modelGeneration)
        }
    }

    private fun historicalSamOwnerIsCurrent(context: UnknownProcessingContext, modelGeneration: Long): Boolean {
        val scope = scopeReader.runtime()
        return scope.foreground && !scope.detectorClosing && scope.epoch == context.walkEpoch &&
            scope.detectorGeneration == context.detectorGeneration && scope.arGeneration == context.arSessionGeneration &&
            scope.geometryVersion == context.diagnosticGeometry && scope.modelGeneration == modelGeneration &&
            isCurrentFrameGeneration(context.detectorGeneration, context.walkEpoch) &&
            context.frameQueue.isAccepting && unknownRuntimeService === context.service && unknownProcessingContext === context
    }

    internal interface CompletedArCapture : UnknownRuntimeAttachment {
        fun recordHistoricalDisplay(result: FastSamResult<UnknownRuntimeAttachment>)
    }

    fun clearGroupedSamPanel() = groupedLane.clear()

    fun advisoryDepthReader(key: AdvisoryDepthKey, token: FastSamFrameToken): AdvisoryRawDepthReader? {
        val source = unknownProcessingContext?.grouped ?: return null
        if (!source.advisoryDepth.matches(key, token)) return null
        return AdvisoryRawDepthReader(source.advisoryDepth, key, frameStateLock,
            currentSlot = { unknownProcessingContext?.grouped?.advisoryDepth }, sourceCurrent = source.current)
    }

    private inner class UnknownFrameAttachment(
        val context: UnknownProcessingContext,
        val capture: FrozenUnknownDepthCapture,
        val attempt: UnknownCaptureAttempt,
        val processingLease: UnknownCaptureProcessingLease,
        val captureLease: UnknownMaterialPointCaptureLease,
        val tactileJoin: UnknownTactileJoin? = null,
        val grouped: GroupedCapture? = null,
        val diagnosticAttempt: Long = 0,
        val modelGeneration: Long,
    ) : CompletedArCapture {
        override fun recordHistoricalDisplay(result: FastSamResult<UnknownRuntimeAttachment>) {
            val token = result.token
            if (!sameCapture(capture.token, token) || context.activeAttempt !== attempt) return
            val displayFresh = token.isFreshAt(clock.elapsedRealtimeNanos(), MAX_HISTORICAL_SAM_AGE_MS)
            if ((!displayFresh && recognitionLog == null) ||
                !historicalSamOwnerIsCurrent(context, modelGeneration)) return
            recognitionLog?.fastSam(context.identity, token, result.masks)
            if (!displayFresh) return

            // An invalidation racing this assignment can only affect its retired context.
            context.historicalSam = HistoricalSamObservation(modelGeneration, token.frameId,
                HistoricalSamDisplay(token.capturedElapsedNs / 1_000_000L, result.masks.size))
        }
    }

    private class UnknownFrameCopyClaim(val context: UnknownProcessingContext, val panel: GroupedSamPanel?,
        val distanceWindow: DisplayDistanceProbe.Window?, val recovery: Boolean) {
        val admissionFence = FastSamRuntimeService.AdmissionFence()
        var transferred = false // frameStateLock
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

    private data class UnknownFeedbackObservation(
        val context: UnknownProcessingContext,
        val batches: List<UnknownObjectFeedbackBatch>,
    )

    fun unknownFrameCaptureIsDue(nowMs: Long): Boolean {
        if (detectionInFlight()) { note(RecognitionStageReason.SAM_PRIMARY_BUSY); return false }
        if (unknownFrameCopyInFlight.get()) { note(RecognitionStageReason.SAM_COPY_BUSY); return false }
        if (recoveryClaim != null) return false
        val service = unknownRuntimeService ?: run { note(RecognitionStageReason.SAM_NO_SERVICE); return false }
        val state = service.stats()
        if (state.stopping || state.inflight || state.pending || state.copying) {
            note(if (state.stopping) RecognitionStageReason.SAM_STOPPING else RecognitionStageReason.SAM_SERVICE_BUSY)
            return false
        }
        val context = unknownProcessingContext?.takeIf { it.service === service } ?: return true
        // Backstop for an owner that terminated without a result callback. Do not invent a latency
        // sample; normal discards carry their actual completion time through onDiscard below.
        synchronized(frameStateLock) {
            context.activeAttempt?.takeIf {
                nowMs - it.ticket.startedAtElapsedRealtimeMs > liveSourceMaxAgeMs
            }?.let { cancelAttempt(context, it) }
        }
        return context.pacing.isDue(nowMs).also { if (!it) note(RecognitionStageReason.SAM_PACING, context.detectorGeneration) }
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
            val previous = unknownProcessingContext
            // Immutable binding fields; consult the queue only after the original binding guards passed.
            val firstChange = when {
                previous == null -> 0
                previous.service !== bound.service -> 1
                previous.detectorGeneration != generation -> 2
                previous.walkEpoch != epoch -> 4
                previous.arSessionGeneration != arGeneration -> 8
                previous.geometryId != token.geometryId -> 16
                previous.imageQuarterTurns != input.imageQuarterTurns -> 32
                !previous.frameQueue.isAccepting -> 64
                else -> return@synchronized previous
            }
            var changed = firstChange
            if (causal != null && previous != null) {
                if (previous.service !== bound.service) changed = changed or 1
                if (previous.detectorGeneration != generation) changed = changed or 2
                if (previous.walkEpoch != epoch) changed = changed or 4
                if (previous.arSessionGeneration != arGeneration) changed = changed or 8
                if (previous.geometryId != token.geometryId) changed = changed or 16
                if (previous.imageQuarterTurns != input.imageQuarterTurns) changed = changed or 32
            }
            invalidateForCausalOrigin(VisionResetOrigin.CONTEXT_REBIND)
            UnknownProcessingContext(unknownContextSequence.incrementAndGet(), bound.service, generation,
                epoch, arGeneration, token.geometryId, input.imageQuarterTurns, input.geometryVersion,
                scopeReader.runtime().stepLengthM, clock, services.minimumAuxiliaryIntervalMs(bound.service))
                .also {
                    unknownProcessingContext = it; latestUnknownFeedback = null
                    causal?.record(VisionCause.SAM_CONTEXT_CREATED, it.identity, generation.toLong(), arGeneration,
                        previous?.identity ?: 0, changed.toLong(), previous?.diagnosticGeometry ?: -1, input.geometryVersion)
                }
        }
    }

    private fun releaseUnknownFrameCopyClaim(claim: UnknownFrameCopyClaim?) = synchronized(frameStateLock) {
        if (claim != null && unknownFrameCopyOwner === claim) {
            claim.admissionFence.retire()
            unknownFrameCopyOwner = null
            unknownFrameCopyInFlight.set(false)
        }
        if (claim != null && recoveryClaim === claim && physicalFrameCopyOwner !== claim && !claim.transferred) {
            recoveryClaim = null
        }
    }

    /** Queue ownership bounds retained RGB input; only the shared worker owns physical conversion. */
    private fun beginPhysicalFrameCopy(claim: UnknownFrameCopyClaim): Boolean = synchronized(frameStateLock) {
        if (unknownFrameCopyOwner !== claim || unknownProcessingContext !== claim.context ||
            physicalFrameCopyOwner != null) return@synchronized false
        physicalFrameCopyOwner = claim
        true
    }

    private fun finishPhysicalFrameCopy(claim: UnknownFrameCopyClaim?) = synchronized(frameStateLock) {
        // Invalidation may release queued intent, but cannot end an executing conversion.
        if (claim != null && physicalFrameCopyOwner === claim) physicalFrameCopyOwner = null
        releaseUnknownFrameCopyClaim(claim)
    }

    /** The existing detector owner may wait for LK; the GL/UI queue and cancellation never do. */
    private fun processQueuedUnknownLumaFrame(context: UnknownProcessingContext, frame: UnknownQueuedLumaFrame) {
        try {
            if (frame.input.service !== context.service || !isUnknownCaptureContextCurrent(context, frame.processingLease)) {
                note(RecognitionStageReason.SAM_CONTEXT, context.detectorGeneration); return
            }
            val admission = context.materialPointTracker.offerOwnedLuma(frame.input.capture, clock.elapsedRealtimeMs())
            if (!admission.accepted) { note(RecognitionStageReason.SAM_TRACKING, context.detectorGeneration); return }
            if (!isUnknownCaptureContextCurrent(context, frame.processingLease)) { note(RecognitionStageReason.SAM_CONTEXT, context.detectorGeneration); return }
            val submission = frame.submission ?: return
            val input = submission.input
            val qualityObservation = input.qualityObservation
            observer.observeCamera(qualityObservation)
            val qualityAdmission = CameraDetectorAdmissionPolicy.admit(context.walkEpoch, clock.elapsedRealtimeMs(),
                qualityObservation, activeCameraFrameQualityProfile) {
                submitUnknownObjectFrame(context, input, submission.evidence,
                    context.detectorGeneration, context.walkEpoch, context.arSessionGeneration,
                    frame.input.capture.token.capturedElapsedNs / 1_000_000L, input.geometryVersion, submission.claim)
            }
            if (!qualityAdmission.detectorInvocationAllowed) note(RecognitionStageReason.SAM_QUALITY, context.detectorGeneration)
        } finally { finishPhysicalFrameCopy(frame.submission?.claim) }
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
        if (unknownRuntimeService !== service) { note(RecognitionStageReason.SAM_CURRENT_SERVICE, generation); return }
        val cameraFrame = input.cameraFrame
        val cameraTimestampNs = input.cameraTimestampNs ?: run { note(RecognitionStageReason.SAM_CAPTURE, generation); return }
        if (!runtimeRecognitionMatchesDepth(cameraTimestampNs, evidence.frameId, evidence.depthSnapshot)) { note(RecognitionStageReason.SAM_CAPTURE, generation); return }
        // Preserve the service's existing full-image geometry admission for LIVE_CAMERA.
        if (cameraFrame.cropRect != kr.co.hanium.dreamup.walksafe.inference.YuvCropRect.full(
                cameraFrame.width, cameraFrame.height,
            )
        ) { note(RecognitionStageReason.SAM_CROP, generation); return }
        if (service.stats().stopping) {
            note(RecognitionStageReason.SAM_STOPPING, generation)
            latestUnknownFeedback = null
            unknownRuntimeStatus = "추가 물체 인식 확인 필요"
            return
        }
        if (!isCurrentFrameGeneration(generation, epoch) ||
            !currentUnknownCaptureProcessingAllowsWork(evidence.processingLease, generation) || !isActivityForeground
        ) { note(RecognitionStageReason.SAM_PROCESSING_LEASE, generation); return }
        val token = input.unknownLuma?.takeIf { it.service === service }?.capture?.token ?: run { note(RecognitionStageReason.SAM_LUMA, generation); return }
        if (token.frameId != evidence.frameId || token.cpuImageTimestampNs != cameraTimestampNs ||
            token.geometryId != context.geometryId || context.imageQuarterTurns != evidence.imageQuarterTurns
        ) { note(RecognitionStageReason.SAM_CAPTURE, generation); return }
        // A service can discard an expired capture without calling the depth consumer. Do not let
        // its old pacing ticket prevent all later fresh work; never cancel an active native flight.
        context.activeAttempt?.let { old ->
            val state = service.stats()
            if (!state.inflight && !state.pending && !state.copying &&
                clock.elapsedRealtimeMs() - old.ticket.startedAtElapsedRealtimeMs > liveSourceMaxAgeMs
            ) {
                cancelAttempt(context, old)
            }
        }
        // This walking owner never replaces an existing pending/whole consumer flight.
        val serviceState = service.stats()
        if (serviceState.stopping || serviceState.inflight || serviceState.pending || serviceState.copying) { note(RecognitionStageReason.SAM_SERVICE_BUSY, generation); return }
        if (!scopeReader.execution().admission.permits(claim.recovery)) {
            note(RecognitionStageReason.SAM_AUXILIARY_HOLD, generation)
            return
        }
        val ticket = context.pacing.tryStart(capturedElapsedMs) ?: run { note(RecognitionStageReason.SAM_PACING, generation); return }
        val attempt = UnknownCaptureAttempt(token, ticket, context.pacing)
        context.activeAttempt = attempt
        var submitted = false
        var unattachedLease: UnknownMaterialPointCaptureLease? = null
        var tactileJoin: UnknownTactileJoin? = null
        var grouped: GroupedCapture? = null
        try {
            if (!token.isFreshAt(clock.elapsedRealtimeNanos(), liveSourceMaxAgeMs)) {
                note(RecognitionStageReason.SAM_STALE, generation)
                handleUnknownFrameDiscard(token, "stale_before_copy")
                return
            }
            val capture = FrozenUnknownDepthCapture.freeze(
                token, evidence.depthSnapshot,
                evidence.depthMapper?.imagePixelsToDepthUvMatrix(cameraFrame.width, cameraFrame.height),
                evidence.depthMapper?.frameId ?: evidence.frameId,
                evidence.motionContext,
                imageQuarterTurns = evidence.imageQuarterTurns,
            ) ?: run { note(RecognitionStageReason.SAM_FREEZE, generation); return }
            if (!isUnknownCaptureContextCurrent(context, evidence.processingLease)) { note(RecognitionStageReason.SAM_CONTEXT, generation); return }
            val reserved = context.materialPointTracker.reserveCapture(token, evidence.imageQuarterTurns,
                clock.elapsedRealtimeMs()).lease ?: run { note(RecognitionStageReason.SAM_RESERVATION, generation); return }
            unattachedLease = reserved
            synchronized(frameStateLock) {
                if (!isUnknownCaptureContextCurrent(context, evidence.processingLease) ||
                    context.activeAttempt !== attempt || !attempt.attachLease(reserved)
                ) { note(RecognitionStageReason.SAM_RESERVATION, generation); return }
                unattachedLease = null // The attempt now owns release on every terminal path.
                val receipt = input.timestampEvidence
                val config = reportRuntimeConfig
                if (receipt != null && config != null && evidence.modelGeneration == detectorLoadGeneration &&
                    receipt.cameraImageTimestampNs == token.cpuImageTimestampNs
                ) {
                    val deadline = token.capturedElapsedNs + UnknownObjectFeedbackPolicy.MAX_SOURCE_AGE_MS * 1_000_000L
                    val captureKey = TactileSemanticCapture(receipt, token, evidence.imageQuarterTurns, deadline)
                    context.tactileJoin?.capture?.cancel()
                    tactileJoin = UnknownTactileJoin(context, evidence.processingLease, evidence.modelGeneration,
                        reserved, TactileMaskCaptureJoin(captureKey, capture, config), visualGeometryVersion)
                        .also { context.tactileJoin = it }
                }
            }
            if (!beginPhysicalFrameCopy(claim)) { note(RecognitionStageReason.SAM_RESERVATION, generation); return }
            val rgb = input.cameraFrame.toArgb()
            if (!isUnknownCaptureContextCurrent(context, evidence.processingLease) || synchronized(frameStateLock) {
                    unknownProcessingContext !== context || unknownFrameCopyOwner !== claim || physicalFrameCopyOwner !== claim
                }) { note(RecognitionStageReason.SAM_CONTEXT, generation); return }
            val panel = claim.panel
            val receipt = input.timestampEvidence
            if (panel != null && receipt != null && receipt.cameraImageTimestampNs == token.cpuImageTimestampNs) {
                val join = GroupedSamJoin(receipt, token, evidence.imageQuarterTurns, geometryVersion)
                val modelGeneration = evidence.modelGeneration
                val sourceLease = evidence.processingLease
                val advisoryOwner = AdvisoryOwner(generation, epoch, arGeneration, geometryVersion, panel.id, evidence.imageQuarterTurns)
                val advisoryCapture = AdvisoryCapture(advisoryOwner, token.frameId, capturedElapsedMs, token.width, token.height)
                grouped = GroupedCapture(panel, join, AdvisoryRawDepthSlot(AdvisoryDepthKey(advisoryCapture, receipt), token),
                    claim.distanceWindow) {
                    val scope = scopeReader.runtime()
                    unknownProcessingContext === context && unknownRuntimeService === context.service &&
                        context.frameQueue.isAccepting && scope.foreground && !scope.detectorClosing &&
                        scope.epoch == epoch && scope.detectorGeneration == generation && scope.arGeneration == arGeneration &&
                        scope.modelGeneration == modelGeneration && scope.geometryVersion == geometryVersion &&
                        scopeReader.execution().let { it.admission.permits(claim.recovery) && it.thermalThrottled != true } &&
                        panel.current() && isUnknownCaptureContextCurrent(context, sourceLease)
                }
                synchronized(frameStateLock) {
                    if (unknownProcessingContext !== context || unknownFrameCopyOwner !== claim ||
                        physicalFrameCopyOwner !== claim) return
                    context.grouped?.let { it.advisoryDepth.retire(); it.join.retire() }
                    context.grouped = grouped
                }
            }
            if (BuildConfig.NO_DEVICE_CHECK && !scopeReader.execution().admission.permits(claim.recovery)) {
                note(RecognitionStageReason.SAM_AUXILIARY_HOLD, generation)
                return
            }
            note(RecognitionStageReason.SAM_SUBMIT_ATTEMPT, generation)
            val attemptId = causal?.nextId() ?: 0L
            val admission = submitReservedUnknownFrame(reserved) {
                causal?.record(VisionCause.SAM_SUBMIT, attemptId, generation.toLong(), arGeneration, context.identity,
                    geometryVersion)
                service.submitOwnedArgb(rgb.width, rgb.height, rgb.pixels, token,
                    UnknownFrameAttachment(context, capture, attempt, evidence.processingLease, reserved, tactileJoin,
                        grouped, attemptId, evidence.modelGeneration),
                    claim.admissionFence)
            }
            causal?.record(VisionCause.SAM_ADMISSION, attemptId, generation.toLong(), arGeneration, context.identity,
                admission.ordinal.toLong())
            submitted = admission == FastSamRuntimeService.Admission.ACCEPTED ||
                admission == FastSamRuntimeService.Admission.REPLACED_PENDING
            if (submitted && claim.recovery) {
                synchronized(frameStateLock) { claim.transferred = true }
                // Keep the lane through native and CPU-post drain, even when this geometry retires.
                service.consumerIdleFuture().whenComplete { _, _ ->
                    synchronized(frameStateLock) { if (recoveryClaim === claim) recoveryClaim = null }
                }
            }
            note(when (admission) {
                FastSamRuntimeService.Admission.ACCEPTED -> RecognitionStageReason.SAM_ACCEPTED
                FastSamRuntimeService.Admission.REPLACED_PENDING -> RecognitionStageReason.SAM_REPLACED_PENDING
                FastSamRuntimeService.Admission.STALE -> RecognitionStageReason.SAM_SUBMIT_STALE
                else -> RecognitionStageReason.SAM_SUBMIT_REJECTED
            }, generation)
            if (admission == FastSamRuntimeService.Admission.STALE) {
                handleUnknownFrameDiscard(token, "stale_during_copy")
            }
        } catch (error: RuntimeException) {
            note(RecognitionStageReason.SAM_SUBMIT_FAILURE, generation)
            if (isUnknownCaptureContextCurrent(context, evidence.processingLease)) {
                unknownRuntimeStatus = "추가 물체 프레임 확인 실패: ${error.javaClass.simpleName}"
            }
        } finally {
            if (!submitted) {
                grouped?.let {
                    synchronized(frameStateLock) { it.advisoryDepth.retire() }
                    it.join.retire()
                }
                tactileJoin?.let(::cancelUnknownTactileJoin)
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
        if (!attachment.attempt.claimResult()) { note(RecognitionStageReason.SAM_COMPLETION_DUPLICATE, context.detectorGeneration); return }
        note(RecognitionStageReason.SAM_COMPLETED, context.detectorGeneration)
        val started = clock.elapsedRealtimeMs()
        var diagnosticCompletedMs: Long? = null
        var diagnosticResult: UnknownDepthFrameResult? = null
        var diagnosticBatch: UnknownObjectFeedbackBatch? = null
        var diagnosticReason: String? = null
        var depthProcessingFailed = false
        try {
            if (!isUnknownCaptureContextCurrent(context, attachment.processingLease, noteCompletionRejection = true, diagnosticAttempt = attachment.diagnosticAttempt)) {
                note(RecognitionStageReason.SAM_COMPLETION_RETIRED, context.detectorGeneration)
                diagnosticCompletedMs = started
                diagnosticReason = "invalid_capture_runtime"
                return
            }
            attachment.tactileJoin?.let { join ->
                if (join.capture.recordMasks(result.token, result.masks)) scheduleUnknownTactileJoin(join)
            }
            attachment.grouped?.let { optional ->
                val cut = distanceCut?.begin(optional.distanceWindow, attachment.capture.token)
                runCatching { optional.advisoryDepth.complete(attachment.capture, result.token, result.masks, cut) }
                runCatching {
                    optional.join.recordMasks(attachment.capture, result.token, result.masks, cut)?.let {
                        groupedLane.offer(optional.panel.id, it, optional.current)
                    }
                }
            }
            val processed = try {
                processUnknownMaterialPointCapture(
                    context.pipeline, context.materialPointTracker,
                    attachment.capture, result.token, result.masks, started,
                    callbackStartedNs, context.materialPointTrackingConfig.maxExecutionNs,
                    captureLease = attachment.captureLease,
                    contextIsCurrent = { isUnknownCaptureContextCurrent(context, attachment.processingLease) },
                    elapsedRealtimeMs = clock::elapsedRealtimeMs,
                )
            } catch (error: RuntimeException) {
                if (!BuildConfig.NO_DEVICE_CHECK) throw error
                depthProcessingFailed = true
                diagnosticCompletedMs = clock.elapsedRealtimeMs()
                diagnosticReason = "depth_processing_failed:${error.javaClass.simpleName}"
                return
            }
            val completed = clock.elapsedRealtimeMs()
            diagnosticResult = processed
            if (!isUnknownCaptureContextCurrent(context, attachment.processingLease)) {
                diagnosticCompletedMs = completed
                diagnosticReason = "invalid_capture_runtime"
                return
            }
            if (!isUnknownContextCurrent(context)) {
                unknownRuntimeStatus = "추가 영역 ${result.masks.size}개 · Depth 일시 공백 · 거리 안내 대기"
                diagnosticCompletedMs = completed
                diagnosticReason = "invalid_metric_runtime"
                return
            }
            val batch = context.feedback.admit(
                outputs = (if (BuildConfig.NO_DEVICE_CHECK) {
                    processed.independentWarningObjectsByMaskIndex.values +
                        (processed.objects + processed.proximityObjects).map { it.copy(walkingObstacleCandidate = false) }
                } else processed.objects + processed.proximityObjects).map { output ->
                    output.copy(trackId = "unknown:${context.identity}:${output.trackId}")
                },
                sourceFrameId = result.token.frameId,
                sourceTimestampMs = attachment.capture.frameTimestampMs,
                sourceCapturedAtElapsedRealtimeNs = result.token.capturedElapsedNs,
                completedAtElapsedRealtimeMs = completed,
                sourceEpoch = context.walkEpoch,
                currentEpoch = scopeReader.runtime().epoch,
                nowElapsedRealtimeMs = completed,
                qualifiedDisplayTrackIds = processed.observations.filter { it.walkingSelection?.show == true }
                    .mapNotNull { it.proximityRegionId ?: it.trackId }
                    .mapTo(hashSetOf()) { "unknown:${context.identity}:$it" },
            )
            val published = synchronized(frameStateLock) {
                if (!isUnknownContextCurrent(context)) return@synchronized false
                val batches = UnknownObjectFeedbackPolicy.mergeRetainedRegions(
                    previous = latestUnknownFeedback?.takeIf { it.context === context }?.batches.orEmpty(),
                    fresh = batch,
                    retainedTrackIds = processed.retainedProximityRegionIds.mapTo(hashSetOf()) {
                        "unknown:${context.identity}:$it"
                    },
                    currentEpoch = context.walkEpoch,
                    nowMs = completed,
                )
                // Each retained region keeps its original capture and deadline alongside new depth.
                latestUnknownFeedback = batches.takeIf { it.isNotEmpty() }?.let { UnknownFeedbackObservation(context, it) }
                val measured = (processed.objects + processed.proximityObjects).count { it.source.metric && it.riskDistanceM != null }
                unknownRuntimeStatus = "추가 영역 ${result.masks.size}개 · 유효 거리 ${measured}개 · " +
                    "${completed - result.token.capturedElapsedNs / 1_000_000L}ms · ${result.runtime.actualBackend}"
                true
            }
            diagnosticCompletedMs = completed
            diagnosticBatch = if (published) batch else null
            diagnosticReason = if (published) null else "invalid_metric_runtime"
        } finally {
            val completed = attachment.attempt.complete(
                clock.elapsedRealtimeMs(),
                inferenceDurationMs = result.inferenceMs.toLong().coerceAtLeast(0L),
                thermalThrottled = latestInferenceThermalThrottled,
                loadObservation = latestUnknownLoadObservation?.takeIf {
                    clock.elapsedRealtimeMs() - it.observedAtElapsedRealtimeMs in 0L..1_000L
                },
            )
            if (completed && isUnknownCaptureContextCurrent(context, attachment.processingLease)) {
                val now = clock.elapsedRealtimeMs()
                val age = now - result.token.capturedElapsedNs / 1_000_000L
                val normal = latestInferenceThermalThrottled == false &&
                    runCatching { !scopeReader.powerSaveMode() }.getOrDefault(false)
                observer.observeLoad(now, normal, RuntimeLoadCompletion(
                    age, staleOrDropped = age > liveSourceMaxAgeMs,
                ))
            }
            clearAttempt(context, attachment.attempt)
            if (warningLog != null && diagnosticCompletedMs != null) {
                logFastSamCapture(result.token, result.masks.size, diagnosticCompletedMs, diagnosticResult,
                    batch = diagnosticBatch, captureReason = diagnosticReason, contextIdentity = context.identity)
            }
            if (BuildConfig.NO_DEVICE_CHECK && completed && (diagnosticResult != null || depthProcessingFailed)) {
                publishUnmeasuredRecognition(result, attachment, diagnosticResult, diagnosticBatch)
            }
        }
    }

    private fun publishUnmeasuredRecognition(
        result: FastSamResult<UnknownRuntimeAttachment>,
        attachment: UnknownFrameAttachment,
        processed: UnknownDepthFrameResult?,
        batch: UnknownObjectFeedbackBatch?,
    ) {
        val token = result.token
        if (token.source != FastSamFrameToken.Source.LIVE_CAMERA || !attachment.attempt.matches(token) ||
            !sameCapture(attachment.capture.token, token) || processed?.rejectionReason != null ||
            result.masks.any { it.imageWidth() != token.width || it.imageHeight() != token.height }
        ) return

        // Independent measurements include supported far masks omitted from the feedback batch.
        val measuredMasks = processed?.independentWarningObjectsByMaskIndex
        if (result.masks.indices.none { result.masks[it].area() > 0 && measuredMasks?.containsKey(it) != true }) return
        val now = clock.elapsedRealtimeMs()
        if (batch?.outputs?.any { it.measuredProximityRejection(now) == null } == true) return

        val context = attachment.context
        val processingLease = attachment.processingLease
        val modelGeneration = attachment.modelGeneration
        val isOwnerValid = {
            token.isFreshAt(clock.elapsedRealtimeNanos(), liveSourceMaxAgeMs) &&
                historicalSamOwnerIsCurrent(context, modelGeneration) &&
                isUnknownCaptureContextCurrent(context, processingLease)
        }
        if (isOwnerValid()) {
            observer.onUnmeasuredRecognition(token.frameId, token.capturedElapsedNs / 1_000_000L,
                context.walkEpoch, context.arSessionGeneration, isOwnerValid)
        }
    }

    private fun logFastSamCapture(
        token: FastSamFrameToken,
        maskCount: Int,
        completedMs: Long,
        processed: UnknownDepthFrameResult? = null,
        batch: UnknownObjectFeedbackBatch? = null,
        captureReason: String? = null,
        stage: String = "capture",
        contextIdentity: Long = 0L,
    ) {
        val log = warningLog ?: return
        val ageMs = completedMs - token.capturedElapsedNs / 1_000_000L
        val rejection = captureReason ?: processed?.rejectionReason
        if (maskCount == 0) {
            log("model=FASTSAM stage=$stage frame=${token.frameId} track=- mask_index=- " +
                "age_ms=$ageMs depth_confidence=- reason=${rejection ?: "no_masks"}")
            return
        }
        val outputs = batch?.outputs?.associateBy { it.trackId }
        val trackPrefix = "unknown:$contextIdentity:"
        for (index in 0 until minOf(maskCount, FastSamDecoder.MAX_DETECTIONS)) {
            val observations = processed?.observations
            val observation = observations?.getOrNull(index)?.takeIf { it.sourceDetectionIndex == index }
                ?: observations?.firstOrNull { it.sourceDetectionIndex == index }
            val track = (observation?.proximityRegionId ?: observation?.trackId)?.let { trackPrefix + it }
            val output = if (track != null) outputs?.get(track) else null
            // Report the exact warning measurement even if the candidate never made the batch.
            val depthOutput = processed?.independentWarningObjectsByMaskIndex?.get(index)
                ?: observation?.proximityRegionId?.let { id -> processed?.proximityObjects?.firstOrNull { it.trackId == id } }
                ?: observation?.trackId?.let { id -> processed?.objects?.firstOrNull { it.trackId == id } }
                ?: output
            val selection = observation?.walkingSelection
            val reason = rejection ?: observation?.suppressionReason ?: selection?.reason ?:
                observation?.depth?.reason ?: "no_observation"
            log("model=FASTSAM stage=$stage frame=${token.frameId} track=${track ?: "-"} " +
                "mask_index=$index age_ms=$ageMs reason=$reason frame_reason=${processed?.rejectionReason ?: "-"} " +
                "depth_status=${observation?.depth?.status ?: "-"} depth_reason=${observation?.depth?.reason ?: "-"} " +
                "selection_reason=${selection?.reason ?: "-"} selected_show=${selection?.show ?: "-"} " +
                "range_m=${depthOutput?.riskDistanceM ?: observation?.proximityDistanceM ?: "-"} " +
                "depth_confidence=${depthOutput.loggedDistanceConfidence() ?: "-"} source=${depthOutput?.source ?: "-"} " +
                "selected_warning_candidate=${selection?.warningCandidate ?: "-"} matched_batch_output=${output != null} " +
                "matched_batch_warning_candidate=${output?.walkingObstacleCandidate ?: "-"}")
        }
    }

    fun handleUnknownFrameDiscard(token: FastSamFrameToken, reason: String) {
        if (token.source != FastSamFrameToken.Source.LIVE_CAMERA) return
        val now = clock.elapsedRealtimeMs()
        val context = synchronized(frameStateLock) {
            val active = unknownProcessingContext ?: return
            active.grouped?.takeIf { sameCapture(it.join.token, token) }?.let {
                it.advisoryDepth.retire(); it.join.retire()
            }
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
            note(RecognitionStageReason.SAM_DISCARDED, active.detectorGeneration)

            active
        }
        if (warningLog != null && reason == "stale_after_decode") {
            val maskCount = context.historicalSam?.takeIf { it.frameId == token.frameId }?.display?.maskCount ?: 0
            logFastSamCapture(token, maskCount, now, captureReason = reason, stage = "native_discard")
        }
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

    private fun isUnknownContextCurrent(context: UnknownProcessingContext): Boolean =
        unknownProcessingContext === context && unknownRuntimeService === context.service && context.frameQueue.isAccepting &&
            isActivityForeground && !detectorClosing &&
            isCurrentFrameGeneration(context.detectorGeneration, context.walkEpoch) &&
            arSessionGeneration == context.arSessionGeneration &&
            currentRuntimeMetricOutputAllowsWork(context.arSessionGeneration)

    private fun cancelUnknownTactileJoin(join: UnknownTactileJoin) = synchronized(frameStateLock) {
        join.capture.cancel()
        if (join.context.tactileJoin === join) join.context.tactileJoin = null
    }

    fun recordCompletedNamedTactileCapture(
        input: UnknownCaptureFrameInput, snapshot: DetectionSnapshot, result: AndroidDetectionResult,
    ) {
        val context = unknownProcessingContext
        context?.grouped?.let { optional ->
            if (input.unknownLuma?.service === context.service) runCatching {
                optional.join.recordNamed(input.timestampEvidence, snapshot, result)?.let {
                    groupedLane.offer(optional.panel.id, it, optional.current)
                }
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
        noteCompletionRejection: Boolean = false,
        diagnosticAttempt: Long = 0,
    ): Boolean {
        // Evaluate the original predicates once, in order. Only the first completion guard
        // emits these reasons; later checks (including cleanup) must not attribute a second cause.
        val current = unknownProcessingContext
        val rejection = when {
            current !== context -> RecognitionStageReason.SAM_COMPLETION_CONTEXT
            unknownRuntimeService !== context.service -> RecognitionStageReason.SAM_COMPLETION_SERVICE
            !context.frameQueue.isAccepting -> RecognitionStageReason.SAM_COMPLETION_QUEUE
            !isActivityForeground -> RecognitionStageReason.SAM_COMPLETION_BACKGROUND
            detectorClosing -> RecognitionStageReason.SAM_COMPLETION_CLOSING
            !isCurrentFrameGeneration(context.detectorGeneration, context.walkEpoch) ->
                RecognitionStageReason.SAM_COMPLETION_FRAME_OWNER
            context.arSessionGeneration != capture.arLease.generation -> RecognitionStageReason.SAM_COMPLETION_AR_GENERATION
            else -> return currentUnknownCaptureProcessingAllowsWork(capture, context.detectorGeneration,
                diagnosticAttempt, if (diagnosticAttempt != 0L) context.identity else 0L)
        }
        if (noteCompletionRejection) {
            if (diagnosticAttempt != 0L) causal?.record(VisionCause.SAM_COMPLETION, diagnosticAttempt,
                context.detectorGeneration.toLong(), context.arSessionGeneration,
                context.identity, current?.identity ?: 0, rejection.ordinal.toLong() + 1L)
            note(rejection, context.detectorGeneration)
        }
        return false
    }

    fun freshUnknownFeedbackBatches(nowMs: Long): List<UnknownObjectFeedbackBatch> {
        val observation = latestUnknownFeedback ?: return emptyList()
        if (!isUnknownContextCurrent(observation.context)) return emptyList()
        val epoch = scopeReader.runtime().epoch
        return observation.batches.filter { it.sourceEpoch == epoch && it.isFreshAt(nowMs) }
    }

    fun currentUnknownCaptureProcessingAllowsWork(capture: UnknownCaptureProcessingLease, generation: Int? = null,
        diagnosticAttempt: Long = 0, diagnosticContext: Long = 0): Boolean =
    scopeReader.withDepthAuthority(capture) { authority ->
        val nowMs = clock.elapsedRealtimeMs()
        fun gate(allowed: Boolean, reason: RecognitionStageReason): Boolean {
            if (!allowed) {
                if (diagnosticAttempt != 0L) causal?.record(VisionCause.SAM_COMPLETION, diagnosticAttempt,
                    generation?.toLong() ?: -1, capture.arLease.generation,
                    diagnosticContext, diagnosticContext, reason.ordinal.toLong() + 1L)
                note(reason, generation)
            }
            return allowed
        }
        val allowed = gate(capture.frameId > 0L, RecognitionStageReason.SAM_CAPTURE) &&
            gate(capture.frameId <= authority.latestFrameTimestampNs, RecognitionStageReason.SAM_CAPTURE) &&
            gate(nowMs - capture.capturedAtElapsedRealtimeMs in 0L..liveSourceMaxAgeMs, RecognitionStageReason.SAM_STALE) &&
            gate(capture.gapDeadlineElapsedRealtimeMs == null || nowMs <= capture.gapDeadlineElapsedRealtimeMs, RecognitionStageReason.SAM_STALE) &&
            gate(authority.visualFrameTracking, RecognitionStageReason.SAM_TRACKING) &&
            gate(authority.visualOutputAllowsWork(), RecognitionStageReason.SAM_VISUAL_LEASE)
        if (allowed && diagnosticAttempt != 0L) causal?.record(VisionCause.SAM_COMPLETION, diagnosticAttempt,
            generation?.toLong() ?: -1, capture.arLease.generation, diagnosticContext, diagnosticContext, 0)
        allowed
    }

    fun scheduleUnknownDetectionIfDue(
        recognitionInput: UnknownCaptureFrameInput?, snapshot: DepthFrameSnapshot,
        frameId: Long, capturedElapsedMs: Long, generation: Int, epoch: WalkRuntimeEpoch,
        processingLease: UnknownCaptureProcessingLease,
        evidenceSupplier: () -> UnknownCaptureEvidence,
    ) {
        val input = recognitionInput ?: run { note(RecognitionStageReason.SAM_INPUT, generation); return }
        val luma = input.unknownLuma ?: run { note(RecognitionStageReason.SAM_LUMA, generation); return }
        if (!runtimeRecognitionMatchesDepth(input.cameraTimestampNs, frameId, snapshot)) { note(RecognitionStageReason.SAM_CAPTURE, generation); return }
        if (luma.capture.token.frameId != frameId ||
            luma.capture.token.capturedElapsedNs != capturedElapsedMs * 1_000_000L) { note(RecognitionStageReason.SAM_CAPTURE, generation); return }
        if (!currentUnknownCaptureProcessingAllowsWork(processingLease, generation)) { note(RecognitionStageReason.SAM_PROCESSING_LEASE, generation); return }
        val context = getOrCreateUnknownProcessingContext(input, generation, epoch, processingLease.arLease.generation) ?: run { note(RecognitionStageReason.SAM_CONTEXT, generation); return }
        var claim: UnknownFrameCopyClaim? = null
        var queued = false
        try {
            val selected = synchronized(frameStateLock) {
                if (!isUnknownCaptureContextCurrent(context, processingLease)) { note(RecognitionStageReason.SAM_CONTEXT, generation); return }
                val admission = if (BuildConfig.NO_DEVICE_CHECK) scopeReader.execution().admission
                    else AuxiliaryInferenceAdmission.REGULAR
                val recovery = admission == AuxiliaryInferenceAdmission.LOAD_RECOVERY
                val recoveryDue = !recovery || lastAuxiliaryClaimAtMs < 0 ||
                    capturedElapsedMs - lastAuxiliaryClaimAtMs >= AUXILIARY_LOAD_RECOVERY_INTERVAL_MS
                val due = admission.canSubmit && recoveryDue && unknownFrameCaptureIsDue(capturedElapsedMs)
                if (!admission.canSubmit) note(RecognitionStageReason.SAM_AUXILIARY_HOLD, generation)
                // Only a recovery claim blocks the named lane while queued. Ordinary claims
                // keep the existing FIFO handoff and block only during physical RGB conversion.
                selectUnknownAvailableFrameForQueue(due) {
                    if (!unknownFrameCopyInFlight.compareAndSet(false, true)) { note(RecognitionStageReason.SAM_COPY_BUSY, generation); false }
                    else {
                        val panel = groupedSamPanel()
                        claim = UnknownFrameCopyClaim(context, panel, panel?.let { distanceCut?.bind(it.id, context.walkEpoch) },
                            recovery).also {
                            unknownFrameCopyOwner = it
                            lastAuxiliaryClaimAtMs = capturedElapsedMs
                            if (recovery) recoveryClaim = it
                        }
                        true
                    }
                } ?: return
            }
            // This supplier runs before enqueue and is never retained by the non-GL queue.
            val submission = if (selected) UnknownFrameSubmission(input, evidenceSupplier(), requireNotNull(claim)) else null
            queued = context.frameQueue.enqueue(UnknownQueuedLumaFrame(luma, processingLease, submission),
                schedule = { detectorExecutor.execute(it) },
                process = { processQueuedUnknownLumaFrame(context, it) },
                discard = { releaseUnknownFrameCopyClaim(it.submission?.claim) })
            note(if (queued) RecognitionStageReason.SAM_QUEUED else RecognitionStageReason.SAM_QUEUE_REJECTED, generation)
        } catch (error: RuntimeException) {
            note(RecognitionStageReason.SAM_QUEUE_FAILURE, generation)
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
        origin: VisionResetOrigin = VisionResetOrigin.RUNTIME_CLEANUP,
        resetId: Long = 0,
    ) = synchronized(frameStateLock) {
        val invalidatedContext = unknownProcessingContext
        // Close exact pending admission before clearing context or running retirement callbacks.
        unknownFrameCopyOwner?.takeIf { it.context === invalidatedContext }?.let(::releaseUnknownFrameCopyClaim)
        invalidatedContext?.tactileJoin?.let(::cancelUnknownTactileJoin)
        invalidatedContext?.grouped?.let { it.advisoryDepth.retire(); it.join.retire() }
        groupedLane.clear()
        unknownProcessingContext = null
        if (invalidatedContext != null) causal?.record(VisionCause.SAM_CONTEXT_CLEARED, invalidatedContext.identity,
            invalidatedContext.detectorGeneration.toLong(), invalidatedContext.arSessionGeneration,
            origin.ordinal.toLong(), resetId, invalidatedContext.diagnosticGeometry)
        latestUnknownFeedback = null
        var resetSchedulingFailure: RuntimeException? = null
        invalidatedContext?.let { context ->
            context.frameQueue.invalidate { releaseUnknownFrameCopyClaim(it.submission?.claim) }
            context.activeAttempt?.retireCaptureLease()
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
        resetSchedulingFailure?.let { throw it }
    }

    private companion object {
        val liveSourceMaxAgeMs = UnknownObjectFeedbackPolicy.liveSourceMaxAgeMs(BuildConfig.NO_DEVICE_CHECK)
        const val MAX_HISTORICAL_SAM_AGE_MS = 2_500L
    }
}

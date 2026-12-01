package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import com.google.ar.core.Coordinates2d
import com.google.ar.core.TrackingState
import kr.co.hanium.dreamup.walksafe.AndroidRiskSelectionPolicy
import kr.co.hanium.dreamup.walksafe.PrimaryTrackingPriorityPolicy
import kr.co.hanium.dreamup.walksafe.UprightCameraImage
import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.feedback.DEMO_MEASURED_WARNING_MAX_AGE_MS
import kr.co.hanium.dreamup.walksafe.feedback.EARLY_YOLO_WARNING_MAX_M
import kr.co.hanium.dreamup.walksafe.feedback.checkedObstacleFeedbackAllowed
import kr.co.hanium.dreamup.walksafe.feedback.hasEarlyYoloCorridorEvidence
import kr.co.hanium.dreamup.walksafe.feedback.inEarlyYoloWarningRange
import kr.co.hanium.dreamup.walksafe.feedback.isExcludedObstacleYoloClass
import kr.co.hanium.dreamup.walksafe.feedback.proximityFeedbackOutput
import kr.co.hanium.dreamup.walksafe.feedback.MeasuredProximityRejection
import kr.co.hanium.dreamup.walksafe.feedback.measuredProximityRejection
import kr.co.hanium.dreamup.walksafe.feedback.isMeasuredProximityWarning
import kr.co.hanium.dreamup.walksafe.feedback.usesMeasuredProximity
import kr.co.hanium.dreamup.walksafe.inference.tracking.GrayTrackingFrame
import kr.co.hanium.dreamup.walksafe.navigation.CurrentTrackedFrameEvidence
import kr.co.hanium.dreamup.walksafe.navigation.TactileCurrentFrameDiagnostics
import kr.co.hanium.dreamup.walksafe.navigation.TactileSnapshotFrameResult
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.runtime.vision.loggedDistanceConfidence
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay

/** Actual frame transaction: acquire, qualify, synthesize and publish, all on the original GL call. */
internal class FramePipelineController<L : Any, Q, S, R>(
    private val frameStateLock: Any,
    private val render: ArFrameRenderController<L, Q>,
    private val runtime: FrameRuntimePeer<L, Q>,
    private val scheduling: FrameDetectionSchedulingPeer<L>,
    private val synthesis: FrameSynthesisController,
    private val geometry: ArFrameGeometryFreezer,
    private val route: FrameRouteEvidencePeer,
    private val tactile: FrameTactileResultPeer<L, S, R>,
    private val risk: FrameRiskOutputPeer<R>,
    private val recording: FrameRecordingPeer,
    private val presentation: () -> FramePresentationController<L>,
    private val publication: FramePublicationController<L, S, R>,
    private val noDetectionStatus: (DepthFrameSnapshot) -> String,
    private val clock: ArFrameClock,
    private val recognitionStages: RecognitionStageDiagnostics = RecognitionStageDiagnostics.NONE,
    private val exactCaptureProximity: Boolean = false,
    private val warningLog: ((String) -> Unit)? = null,
    private val progressLog: ((String) -> Unit)? = null,
) {
    private data class Qualified<L : Any, Q>(val source: ScopedArFrameCapture<L, Q>,
        val epoch: WalkRuntimeEpoch, val gray: GrayTrackingFrame?, val tracking: Boolean,
        val detection: DetectionSnapshot, val selection: FrameOverlaySelection)

    private var loggedFrameId: Long? = null
    private var loggedCaptureAtMs: Long? = null
    private var loggedStage: String? = null
    private var loggedAuxiliaryFrameId: Long? = null
    private var lastProgressAtMs: Long? = null

    fun draw() = render.draw { source ->
        val qualified = qualify(source) ?: return@draw
        val outputs = synthesize(qualified)
        logProgress(source, qualified.detection, outputs)
        if (outputs == null) return@draw
        publication.publish(outputs) { source.frame.timestamp }
    }

    /** Repeated frames still reach the original metric-loss gate before duplicate admission. */
    private fun qualify(source: ScopedArFrameCapture<L, Q>): Qualified<L, Q>? {
        if (!runtime.runtimePurpose(source.resources.purpose) || !runtime.startupConfirmed()) {
            runtime.revokeMetricOutput(); return null
        }
        val epoch = runtime.runtimeEpochOrNull()
        if (epoch == null) { runtime.revokeMetricOutput(); return null }
        runtime.updateMetricOutput(source, epoch)
        val native = source.frame
        val lease = source.resources.originalLease
        if (!synthesis.admitRuntimeFrame(source.frameGeneration, epoch) { native.timestamp }) return null
        val fps = runtime.expectedCameraFps(lease)
        runtime.observeRuntimeFrame(fps) { native.camera.trackingState == TrackingState.TRACKING }
        val input = source.recognition?.input?.copy(timestampEvidence = source.recognition.timestampEvidence)
        if (input != null && FrameRecognitionAdmission.matchesDepth(input.cameraTimestampNs,
                source.originalFrameTimestampNs, source.snapshot)) {
            geometry.captureScreenMapping(native, source.originalFrameTimestampNs, source.capturedElapsedMs, input.geometryVersion)
        }
        val gray = synthesis.captureVisualTrackingFrame(input, source.snapshot, source.frameGeneration, epoch)
        scheduling.scheduleUnknown(input, native, source.snapshot, source.capturedElapsedMs,
            source.frameGeneration, epoch, lease)
        scheduling.scheduleNamed(input, lease, native, source.timestampMs, source.wallClockMs,
            source.capturedElapsedMs, source.snapshot, source.frameGeneration, epoch, source.resources.generation, gray)
        val tracking = native.camera.trackingState == TrackingState.TRACKING
        if (!runtime.visualOutputAllowsWork(lease, native.timestamp, tracking)) {
            recording.acquisitionFailures(source.resources.provider, source.capturedElapsedMs)
            val observed = synthesis.detectionSnapshot
            val frameId = native.timestamp
            val uiScope = FramePresentationScope(source.frameGeneration, epoch, lease,
                source.resources.generation, source.capturedElapsedMs, frameId, tracking)
            logWarning(observed, if (tracking) "VISUAL_OUTPUT_BLOCKED" else "ARCORE_NOT_TRACKING")
            logProgress(source, observed, null)
            recognitionStages.note(source.frameGeneration.toLong(), RecognitionStageReason.VISUAL_LEASE_DENIED)
            val sourceAt = observed.capturedAtElapsedRealtimeMs
            val recent = observed.completedAtMs != null && sourceAt != null &&
                source.capturedElapsedMs - sourceAt in 0L..MAX_OVERLAY_AGE_MS
            if (observed.completedAtMs == null)
                recognitionStages.note(source.frameGeneration.toLong(), RecognitionStageReason.DISPLAY_SNAPSHOT_MISSING)
            else if (!recent)
                recognitionStages.note(source.frameGeneration.toLong(), RecognitionStageReason.DISPLAY_SNAPSHOT_STALE)
            // A fresh result can still name the last sighting. Its box belongs to the
            // captured image and cannot be projected onto a later image without tracking.
            val sameImage = recent && observed.captureFrameId == frameId &&
                (observed.frameEvidence?.frameId ?: frameId) == frameId
            val imageWidth = observed.imageWidth.takeIf { sameImage }
            val imageHeight = observed.imageHeight.takeIf { sameImage }
            presentation().showRecognition(uiScope) {
                geometry.recognitionFrame(native, if (recent) observed.detections else emptyList(), emptyList(),
                    imageWidth, imageHeight, sourceAt ?: source.capturedElapsedMs, source.capturedElapsedMs, recent,
                    if (recent && !sameImage) "최근 인식 · 현재 위치와 거리 미확인" else "추적/깊이 확인 대기 · 거리 미확인")
            }
            presentation().showUnavailable(source.capturedElapsedMs, source.frameGeneration, epoch, lease) {
                val boxes = geometry.buildDebugOverlayBoxes(native, observed.detections, null, imageWidth, imageHeight)
                val message = "ARCore ${native.camera.trackingState}\n${noDetectionStatus(source.snapshot)}\n" +
                    observed.debugStatusText(source.wallClockMs, source.timestampMs, MAX_OVERLAY_AGE_MS, MAX_OVERLAY_DELTA_MS) +
                    "\ndepthAcquisitionFailures=${source.resources.provider.runtimeAcquisitionDiagnostics()}"
                FrameUnavailableProjection(boxes, frameId, sourceAt, sameImage, message)
            }
            return null
        }
        val detection = synthesis.detectionSnapshot
        val selection = synchronized(frameStateLock) {
            if (!runtime.ownsFrame(source.frameGeneration, epoch)) return null
            synthesis.selectOverlayDetections(detection, source.wallClockMs, source.timestampMs)
        }
        return Qualified(source, epoch, gray, tracking, detection, selection)
    }

    private fun synthesize(q: Qualified<L, Q>): FramePublicationPacket<L, R>? {
        val source = q.source
        val native = source.frame
        val lease = source.resources.originalLease
        val generation = source.frameGeneration
        val arGeneration = source.resources.generation
        val epoch = q.epoch
        val detection = q.detection
        val decision = clock.elapsedRealtimeMs()
        val diagnoseExact = exactCaptureProximity && warningLog != null && detection.detections.isNotEmpty() &&
            !(loggedFrameId == detection.captureFrameId && loggedCaptureAtMs == detection.capturedAtElapsedRealtimeMs &&
                loggedStage == "MEASUREMENT")
        val depthRejections = if (diagnoseExact) mutableMapOf<Int, DepthMeasurementRejection>() else null
        val recognitionPanel = presentation().recognitionPanelId
        val frozen = if (!detection.originalCaptureOnly && runtime.metricOutputAllowsWork(arGeneration)) tactile.prepareFrozen(detection,
            source.wallClockMs, source.timestampMs, decision) { evidence, detections ->
            synthesis.processFrozenDepth(detection, evidence, detections, generation, epoch, depthRejections, recognitionPanel)
        } else null
        val frozenOutputs = frozen?.frame?.guidance?.outputs.orEmpty()
        if (frozen?.frame?.depthProcessingAttempted == true) tactile.recordFrozen(detection, frozenOutputs)
        val priorities = PrimaryTrackingPriorityPolicy.schedulingIndices(detection.detections, frozenOutputs,
            detection.frameEvidence?.frameId ?: 0L, detection.sourceAgeMs(source.wallClockMs))
        val trackingStarted = clock.elapsedRealtimeMs()
        val dispatch = synthesis.trackSource(detection, q.gray, generation, epoch, priorities)
        if (dispatch === FrameSourceTracking.Retired) return null
        val tracking = (dispatch as FrameSourceTracking.Evaluated).result
        if (tracking?.redetectRequested == true) runtime.requestEarlyDetection(clock.elapsedRealtimeMs())
        runtime.recordTrackingLoad(source.snapshot, { native.timestamp }, source.depthProcessingMs,
            trackingStarted, q.gray != null, { synthesis.trackingBudgetNs })
        val evidence = if (q.gray != null && tracking != null) {
            val basis = FloatArray(6)
            native.transformCoordinates2d(Coordinates2d.IMAGE_NORMALIZED,
                floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), Coordinates2d.VIEW, basis)
            val turns = UprightCameraImage.quarterTurns(basis)
            if (turns == null) null else DetectionFrameEvidence(native.timestamp, source.timestampMs,
                source.snapshot, geometry.createFrozenDepthMapper(native, native.timestamp, q.gray.sourceWidth,
                    q.gray.sourceHeight, source.snapshot, allowMissingDepth = true),
                route.projectionContext(native, source.capturedElapsedMs), route.motionContext(source.capturedElapsedMs),
                route.navigationActive(), route.tmapOnRoute(), visualFrameKey = q.gray.key, imageQuarterTurns = turns)
        } else null
        val observation = if (tracking != null && evidence != null)
            CurrentTrackedFrameEvidence.fromTrackingResult(detection, tracking, evidence, clock.elapsedRealtimeMs()) else null
        val displayOnly = observation?.observation?.displayOnlyDetections.orEmpty()
        val visible = observation?.observation?.overlayDetections.orEmpty()
        val overlays = if (displayOnly.isEmpty()) visible else observation?.observation?.trackedObservations.orEmpty().mapNotNull { it.geometry }
        val overlayCount = visible.size
        var diagnostics = q.selection.debugState.copy(selection = "current_visual_observation",
            detectionCount = overlayCount, holdApplied = false)
        synthesis.recordTrackingStatus(tracking, overlays.size)
        if (!runtime.visualOutputAllowsWork(lease, native.timestamp, q.tracking)) return null
        val tactileAt = clock.elapsedRealtimeMs()
        val uiScope = FramePresentationScope(generation, epoch, lease, arGeneration, source.capturedElapsedMs,
            source.originalFrameTimestampNs, q.tracking)
        val frozenFrame = frozen?.frame
        val metricAllowed = exactCaptureProximity && runtime.metricOutputAllowsWork(arGeneration)
        val latePrimary = if (metricAllowed && route.navigationActive())
            synthesis.latePrimaryWarningSnapshot(generation, epoch) else null
        val warningDetection = latePrimary ?: detection
        val diagnoseLatePrimary = latePrimary != null && warningLog != null &&
            (loggedFrameId != latePrimary.captureFrameId || loggedCaptureAtMs != latePrimary.capturedAtElapsedRealtimeMs ||
                loggedStage != "MEASUREMENT")
        fun measureOriginal(detection: DetectionSnapshot, auxiliary: Boolean): ExactYoloProximity {
            val capture = detection.frameEvidence
            val captureAt = detection.capturedAtElapsedRealtimeMs
            val denial = when {
                !metricAllowed -> "METRIC_OUTPUT_BLOCKED"
                detection.partial || detection.completedAtMs == null -> "DETECTION_INCOMPLETE"
                captureAt == null || captureAt !in 0L..tactileAt -> "CAPTURE_CLOCK_MISSING"
                tactileAt - captureAt > DEMO_MEASURED_WARNING_MAX_AGE_MS -> "CAPTURE_EXPIRED"
                capture == null || capture.frameId != detection.captureFrameId ||
                    capture.frameTimestampMs != detection.frameTimestampMs ||
                    capture.frameId !in 1L..source.originalFrameTimestampNs ||
                    capture.depthSnapshot.frameTimestampNs != capture.frameId ||
                    capture.geometryVersion != synthesis.geometryVersion ||
                    capture.tactileContext.captureFrameId != capture.frameId -> "CAPTURE_IDENTITY_MISMATCH"
                capture.depthMapper?.frameId != capture.frameId -> "DEPTH_MAPPER_UNAVAILABLE"
                else -> null
            }
            return if (denial != null) ExactYoloProximity(captureRejection = denial) else {
                val exact = requireNotNull(capture)
                val existing = frozenOutputs.takeIf { !auxiliary && frozenFrame?.matchedEvidence === exact &&
                    frozenFrame.depthProcessingAttempted && frozenFrame.depthDetections === detection.detections }
                val rejections = when {
                    auxiliary -> if (warningLog != null && loggedAuxiliaryFrameId != detection.captureFrameId)
                        mutableMapOf() else null
                    latePrimary != null -> if (diagnoseLatePrimary) mutableMapOf() else null
                    else -> depthRejections
                }
                synthesis.exactCapturedProximity(detection, exact, requireNotNull(captureAt), existing,
                    generation, epoch, rejections, auxiliary, recognitionPanel.takeUnless { auxiliary })
            }
        }
        val originalMeasurements = if (exactCaptureProximity) measureOriginal(warningDetection, auxiliary = false) else null
        val auxiliary = if (exactCaptureProximity && route.navigationActive()) synthesis.auxiliarySnapshot(generation, epoch) else null
        val auxiliaryMeasurements = auxiliary?.let { measureOriginal(it, auxiliary = true) }
        val currentFrameTracking = q.tracking
        var issued: FrameTactileSource<S>? = null
        val raw = synchronized(frameStateLock) {
            val sourceLease = tactile.currentSource(epoch, generation, arGeneration, { native.timestamp },
                source.capturedElapsedMs, source.snapshot.cameraImageTimestampNs, { synthesis.geometryVersion })
            issued = sourceLease
            tactile.coordinator().processTrackedObservation(frame = observation,
                observationDiagnostics = TactileCurrentFrameDiagnostics.fromCapture(detection, q.gray?.key, evidence, tracking, observation, tactileAt),
                nowElapsedRealtimeMs = tactileAt, navigationActiveNow = route.navigationActive(), tmapOnRouteNow = route.tmapOnRoute(),
                activeRouteId = sourceLease.routeId, activeRouteProgress = sourceLease.routeProgress) { current, capture ->
                synthesis.processCurrentDepth(current, capture, generation, epoch) {
                    runtime.visualOutputAllowsWork(lease, native.timestamp, q.tracking)
                }
            }
        }
        val sourceLease = issued ?: return null
        val fallbackRejections = if (diagnoseLatePrimary || latePrimary == null && diagnoseExact)
            mutableMapOf<Int, String>() else null
        val exactWarnings = originalMeasurements?.outputs
            ?.takeIf { warningDetection.frameEvidence?.geometryVersion == sourceLease.geometryVersion }
            .orEmpty().mapNotNull { output ->
                // Detection indices from the old working snapshot do not identify the new source.
                val current = if (warningDetection === detection) raw.guidance.outputs else emptyList()
                originalCaptureWarningFallback(output, warningDetection.detections.size, current, tactileAt,
                    onRejection = { reason -> output.sourceDetectionIndex?.let { fallbackRejections?.put(it, reason) } },
                    earlyYoloProximity = synthesis.earlyYoloProximity,
                    screenCenterAllows = geometry::screenCenterAllows)
            }
        if (originalMeasurements != null) {
            val rejection = originalMeasurements.captureRejection ?: "CAPTURE_IDENTITY_MISMATCH".takeIf {
                warningDetection.frameEvidence?.geometryVersion != sourceLease.geometryVersion
            }
            logWarning(warningDetection, rejection ?: "MEASUREMENT", originalMeasurements.outputs, tactileAt,
                originalMeasurements.rejections, fallbackRejections.orEmpty(), latePrimary = latePrimary != null)
        }
        val auxiliaryWarnings = if (auxiliary != null && auxiliaryMeasurements != null &&
            auxiliary.frameEvidence?.geometryVersion == sourceLease.geometryVersion) {
            val rejections = if (warningLog != null && loggedAuxiliaryFrameId != auxiliary.captureFrameId)
                mutableMapOf<Int, String>() else null
            val accepted = auxiliaryMeasurements.outputs.mapNotNull { output ->
                // The primary tracker owns different detection indices.
                originalCaptureWarningFallback(output, auxiliary.detections.size, emptyList(), tactileAt,
                    onRejection = { reason -> output.sourceDetectionIndex?.let { rejections?.put(it, reason) } },
                    earlyYoloProximity = synthesis.earlyYoloProximity,
                    screenCenterAllows = geometry::screenCenterAllows)
            }
            logWarning(auxiliary, auxiliaryMeasurements.captureRejection ?: "MEASUREMENT", auxiliaryMeasurements.outputs,
                tactileAt, auxiliaryMeasurements.rejections, rejections.orEmpty(), auxiliary = true)
            accepted
        } else emptyList()
        var frame: TactileSnapshotFrameResult? = null
        var receipt: R? = null
        if (!tactile.consume(sourceLease.issued, raw, {
                sourceLease.geometryVersion == synthesis.geometryVersion &&
                    sourceLease.owner.feedbackLifecycleGeneration == tactile.feedbackLifecycleGeneration() &&
                    runtime.ownsFrame(generation, epoch) && runtime.visualOutputAllowsWork(lease, native.timestamp, currentFrameTracking)
            }) { accepted, token ->
                if (tactile.publishReference(accepted, sourceLease.owner, token)) { frame = accepted; receipt = token }
            }) return null
        val result = frame ?: return null
        val token = receipt ?: return null
        // This closure retains only the actual receipt and scalar/lease context, never native or source.
        val sourceGeometry = sourceLease.geometryVersion
        val sourceCurrent = {
            tactile.resultIsCurrent(token) && runtime.ownsFrame(generation, epoch) && runtime.leaseIsCurrent(lease) &&
                synthesis.geometryVersion == sourceGeometry
        }
        tactile.crosswalkReference(sourceLease.owner, lease, sourceCurrent)
        val matched = result.matchedEvidence
        val depthDetections = result.depthDetections
        val depthInputs = if (matched?.depthMapper == null) emptyList() else depthDetections
        val outputs = AndroidRiskSelectionPolicy.resolveConflictingStateFeedback(result.guidance.outputs, clock.elapsedRealtimeMs())
        val best = AndroidRiskSelectionPolicy.selectBestOutput(outputs)
        val report = AndroidRiskSelectionPolicy.selectReportOutput(frozenOutputs)
        val automatic = AndroidRiskSelectionPolicy.selectAutomaticReportOutput(frozenOutputs)
        val independent = risk.freshIndependentOutputs(clock.elapsedRealtimeMs())
        val prioritized = AndroidRiskSelectionPolicy.prioritizedFeedbackOutputs(outputs + independent.flatMap { it.outputs })
            .filter { !exactCaptureProximity || !usesMeasuredProximity(it.className) ||
                it.userFacing.messageLevel == MessageLevel.STOP || geometry.screenCenterAllows(it) }
        val gate = prioritized.firstOrNull { it.source.metric && !it.isMeasuredProximityWarning() &&
            (!exactCaptureProximity || it.checkedObstacleFeedbackAllowed(tactileAt)) &&
            it.confidence.finalScore >= FEEDBACK_MIN_DEPTH_CONFIDENCE }
            ?: exactWarnings.firstOrNull { !it.hasEarlyYoloCorridorEvidence() }
            ?: auxiliaryWarnings.firstOrNull { !it.hasEarlyYoloCorridorEvidence() }
            ?: prioritized.firstOrNull { it.isMeasuredProximityWarning() && it.measuredProximityRejection(tactileAt) == null }
            ?: exactWarnings.firstOrNull()
            ?: auxiliaryWarnings.firstOrNull()
        val qualitativeGate = outputs.firstOrNull {
            (!exactCaptureProximity || !usesMeasuredProximity(it.className)) && it.isCurrentQualitativeCaution(tactileAt)
        }
        diagnostics = presentation().showOverlay(FrameOverlayPresentationInput(uiScope, observation != null, q.gray?.key?.frameId,
            detection.capturedAtElapsedRealtimeMs, q.gray?.key?.capturedAtElapsedRealtimeMs, best, diagnostics,
            overlayCount), { native.timestamp }) { overlayOutput ->
            geometry.buildDebugOverlayBoxes(native, overlays, overlayOutput, q.gray?.sourceWidth, q.gray?.sourceHeight,
                q.gray?.key?.capturedAtElapsedRealtimeMs, displayOnly)
        } ?: return null
        presentation().showRecognition(uiScope, hasBoundaryBoxes = displayOnly.isNotEmpty()) { includeBoundaryBoxes ->
            val primaryEstimates = synthesis.recognitionFullEstimates(detection, recognitionPanel)
            val estimatedSource = if (primaryEstimates.isEmpty()) warningDetection else detection
            val estimates = if (estimatedSource === detection) primaryEstimates else
                synthesis.recognitionFullEstimates(estimatedSource, recognitionPanel)
            geometry.recognitionFrame(native, overlays, outputs, q.gray?.sourceWidth, q.gray?.sourceHeight,
                detection.capturedAtElapsedRealtimeMs ?: source.capturedElapsedMs, source.capturedElapsedMs,
                detection.completedAtMs != null, "객체 거리 · 표시용",
                if (includeBoundaryBoxes) displayOnly else emptyList(),
                detection = detection, frozen = frozenFrame, estimatedSource = estimatedSource,
                estimates = estimates, original = warningDetection,
                originalOutputs = originalMeasurements?.outputs.orEmpty()).let { displayed ->
                val capturedAt = detection.capturedAtElapsedRealtimeMs
                if (capturedAt == null || source.capturedElapsedMs - capturedAt !in 0L..MAX_OVERLAY_AGE_MS ||
                    detection.completedAtMs == null || detection.partial || displayed.items.isNotEmpty() ||
                    detection.frameEvidence?.frameId != detection.captureFrameId ||
                    detection.frameEvidence?.geometryVersion != sourceGeometry || detection.detections.isEmpty()
                ) displayed else displayed.copy(
                    capturedAtMs = capturedAt, count = detection.detections.size,
                    items = detection.detections.take(GuidanceRecognitionDisplay.MAX_BOXES).map { found ->
                        GuidanceRecognitionDisplay.item(found.className, found.detectionConfidence, null, capturedAt)
                    },
                    note = "최근 인식 · 현재 위치와 거리 미확인",
                )
            }
        }
        // Native input is synchronous only; delayed presentation receives this SDK-free packet.
        val frozenUiScope = uiScope.copy(originalFrameTimestampNs = source.originalFrameTimestampNs)
        return FramePublicationPacket(frozenUiScope, source.resources.provider, source.timestampMs, source.wallClockMs,
            source.snapshot, detection, q.gray, result, token, sourceLease.owner, sourceCurrent, frozen,
            frozenOutputs, outputs, best, report, automatic, gate, qualitativeGate, diagnostics,
            overlays.size, depthInputs, sourceGeometry,
            if (auxiliaryWarnings.isEmpty()) exactWarnings else exactWarnings + auxiliaryWarnings,
            checkedObstacleSpeech = exactCaptureProximity)
    }

    private fun logProgress(source: ScopedArFrameCapture<L, Q>, detection: DetectionSnapshot, output: FramePublicationPacket<L, R>?) {
        val log = progressLog ?: return
        val now = source.capturedElapsedMs
        if (lastProgressAtMs?.let { now - it < 2_000L } == true) return
        lastProgressAtMs = now
        val age = detection.capturedAtElapsedRealtimeMs?.let { now - it }
        log("input=${source.recognition != null} raw=${source.snapshot.hasMetricRawDepth} " +
            "full=${source.snapshot.hasFreshFullDepth} yolo_complete=${detection.completedAtMs != null && !detection.partial} " +
            "yolo_count=${detection.detections.size} yolo_age_ms=$age " +
            "publication=${output != null} warning_candidate=${output?.feedbackGateOutput != null}")
    }

    private fun logWarning(snapshot: DetectionSnapshot, stage: String,
                           outputs: List<TrackedObjectDepth> = emptyList(), nowMs: Long = 0L,
                           depthRejections: Map<Int, String> = emptyMap(), fallbackRejections: Map<Int, String> = emptyMap(),
                           auxiliary: Boolean = false, latePrimary: Boolean = false) {
        val log = warningLog ?: return
        if (snapshot.detections.isEmpty()) return
        if (auxiliary) {
            if (loggedAuxiliaryFrameId == snapshot.captureFrameId) return
            loggedAuxiliaryFrameId = snapshot.captureFrameId
        } else {
            if (loggedFrameId == snapshot.captureFrameId && loggedCaptureAtMs == snapshot.capturedAtElapsedRealtimeMs &&
                loggedStage == stage) return
            loggedFrameId = snapshot.captureFrameId
            loggedCaptureAtMs = snapshot.capturedAtElapsedRealtimeMs
            loggedStage = stage
        }
        snapshot.detections.forEachIndexed { index, candidate ->
            val output = outputs.firstOrNull { it.sourceDetectionIndex == index }
            val reason = when {
                !usesMeasuredProximity(candidate.className) -> "REFERENCE_CLASS"
                isExcludedObstacleYoloClass(candidate.rawYoloClassId) -> "EXCLUDED_YOLO_CLASS"
                stage != "MEASUREMENT" -> stage
                output == null -> depthRejections[index] ?: DepthMeasurementRejection.TRACK_GEOMETRY_UNASSIGNED.name
                fallbackRejections[index] != null -> fallbackRejections.getValue(index)
                output.hasEarlyYoloCorridorEvidence() -> "EARLY_PROXIMITY_CANDIDATE"
                else -> "PROXIMITY_CANDIDATE"
            }
            val age = snapshot.capturedAtElapsedRealtimeMs?.let { nowMs - it }?.takeIf { it >= 0L } ?: "-"
            runCatching {
                val lane = when {
                    auxiliary -> " lane=aux_yolo"
                    latePrimary -> " lane=primary_yolo_late"
                    else -> ""
                }
                log("model=YOLO$lane stage=$stage frame=${snapshot.captureFrameId} index=$index class=${candidate.className} " +
                    "class_id=${candidate.rawYoloClassId ?: "-"} track=${output?.trackId ?: "-"} age_ms=$age " +
                    "range_m=${output?.riskDistanceM ?: "-"} depth_confidence=${output.loggedDistanceConfidence() ?: "-"} " +
                    "source=${output?.source ?: "-"} reason=$reason")
            }
        }
    }

    private companion object {
        const val MAX_OVERLAY_AGE_MS = 1_200L
        const val MAX_OVERLAY_DELTA_MS = 1_200L
    }
}

private const val FEEDBACK_MIN_DEPTH_CONFIDENCE = 0.55f

/** A newer, same-object measured corridor veto also covers the original-capture fallback. */
internal inline fun originalCaptureWarningFallback(
    output: TrackedObjectDepth, detectionCount: Int, currentOutputs: List<TrackedObjectDepth>, nowMs: Long,
    onRejection: (String) -> Unit = {},
    earlyYoloProximity: Boolean = false,
    screenCenterAllows: (TrackedObjectDepth) -> Boolean,
): TrackedObjectDepth? {
    val index = output.sourceDetectionIndex ?: return null
    if (index !in 0 until detectionCount) return null
    if (!screenCenterAllows(output)) {
        onRejection("SCREEN_CENTER_DENIED")
        return null
    }
    for (i in currentOutputs.indices) {
        val current = currentOutputs[i]
        if (current.sourceDetectionIndex != index) continue
        if (current.outsideMeasuredWalkingCorridor) {
            onRejection("CURRENT_OUTSIDE_MEASURED_WALKING_CORRIDOR")
            return null
        }
        if (current.source.metric && current.checkedObstacleFeedbackAllowed(nowMs) &&
            (current.userFacing.messageLevel == MessageLevel.STOP || screenCenterAllows(current)) &&
            current.confidence.finalScore >= FEEDBACK_MIN_DEPTH_CONFIDENCE &&
            current.userFacing.messageLevel >= MessageLevel.CAUTION &&
            (current.userFacing.messageLevel == MessageLevel.STOP ||
                current.trackAgeFrames >= 3 && current.trackStableMs >= 700L) &&
            current.sourceValidUntilElapsedRealtimeMs?.let { nowMs <= it } == true
        ) {
            onRejection("CURRENT_STRUCTURED_WARNING_PREFERRED")
            return null
        }
    }
    return output.proximityFeedbackOutput(nowMs, preferStructured = false).also {
        if (it == null) {
            val distance = output.riskDistanceM
            val rejection = output.measuredProximityRejection(nowMs)
            onRejection(when {
                earlyYoloProximity && rejection == MeasuredProximityRejection.OUTSIDE_2_5M &&
                    distance != null && distance > EARLY_YOLO_WARNING_MAX_M -> "OUTSIDE_4M"
                earlyYoloProximity && rejection == MeasuredProximityRejection.OUTSIDE_2_5M &&
                    distance?.inEarlyYoloWarningRange() == true -> "EARLY_YOLO_CORRIDOR_UNPROVEN"
                else -> rejection?.name ?: "DISTANCE_UNAVAILABLE"
            })
        }
    }
}

package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.depth.ObjectTracker
import kr.co.hanium.dreamup.walksafe.inference.tracking.GrayTrackingFrame
import kr.co.hanium.dreamup.walksafe.inference.tracking.InterFrameDetectionTracker
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualFrameKey
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingBackend
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingConfig
import kr.co.hanium.dreamup.walksafe.inference.tracking.AdaptiveVisualTrackingBudget
import com.google.ar.core.Session
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.DepthMeasurementRejection
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.MeasuredWalkingFootprint
import kr.co.hanium.dreamup.walksafe.depth.NamedWalkingCorridor
import kr.co.hanium.dreamup.walksafe.depth.ObjectDepthRuntimePipeline
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import java.util.Locale
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingResult
import kr.co.hanium.dreamup.walksafe.depth.CurrentTrackedFrameObservation
import kr.co.hanium.dreamup.walksafe.feedback.DEMO_MEASURED_WARNING_MAX_AGE_MS
import kr.co.hanium.dreamup.walksafe.feedback.inEarlyYoloWarningRange
import kr.co.hanium.dreamup.walksafe.feedback.isExcludedObstacleYoloClass
import kr.co.hanium.dreamup.walksafe.feedback.usesMeasuredProximity

/** Capture age for recognition and presentation, never a depth join or safety budget. */
internal const val OBJECT_RECOGNITION_MAX_AGE_MS = 2_000L

internal class FrameSynthesisController(
    private val frameStateLock: Any,
    private val authority: FrameSynthesisAuthority,
    private val elapsedRealtimeMs: () -> Long,
    private val visualFrameTracker: InterFrameDetectionTracker = InterFrameDetectionTracker(
        VisualTrackingConfig(backend = VisualTrackingBackend.OPENCV_PYRAMIDAL_LK,
            maxFeaturesPerObject = 40, allowSimilarityTransform = true)),
    val earlyYoloProximity: Boolean = false,
) {
    private var objectDepthPipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
    @Volatile private var visualGeometryVersion = 0L
    private val visualTrackingBudget = AdaptiveVisualTrackingBudget()
    private var currentVisualTrackingBudgetNs = 5_000_000L
    private var lastVisualFrameKey: VisualFrameKey? = null
    private var lastRuntimeCameraFrameId = 0L
    private var currentObjectDepthPipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true,
        tracker = ObjectTracker(trackIdPrefix = "visual-0-track-"))
    private var latestVisualTrackingStatus = "visual=waiting"
    @Volatile private var latestDetectionSnapshot = DetectionSnapshot.empty()
    private class ExactCaptureLane {
        var snapshot: DetectionSnapshot? = null
        var result = ExactYoloProximity()
        var pipeline: ObjectDepthRuntimePipeline? = null
    }
    private data class WarningCapture(val snapshot: DetectionSnapshot, val generation: Int, val epoch: WalkRuntimeEpoch)
    @Volatile private var auxiliaryCapture: WarningCapture? = null
    @Volatile private var latePrimaryWarning: WarningCapture? = null
    private var primaryProximity = ExactCaptureLane()
    private var auxiliaryProximity = ExactCaptureLane()
    private data class RecognitionEstimates(val panel: Long, val frameId: Long, val capturedAtMs: Long,
        val geometry: Long, val completedAtMs: Long, val meters: Map<Int, Float>)
    private var recognitionEstimates: RecognitionEstimates? = null
    val geometryVersion get() = visualGeometryVersion
    val trackingBudgetNs get() = currentVisualTrackingBudgetNs
    val trackingStatus get() = latestVisualTrackingStatus
    val detectionSnapshot get() = latestDetectionSnapshot

    fun setUserStepLength(value: Float) {
        objectDepthPipeline.setUserStepLength(value)
        currentObjectDepthPipeline.setUserStepLength(value)
        primaryProximity.pipeline?.setUserStepLength(value)
        auxiliaryProximity.pipeline?.setUserStepLength(value)
    }
    fun resetFrozenDepthPipeline(stepLength: () -> Float) {
        recognitionEstimates = null
        primaryProximity = ExactCaptureLane()
        auxiliaryProximity = ExactCaptureLane()
        auxiliaryCapture = null
        latePrimaryWarning = null
        objectDepthPipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true).also {
            it.setUserStepLength(stepLength())
        }
    }
    fun initializeTracker() { if (!visualFrameTracker.initialize()) latestVisualTrackingStatus = "visual=native_initialization_failed" }
    fun clearTrackerHistory() = visualFrameTracker.clear()
    fun resetTrackingBudget() = visualTrackingBudget.reset()
    fun restoreDefaultTrackingAllowance() { currentVisualTrackingBudgetNs = 5_000_000L }
    fun advanceGeometry() { visualGeometryVersion += 1L }
    fun resetCurrentCaptureHistory(afterFrameIdentityReset: () -> Unit = {}, stepLength: () -> Float) {
        lastVisualFrameKey = null
        lastRuntimeCameraFrameId = 0L
        afterFrameIdentityReset()
        latestVisualTrackingStatus = "visual=waiting_for_new_capture"
        currentObjectDepthPipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true,
            tracker = ObjectTracker(trackIdPrefix = "visual-$visualGeometryVersion-track-"))
            .also { it.setUserStepLength(stepLength()) }
    }
    fun clearDetectionSnapshot() {
        recognitionEstimates = null
        latestDetectionSnapshot = DetectionSnapshot.empty()
        primaryProximity.snapshot = null
        primaryProximity.result = ExactYoloProximity()
        auxiliaryCapture = null
        latePrimaryWarning = null
        auxiliaryProximity = ExactCaptureLane()
    }

    fun publishAuxiliarySnapshot(snapshot: DetectionSnapshot, generation: Int, epoch: WalkRuntimeEpoch) =
        synchronized(frameStateLock) {
            if (authority.ownsFrame(generation, epoch) && snapshot.frameEvidence?.geometryVersion == visualGeometryVersion) {
                auxiliaryCapture = snapshot.takeIf { it.detections.isNotEmpty() }
                    ?.let { WarningCapture(it, generation, epoch) }
            }
        }

    fun auxiliarySnapshot(generation: Int, epoch: WalkRuntimeEpoch): DetectionSnapshot? =
        auxiliaryCapture?.takeIf { it.generation == generation && it.epoch == epoch }?.snapshot

    /** A slow primary result has no authority over the working tracker or report state. */
    fun publishLatePrimaryWarning(snapshot: DetectionSnapshot, generation: Int, epoch: WalkRuntimeEpoch): DetectionSnapshot? =
        synchronized(frameStateLock) {
            val evidence = snapshot.frameEvidence ?: return@synchronized null
            val capturedAt = snapshot.capturedAtElapsedRealtimeMs ?: return@synchronized null
            val frameId = evidence.frameId
            if (!authority.ownsFrame(generation, epoch) || snapshot.partial || snapshot.completedAtMs == null ||
                snapshot.detections.isEmpty() || capturedAt < 0L ||
                elapsedRealtimeMs() - capturedAt !in 0L..DEMO_MEASURED_WARNING_MAX_AGE_MS ||
                evidence.geometryVersion != visualGeometryVersion || snapshot.captureFrameId != frameId ||
                !FrameRecognitionAdmission.hasExactWarningDepth(evidence) ||
                evidence.visualFrameKey?.let {
                    it.frameId != frameId || it.capturedAtElapsedRealtimeMs != capturedAt ||
                        it.geometryVersion != visualGeometryVersion || it.cameraTimestampNs != evidence.depthSnapshot.cameraImageTimestampNs
                } == true ||
                latePrimaryWarningSnapshot(generation, epoch)?.captureFrameId?.let { it >= frameId } == true ||
                latestDetectionSnapshot.captureFrameId?.let { it > frameId || it == frameId && !latestDetectionSnapshot.partial } == true
            ) return@synchronized null
            val detached = snapshot.copy(frameEvidence = evidence.copy(visualFrameKey = null),
                reportImage = null, reportCaptureFacts = null, originalCaptureOnly = true)
            latePrimaryWarning = WarningCapture(detached, generation, epoch)
            detached
        }

    fun latePrimaryWarningSnapshot(generation: Int, epoch: WalkRuntimeEpoch): DetectionSnapshot? {
        val stored = latePrimaryWarning?.takeIf { it.generation == generation && it.epoch == epoch }?.snapshot ?: return null
        val working = latestDetectionSnapshot
        val storedId = stored.captureFrameId ?: return null
        return stored.takeIf {
            it.frameEvidence?.geometryVersion == visualGeometryVersion &&
                working.captureFrameId?.let { id -> id < storedId || id == storedId && working.partial } != false
        }
    }

    // These methods consume the original source reservations; no copied tracker or lease owner exists.
    fun reservePendingSourceFrame(key: VisualFrameKey) = visualFrameTracker.reservePendingSourceFrame(key)
    fun releasePendingSourceFrame(lease: InterFrameDetectionTracker.PendingSourceLease) = visualFrameTracker.releasePendingSourceFrame(lease)
    fun publishSourceSnapshot(snapshot: DetectionSnapshot, sourceKey: VisualFrameKey?,
        sourceLease: InterFrameDetectionTracker.PendingSourceLease?,
        allowOriginalCaptureOnly: Boolean = false,
    ): Boolean {
        if (snapshot.partial || sourceKey == null || (sourceLease?.sourceKey == sourceKey &&
                visualFrameTracker.publishPendingSourceFrame(sourceLease))) {
            latestDetectionSnapshot = snapshot
            return true
        }
        // Optical history and original-capture evidence have separate lifetimes. An evicted
        // tracking origin cannot license a box on a different frame or consume a report lease.
        if (!allowOriginalCaptureOnly || snapshot.completedAtMs == null) return false
        val evidence = snapshot.frameEvidence ?: return false
        val capturedAt = snapshot.capturedAtElapsedRealtimeMs ?: return false
        val frameId = snapshot.captureFrameId ?: return false
        if (frameId <= 0L || evidence.frameId != frameId || evidence.frameTimestampMs != snapshot.frameTimestampMs ||
            evidence.depthSnapshot.frameTimestampNs != frameId || evidence.tactileContext.captureFrameId != frameId ||
            evidence.geometryVersion != visualGeometryVersion || sourceKey != evidence.visualFrameKey ||
            sourceKey.frameId != frameId || sourceKey.capturedAtElapsedRealtimeMs != capturedAt ||
            sourceKey.geometryVersion != visualGeometryVersion ||
            sourceKey.cameraTimestampNs != evidence.depthSnapshot.cameraImageTimestampNs ||
            elapsedRealtimeMs() - capturedAt !in 0L..DEMO_MEASURED_WARNING_MAX_AGE_MS
        ) return false
        val previous = latestDetectionSnapshot
        if (previous.captureFrameId?.let { it > frameId || it == frameId && !previous.partial } == true) return false
        latestDetectionSnapshot = snapshot.copy(frameEvidence = evidence.copy(visualFrameKey = null),
            reportImage = null, reportCaptureFacts = null, originalCaptureOnly = true)
        return true
    }
    fun admitRuntimeFrame(generation: Int, epoch: WalkRuntimeEpoch, frameId: () -> Long): Boolean = synchronized(frameStateLock) {
        if (!authority.ownsFrame(generation, epoch)) return@synchronized false
        if (frameId() <= lastRuntimeCameraFrameId) return@synchronized false
        lastRuntimeCameraFrameId = frameId()
        true
    }
    fun trackSource(snapshot: DetectionSnapshot, grayFrame: GrayTrackingFrame?, generation: Int,
        epoch: WalkRuntimeEpoch, priorityIndices: List<Int>): FrameSourceTracking = synchronized(frameStateLock) {
        val sourceKey = snapshot.frameEvidence?.visualFrameKey
        if (!authority.ownsFrame(generation, epoch)) return@synchronized FrameSourceTracking.Retired
        val result = if (latestDetectionSnapshot !== snapshot || grayFrame == null || sourceKey == null || snapshot.partial) null
        else visualFrameTracker.trackFrom(sourceKey, snapshot.detections, grayFrame.key, completed = true,
            observedAtElapsedRealtimeMs = elapsedRealtimeMs(), executionBudgetNs = currentVisualTrackingBudgetNs,
            uprightQuarterTurns = snapshot.frameEvidence?.imageQuarterTurns ?: 0,
            prioritySourceIndices = priorityIndices)
        FrameSourceTracking.Evaluated(result)
    }
    fun recordTrackingStatus(result: VisualTrackingResult?, overlayCount: Int) {
        latestVisualTrackingStatus = result?.let {
            "visual=$overlayCount/${it.observations.size} " +
                "cost=${it.metrics.durationNs / 1_000_000L}ms " +
                "budget=${it.metrics.executionBudgetNs / 1_000_000L}ms overrun=${it.metrics.executionBudgetOverrun} " +
                "lost=${it.observations.mapNotNull { observation -> observation.failure }.distinct().joinToString()} " +
                "redetect=${it.redetectReasons.joinToString()}"
        } ?: "visual=source_or_current_image_unavailable"
    }
    fun processFrozenDepth(snapshot: DetectionSnapshot, evidence: DetectionFrameEvidence,
        depthDetections: List<DetectionCandidate>, generation: Int, epoch: WalkRuntimeEpoch,
        rejections: MutableMap<Int, DepthMeasurementRejection>? = null,
        recognitionPanel: Long? = null): List<TrackedObjectDepth> =
        synchronized(frameStateLock) {
            if (!authority.ownsFrame(generation, epoch)) emptyList()
            else measureFrozenDepth(objectDepthPipeline, snapshot, evidence, depthDetections,
                rejections = rejections, recognitionPanel = recognitionPanel)
        }

    fun recognitionFullEstimates(snapshot: DetectionSnapshot, panel: Long?): Map<Int, Float> =
        synchronized(frameStateLock) {
            val saved = recognitionEstimates ?: return@synchronized emptyMap()
            if (!snapshot.partial && panel == saved.panel && snapshot.captureFrameId == saved.frameId &&
                snapshot.completedAtMs == saved.completedAtMs && snapshot.capturedAtElapsedRealtimeMs == saved.capturedAtMs &&
                snapshot.frameEvidence?.geometryVersion == saved.geometry && saved.geometry == visualGeometryVersion
            ) saved.meters else emptyMap()
        }

    private fun measureFrozenDepth(pipeline: ObjectDepthRuntimePipeline, snapshot: DetectionSnapshot,
        evidence: DetectionFrameEvidence, detections: List<DetectionCandidate>, sameCaptureOnly: Boolean = false,
        rejections: MutableMap<Int, DepthMeasurementRejection>? = null,
        clockOwner: ObjectDepthRuntimePipeline = objectDepthPipeline,
        recognitionPanel: Long? = null,
    ): List<TrackedObjectDepth> {
        val capturedAt = snapshot.capturedAtElapsedRealtimeMs?.takeIf { at ->
            snapshot.frameEvidence?.frameId == evidence.frameId && evidence.visualFrameKey?.let { key ->
                key.frameId == evidence.frameId && key.capturedAtElapsedRealtimeMs == at
            } != false
        }
        val mapper = requireNotNull(evidence.depthMapper)
        val corridor = NamedWalkingCorridor.from(evidence.depthSnapshot, mapper, evidence.motionContext)
        val completedAt = snapshot.completedAtMs
        val geometry = evidence.geometryVersion
        val estimates = if (recognitionPanel != null && completedAt != null && capturedAt != null && !snapshot.partial &&
            detections === snapshot.detections && geometry != null && geometry == visualGeometryVersion &&
            snapshot.captureFrameId == evidence.frameId && evidence.depthSnapshot.hasFreshFullDepth
        ) mutableMapOf<Int, Float>() else null
        val outputs = pipeline.processFrozenCapture(snapshot = evidence.depthSnapshot, frameId = evidence.frameId,
            timestampMs = evidence.frameTimestampMs, detections = detections, mapper = mapper,
            mapperFrameId = mapper.frameId, motionContext = evidence.motionContext,
            imageQuarterTurns = evidence.imageQuarterTurns, capturedAtElapsedRealtimeMs = capturedAt,
            sameCaptureOnly = sameCaptureOnly, captureClockOwner = clockOwner, rejections = rejections,
            homeFullEstimates = estimates).map { output ->
            val bound = bindLegacyFeedbackToCapture(output, evidence.frameId, evidence.frameTimestampMs, capturedAt, elapsedRealtimeMs())
            if (corridor != null && usesMeasuredProximity(bound.className)) corridor.mark(bound) else bound
        }
        if (!estimates.isNullOrEmpty() && recognitionPanel != null && capturedAt != null && completedAt != null && geometry != null &&
            recognitionEstimates?.let { it.panel == recognitionPanel && it.geometry == visualGeometryVersion &&
                it.frameId > evidence.frameId } != true
        ) {
            recognitionEstimates = RecognitionEstimates(recognitionPanel, evidence.frameId, capturedAt,
                geometry, completedAt, estimates)
        }
        return outputs
    }

    /** Warning-only original image measurements; never extend the working tracker or report lease. */
    fun exactCapturedProximity(snapshot: DetectionSnapshot, evidence: DetectionFrameEvidence, capturedAt: Long,
        alreadyProcessed: List<TrackedObjectDepth>?, generation: Int, epoch: WalkRuntimeEpoch,
        rejections: MutableMap<Int, DepthMeasurementRejection>? = null,
        auxiliary: Boolean = false,
        recognitionPanel: Long? = null,
    ): ExactYoloProximity = synchronized(frameStateLock) {
        val current = if (auxiliary) auxiliarySnapshot(generation, epoch) === snapshot
            else latestDetectionSnapshot === snapshot || latePrimaryWarningSnapshot(generation, epoch) === snapshot
        if (!authority.ownsFrame(generation, epoch) || !current) {
            return@synchronized ExactYoloProximity(captureRejection = "CAPTURE_RETIRED")
        }
        if (snapshot.partial || snapshot.completedAtMs == null) {
            return@synchronized ExactYoloProximity(captureRejection = "DETECTION_INCOMPLETE")
        }
        val now = elapsedRealtimeMs()
        if (capturedAt != snapshot.capturedAtElapsedRealtimeMs ||
            capturedAt !in 0L..minOf(now, Long.MAX_VALUE - DEMO_MEASURED_WARNING_MAX_AGE_MS)
        ) return@synchronized ExactYoloProximity(captureRejection = "CAPTURE_CLOCK_MISSING")
        if (now - capturedAt > DEMO_MEASURED_WARNING_MAX_AGE_MS) {
            return@synchronized ExactYoloProximity(captureRejection = "CAPTURE_EXPIRED")
        }
        if (snapshot.frameEvidence !== evidence || snapshot.captureFrameId != evidence.frameId ||
            evidence.frameId / 1_000_000L != evidence.frameTimestampMs ||
            evidence.frameId <= 0L || evidence.depthSnapshot.frameTimestampNs != evidence.frameId ||
            evidence.tactileContext.captureFrameId != evidence.frameId ||
            evidence.geometryVersion != visualGeometryVersion ||
            evidence.visualFrameKey?.let { it.frameId != evidence.frameId ||
                it.cameraTimestampNs != evidence.depthSnapshot.cameraImageTimestampNs ||
                it.capturedAtElapsedRealtimeMs != capturedAt || it.geometryVersion != visualGeometryVersion } == true
        ) return@synchronized ExactYoloProximity(captureRejection = "CAPTURE_IDENTITY_MISMATCH")
        if (evidence.depthMapper?.frameId != evidence.frameId) {
            return@synchronized ExactYoloProximity(captureRejection = "DEPTH_MAPPER_UNAVAILABLE")
        }
        val lane = if (auxiliary) auxiliaryProximity else primaryProximity
        if (lane.snapshot !== snapshot) {
            val depth = evidence.depthSnapshot
            // The working/report pipeline can legitimately select reprojected Raw. It cannot
            // supply this warning. Only this case needs a separate same-capture source decision.
            val needsExactSource = depth.hasFreshFullDepth && depth.hasMetricRawDepth && !depth.hasFreshMetricRawDepth
            val replaceableIndices = if (alreadyProcessed != null && needsExactSource) {
                alreadyProcessed.mapNotNullTo(mutableSetOf()) { output ->
                    output.sourceDetectionIndex.takeIf {
                        output.source == DepthSource.ARCORE_RAW_DEPTH && output.depthReprojected == true
                    }
                }
            } else emptySet()
            val outputs = if (alreadyProcessed != null && replaceableIndices.isEmpty()) alreadyProcessed else {
                val exactRejections = if (alreadyProcessed != null && rejections != null) {
                    mutableMapOf<Int, DepthMeasurementRejection>()
                } else rejections
                val exactPipeline = lane.pipeline ?: ObjectDepthRuntimePipeline(rawDepthMotionOnly = true,
                    tracker = ObjectTracker(trackIdPrefix = if (auxiliary) "aux-yolo-track-" else "exact-yolo-track-"))
                    .also { it.setUserStepLength(authority.userStepLengthM()); lane.pipeline = it }
                val measured = measureFrozenDepth(exactPipeline, snapshot, evidence, snapshot.detections,
                    sameCaptureOnly = true, rejections = exactRejections,
                    clockOwner = if (auxiliary) exactPipeline else objectDepthPipeline,
                    recognitionPanel = recognitionPanel.takeUnless { auxiliary })
                if (alreadyProcessed == null) measured else {
                    // Do not replace other candidates' exact measurements or their safety vetoes.
                    if (rejections != null && exactRejections != null) for (index in replaceableIndices) {
                        exactRejections[index]?.let { rejections[index] = it }
                    }
                    alreadyProcessed.filterNot { it.sourceDetectionIndex in replaceableIndices } +
                        measured.filter { it.sourceDetectionIndex in replaceableIndices }
                }
            }
            val failures = rejections?.mapValuesTo(mutableMapOf()) { (_, reason) -> reason.name }
            val earlyCorridor = if (earlyYoloProximity && outputs.any { it.riskDistanceM?.inEarlyYoloWarningRange() == true })
                MeasuredWalkingFootprint.fromCapture(depth, evidence.motionContext) else null
            val exact = outputs.mapNotNull { output ->
                val reason = when {
                    !usesMeasuredProximity(output.className) -> "REFERENCE_CLASS"
                    !output.source.metric -> "DISTANCE_UNAVAILABLE"
                    output.namedDisplayDepthContested -> "NAMED_DEPTH_CONTESTED"
                    output.frameId != evidence.frameId || output.timestampMs != evidence.frameTimestampMs ||
                        output.depthObservedAtMs != evidence.frameTimestampMs ||
                        output.depthReprojected != false -> "DEPTH_CAPTURE_MISMATCH"
                    output.sourceObservedAtElapsedRealtimeMs != capturedAt ||
                        output.sourceValidUntilElapsedRealtimeMs == null ||
                        output.sourceValidUntilElapsedRealtimeMs == Long.MIN_VALUE -> "CAPTURE_LEASE_MISSING"
                    else -> null
                }
                if (reason != null) {
                    output.sourceDetectionIndex?.let { failures?.putIfAbsent(it, reason) }
                    null
                } else {
                    output.copy(sourceValidUntilElapsedRealtimeMs = capturedAt + DEMO_MEASURED_WARNING_MAX_AGE_MS,
                        sourceMaxAgeMs = DEMO_MEASURED_WARNING_MAX_AGE_MS,
                        inMeasuredEarlyYoloCorridor = earlyCorridor != null && output.riskDistanceM?.inEarlyYoloWarningRange() == true &&
                            !isExcludedObstacleYoloClass(output.rawYoloClassId) && earlyCorridor.containsMeasuredCenter(output))
                }
            }
            lane.result = ExactYoloProximity(exact, failures.orEmpty())
            lane.snapshot = snapshot
        }
        lane.result
    }
    fun processCurrentDepth(observation: CurrentTrackedFrameObservation, evidence: DetectionFrameEvidence,
        generation: Int, epoch: WalkRuntimeEpoch, visualSourceAllowsWork: () -> Boolean): List<TrackedObjectDepth> =
        synchronized(frameStateLock) {
            if (!authority.ownsFrame(generation, epoch) || !visualSourceAllowsWork()) emptyList()
            else {
                val mapper = requireNotNull(evidence.depthMapper)
                val outputs = currentObjectDepthPipeline.processTrackedObservation(snapshot = evidence.depthSnapshot,
                    observation = observation, mapper = mapper, mapperFrameId = mapper.frameId,
                    nowElapsedRealtimeMs = elapsedRealtimeMs(), motionContext = evidence.motionContext,
                    imageQuarterTurns = evidence.imageQuarterTurns)
                val corridor = if (outputs.isEmpty()) null
                    else NamedWalkingCorridor.from(evidence.depthSnapshot, mapper, evidence.motionContext)
                if (corridor == null) outputs else outputs.map { if (usesMeasuredProximity(it.className)) corridor.mark(it) else it }
            }
        }

    fun hasFreshVisualSource(nowElapsedRealtimeMs: Long): Boolean {
        val source = latestDetectionSnapshot
        val capturedAt = source.capturedAtElapsedRealtimeMs ?: return false
        return !source.partial && !source.originalCaptureOnly && source.detections.isNotEmpty() &&
            source.frameEvidence?.visualFrameKey != null &&
            nowElapsedRealtimeMs - capturedAt in 0L..MAX_DEPTH_DETECTION_SOURCE_AGE_MS
    }

    fun captureVisualTrackingFrame(
        input: FrameRecognitionInput?,
        snapshot: DepthFrameSnapshot,
        frameGeneration: Int,
        walkEpoch: WalkRuntimeEpoch,
    ): GrayTrackingFrame? {
        val gray = input?.gray ?: return null
        if (!FrameRecognitionAdmission.matchesDepth(input.cameraTimestampNs, gray.key.frameId, snapshot)) return null
        val geometryVersion = input.geometryVersion
        return synchronized(frameStateLock) {
            if (!authority.ownsFrame(frameGeneration, walkEpoch) || visualGeometryVersion != geometryVersion) return null
            // A repeated Session.update is not another camera observation or a new capture time.
            val previous = lastVisualFrameKey
            if (previous != null && previous.epoch == gray.key.epoch && previous.frameId >= gray.key.frameId) return null
            val admission = visualFrameTracker.offerFrame(gray)
            if (!admission.accepted) return null
            if (admission.reset) {
                authority.retireUnstartedFeedback("visual-$geometryVersion-")
                currentObjectDepthPipeline = ObjectDepthRuntimePipeline(
                    rawDepthMotionOnly = true,
                    tracker = ObjectTracker(trackIdPrefix = "visual-$geometryVersion-${gray.key.frameId}-track-"),
                ).also { it.setUserStepLength(authority.userStepLengthM()) }
            }
            lastVisualFrameKey = gray.key
            currentVisualTrackingBudgetNs = visualTrackingBudget.budgetForFrame(gray.key)
            gray
        }
    }

    fun selectOverlayDetections(
        detectionSnapshot: DetectionSnapshot,
        nowMs: Long,
        currentFrameTimestampMs: Long,
    ): FrameOverlaySelection {
        val staleReason = detectionSnapshot.staleReason(
            nowMs, currentFrameTimestampMs,
            MAX_OVERLAY_DETECTION_SOURCE_AGE_MS, MAX_OVERLAY_DETECTION_FRAME_DELTA_MS,
        )
        // Keep one capture identity. An empty/new result must not resurrect boxes from an older frame.
        val detections = if (staleReason == null) detectionSnapshot.detections else emptyList()
        return FrameOverlaySelection(
            detections = detections,
            mappingSnapshot = detectionSnapshot,
            debugState = buildFrameOverlayDiagnostics(
                selection = if (detections.isEmpty()) "empty" else "fresh_latest",
                detections = detections,
                mappingSnapshot = detectionSnapshot,
                nowMs = nowMs,
                currentFrameTimestampMs = currentFrameTimestampMs,
                staleReason = staleReason,
                holdApplied = false,
            ),
        )
    }

    private fun buildFrameOverlayDiagnostics(
        selection: String,
        detections: List<DetectionCandidate>,
        mappingSnapshot: DetectionSnapshot,
        nowMs: Long,
        currentFrameTimestampMs: Long,
        staleReason: String?,
        holdApplied: Boolean,
    ): FrameOverlayDiagnostics {
        return FrameOverlayDiagnostics(
            selection = selection,
            detectionCount = detections.size,
            tactileDetectionCount = detections.count { it.isTactileDetection() },
            sourceAgeMs = mappingSnapshot.sourceAgeMs(nowMs),
            frameDeltaMs = mappingSnapshot.frameDeltaMs(currentFrameTimestampMs),
            staleReason = staleReason,
            holdApplied = holdApplied && detections.isNotEmpty(),
            snapshotPartial = mappingSnapshot.partial,
        )
    }

    /** Bind the frozen capture without manufacturing a missing metric source clock. */
    fun bindLegacyFeedbackToCapture(
        output: TrackedObjectDepth,
        sourceFrameId: Long,
        sourceTimestampMs: Long,
        sourceCapturedAtElapsedRealtimeMs: Long?,
        nowElapsedRealtimeMs: Long,
    ): TrackedObjectDepth {
        val capturedAt = sourceCapturedAtElapsedRealtimeMs
        val depthObservedAt = output.depthObservedAtMs
        val depthAgeMs = if (depthObservedAt == null) {
            if (output.source.metric) -1L else 0L
        } else if (depthObservedAt >= 0L && sourceTimestampMs >= depthObservedAt) {
            sourceTimestampMs - depthObservedAt
        } else -1L
        val captureValid = capturedAt != null && capturedAt in 0L..nowElapsedRealtimeMs &&
            sourceFrameId > 0L && output.frameId == sourceFrameId &&
            depthAgeMs in 0L..MAX_DEPTH_DETECTION_SOURCE_AGE_MS
        val sourceAgeBudget = if (output.source.metric) {
            output.sourceMaxAgeMs?.takeIf { it > 0L }
                ?.coerceAtMost(MAX_DEPTH_DETECTION_SOURCE_AGE_MS)
        } else {
            minOf(output.sourceMaxAgeMs ?: MAX_DEPTH_DETECTION_SOURCE_AGE_MS,
                MAX_DEPTH_DETECTION_SOURCE_AGE_MS).takeIf { it > 0L }
        }
        val observedAt = if (!captureValid) null else if (output.source.metric) {
            output.sourceObservedAtElapsedRealtimeMs?.takeIf { it in 0L..requireNotNull(capturedAt) }
        } else {
            val captureObservation = requireNotNull(capturedAt) - depthAgeMs
            minOf(output.sourceObservedAtElapsedRealtimeMs ?: captureObservation, captureObservation)
                .takeIf { it >= 0L }
        }
        val captureBudget = if (output.source.metric) MAX_DEPTH_DETECTION_SOURCE_AGE_MS
            else MAX_DEPTH_DETECTION_SOURCE_AGE_MS - depthAgeMs
        val validSource = captureValid && observedAt != null && sourceAgeBudget != null &&
            observedAt < Long.MAX_VALUE - sourceAgeBudget &&
            requireNotNull(capturedAt) < Long.MAX_VALUE - captureBudget
        val deadline = if (validSource) minOf(
            requireNotNull(observedAt) + requireNotNull(sourceAgeBudget),
            requireNotNull(capturedAt) + captureBudget,
        ) else Long.MIN_VALUE
        return output.copy(
            sourceValidUntilElapsedRealtimeMs = minOf(
                output.sourceValidUntilElapsedRealtimeMs ?: Long.MAX_VALUE, deadline,
            ),
            sourceObservedAtElapsedRealtimeMs = observedAt.takeIf { validSource },
            sourceMaxAgeMs = sourceAgeBudget.takeIf { validSource },
        )
    }
    private fun DetectionCandidate.isTactileDetection(): Boolean =
        className.lowercase(Locale.US).contains("tactile") || className.contains("점자")
    private companion object {
        const val MAX_DEPTH_DETECTION_SOURCE_AGE_MS = 800L
        const val MAX_OVERLAY_DETECTION_SOURCE_AGE_MS = OBJECT_RECOGNITION_MAX_AGE_MS
        const val MAX_OVERLAY_DETECTION_FRAME_DELTA_MS = 1_200L
    }
}

internal data class ExactYoloProximity(
    val outputs: List<TrackedObjectDepth> = emptyList(),
    val rejections: Map<Int, String> = emptyMap(),
    val captureRejection: String? = null,
)


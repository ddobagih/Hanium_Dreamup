package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.AndroidRiskSelectionPolicy
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.CurrentTrackedFrameObservation
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackBatch
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackAction
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackCandidate
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackOutputEvaluationSnapshot
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.isMeasuredProximityWarning
import kr.co.hanium.dreamup.walksafe.feedback.measuredProximityRejection
import kr.co.hanium.dreamup.walksafe.feedback.toFeedbackCandidate
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning
import kr.co.hanium.dreamup.walksafe.feedback.usesMeasuredProximity
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingConfig
import kr.co.hanium.dreamup.walksafe.inference.WalkMateClassPolicy
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kotlin.math.abs

internal data class TactileFrameFeedbackDispatch(
    val activeRiskTrackIds: Set<String>,
    val activeFeedbackDeliveryKeys: Set<String>,
    val deviceGateAllowsAlerts: Boolean,
    val action: FeedbackAction?,
    val policyEvaluatedAtMs: Long,
    /** Null only for callers constructing a dispatch without a policy evaluation. */
    val outputEvaluation: FeedbackOutputEvaluationSnapshot? = null,
    val distanceOutputsByDeliveryKey: Map<String, TrackedObjectDepth> = emptyMap(),
    /** Exact independent producer lease of the selected supplemental warning, if any. */
    val measuredWarningBatch: UnknownObjectFeedbackBatch? = null,
    val measuredWarningTargets: List<SelectedMeasuredWarning> = emptyList(),
    val warningSelectionTrace: List<WarningSelectionTrace> = emptyList(),
)

internal data class WarningSelectionTrace(val target: SelectedMeasuredWarning, val reason: String)

internal fun interface TactileFrameFeedbackActuator {
    fun emit(dispatch: TactileFrameFeedbackDispatch)
}

/** Main supplies this only after admitting both producers against the current runtime context. */
internal data class WarningRegionContext(
    val epoch: WalkRuntimeEpoch,
    val geometryId: String,
    val detectorGeneration: Int,
)

/** Runtime seam from one detector snapshot through tactile guidance and feedback delivery. */
internal class AndroidTactileFrameCoordinator(
    private val tactileRouteGuidance: AndroidTactileRouteGuidance,
    private val feedbackPolicy: WalkSafeFeedbackPolicy,
    private val feedbackActuator: TactileFrameFeedbackActuator,
) {
    private data class SourcedFeedbackCandidate(
        val output: TrackedObjectDepth,
        val feedback: FeedbackCandidate,
        val independentBatch: UnknownObjectFeedbackBatch? = null,
    )

    private data class WarningObservation(
        val frameId: Long,
        val observedAtMs: Long,
        val candidates: List<SourcedFeedbackCandidate>,
    )

    private data class WarningRegionSelection(
        val candidates: List<SourcedFeedbackCandidate>,
        val historyTransfers: List<Pair<String, String>>,
    )

    private val warningObservations = ArrayDeque<WarningObservation>()
    private var warningContext: WarningRegionContext? = null
    private val warningTrackingLimits = VisualTrackingConfig()
    private val observationFrameStatistics = TactileObservationFrameStatistics()

    /** Production binds captured viewport geometry. Outside-band boxes remain display/report data. */
    @Volatile var screenCenterAdmission: (TrackedObjectDepth) -> Boolean = { true }
    @Volatile var measuredWarningDisplayRequested: () -> Boolean = { false }
    internal var warningSelectionTraceEnabled = false

    fun processSnapshot(
        detectionSnapshot: DetectionSnapshot,
        nowMs: Long,
        currentFrameTimestampMs: Long,
        maxDetectionSourceAgeMs: Long,
        maxDetectionFrameDeltaMs: Long,
        detectionAgeMs: Long?,
        navigationActiveNow: Boolean,
        tmapOnRouteNow: Boolean,
        activeRouteId: String?,
        activeRouteProgress: TactileActiveRouteProgress? = null,
        decisionElapsedRealtimeMs: Long? = null,
        tactileSurfaces: List<kr.co.hanium.dreamup.walksafe.depth.TactileMaskSurfaceResult> = emptyList(),
        decisionElapsedRealtimeNs: Long? = null,
        processDepth: (DetectionFrameEvidence, List<DetectionCandidate>) -> List<TrackedObjectDepth>,
    ): TactileSnapshotFrameResult {
        val candidateEvidence = detectionSnapshot.frameEvidence
        val matchedEvidence = matchingFrameEvidenceOrNull(
            evidence = candidateEvidence,
            identity = AndroidTactileFrameComposition.identity(
                detectionIdentity = detectionSnapshot.identity,
                evidenceIdentity = candidateEvidence?.tactileFrameIdentity(),
            ),
            context = candidateEvidence?.tactileContext,
            requireDepthMapper = false,
        )
        val depthDetections = detectionSnapshot.freshDetections(
            nowMs = nowMs,
            currentFrameTimestampMs = currentFrameTimestampMs,
            maxSourceAgeMs = maxDetectionSourceAgeMs,
            maxFrameDeltaMs = maxDetectionFrameDeltaMs,
        )
        val depthProcessingAttempted = matchedEvidence?.depthMapper != null &&
            !detectionSnapshot.partial &&
            depthDetections.isNotEmpty()
        val outputs = if (depthProcessingAttempted) {
            processDepth(requireNotNull(matchedEvidence), depthDetections)
        } else {
            emptyList()
        }
        val evaluatedGuidance = evaluate(
            AndroidTactileFrameComposition.input(
                outputs = outputs,
                detectionIdentity = detectionSnapshot.identity,
                evidenceIdentity = matchedEvidence?.tactileFrameIdentity(),
                context = matchedEvidence?.tactileContext,
                detectionAgeMs = detectionAgeMs,
                navigationActiveAtCapture = matchedEvidence?.navigationActive == true,
                tmapOnRouteAtCapture = matchedEvidence?.tmapOnRoute == true,
                navigationActiveNow = navigationActiveNow,
                tmapOnRouteNow = tmapOnRouteNow,
                activeRouteId = activeRouteId,
                activeRouteProgress = activeRouteProgress,
                decisionElapsedRealtimeMs = decisionElapsedRealtimeMs,
                tactileSurfaces = tactileSurfaces,
                decisionElapsedRealtimeNs = decisionElapsedRealtimeNs,
            ),
        )
        val hasTactileCandidates = detectionSnapshot.detections.any {
            WalkMateClassPolicy.isTraversableTactileClass(it.className) ||
                WalkMateClassPolicy.isTactileRouteBlockingClass(it.className)
        }
        val frameRejection = if (!hasTactileCandidates) null else when {
            detectionSnapshot.partial -> TactileObservationRejection.DETECTION_INCOMPLETE
            depthDetections.isEmpty() -> TactileObservationRejection.DETECTION_STALE
            candidateEvidence == null -> TactileObservationRejection.CAPTURE_CONTEXT_UNAVAILABLE
            matchedEvidence == null -> TactileObservationRejection.FRAME_MISMATCH
            matchedEvidence.depthMapper == null -> TactileObservationRejection.DEPTH_INSUFFICIENT
            else -> null
        }
        val captureKey = detectionSnapshot.captureFrameId?.let { frameId ->
            detectionSnapshot.capturedAtElapsedRealtimeMs?.let { TactileObservationFrameKey(frameId, it) }
        }
        val guidance = withObservationStatistics(
            evaluatedGuidance.copy(observationFrameRejection = frameRejection),
            key = captureKey,
            completedTactileFrame = hasTactileCandidates && !detectionSnapshot.partial,
        )
        return TactileSnapshotFrameResult(
            matchedEvidence = matchedEvidence,
            depthDetections = depthDetections,
            depthProcessingAttempted = depthProcessingAttempted,
            guidance = guidance,
        )
    }

    fun evaluate(input: AndroidTactileFrameInput): TactileRouteGuidanceResult = tactileRouteGuidance.apply(
        outputs = input.outputs,
        context = matchingFrameEvidenceOrNull(
            evidence = input.context,
            identity = input.identity,
            context = input.context,
            requireDepthMapper = true,
        )?.copy(detectionAgeMs = input.detectionAgeMs, decisionElapsedRealtimeMs = input.decisionElapsedRealtimeMs),
        navigationActive = input.navigationActiveAtCapture && input.navigationActiveNow,
        tmapOnRoute = input.tmapOnRouteAtCapture && input.tmapOnRouteNow,
        activeRouteId = input.activeRouteId,
        activeRouteProgress = input.activeRouteProgress,
        tactileSurfaces = input.tactileSurfaces,
        decisionElapsedRealtimeNs = input.decisionElapsedRealtimeNs,
    )

    /** Uses a verified current observation without publishing it as another detector snapshot. */
    fun processTrackedObservation(
        frame: CurrentTrackedFrameEvidence?,
        nowElapsedRealtimeMs: Long,
        navigationActiveNow: Boolean,
        tmapOnRouteNow: Boolean,
        activeRouteId: String?,
        activeRouteProgress: TactileActiveRouteProgress? = null,
        observationDiagnostics: TactileCurrentFrameDiagnostics? = null,
        tactileSurfaces: List<kr.co.hanium.dreamup.walksafe.depth.TactileMaskSurfaceResult> = emptyList(),
        decisionElapsedRealtimeNs: Long? = null,
        processDepth: (CurrentTrackedFrameObservation, DetectionFrameEvidence) -> List<TrackedObjectDepth>,
    ): TactileSnapshotFrameResult {
        val current = frame?.takeIf { it.observation.isFreshAt(nowElapsedRealtimeMs) }
        val evidence = current?.currentEvidence
        val detections = current?.observation?.trackedObservations.orEmpty().mapNotNull { it.geometry }
        // An all-LOST observation still reaches the visual pipeline to invalidate its track state.
        val outputs = if (current != null) processDepth(current.observation, current.currentEvidence) else emptyList()
        val evaluatedGuidance = tactileRouteGuidance.apply(
            outputs = outputs,
            context = current?.let { it.currentEvidence.tactileContext.copy(
                detectionAgeMs = it.sourceAgeMs(nowElapsedRealtimeMs),
                decisionElapsedRealtimeMs = nowElapsedRealtimeMs,
            ) },
            navigationActive = evidence?.navigationActive == true && navigationActiveNow,
            tmapOnRoute = evidence?.tmapOnRoute == true && tmapOnRouteNow,
            activeRouteId = activeRouteId,
            activeRouteProgress = activeRouteProgress,
            currentVisualObservation = current?.observation,
            tactileSurfaces = tactileSurfaces,
            decisionElapsedRealtimeNs = decisionElapsedRealtimeNs,
        )
        val diagnostics = observationDiagnostics ?: frame?.let {
            TactileCurrentFrameDiagnostics.fromAdmitted(it, nowElapsedRealtimeMs)
        }
        val guidance = withObservationStatistics(
            evaluatedGuidance.copy(observationFrameRejection = diagnostics?.rejection),
            key = diagnostics?.captureKey,
            completedTactileFrame = diagnostics?.completedTactileSource == true,
        )
        return TactileSnapshotFrameResult(
            matchedEvidence = evidence,
            depthDetections = detections,
            depthProcessingAttempted = current != null && detections.isNotEmpty(),
            guidance = guidance,
        )
    }

    private fun withObservationStatistics(
        guidance: TactileRouteGuidanceResult,
        key: TactileObservationFrameKey?,
        completedTactileFrame: Boolean,
    ): TactileRouteGuidanceResult {
        val identified = key != null && key.frameId >= 0L && key.capturedAtElapsedRealtimeMs >= 0L
        val reasons = guidance.observationRejections.values + listOfNotNull(guidance.observationFrameRejection)
        val statistics = if (completedTactileFrame) observationFrameStatistics.record(key, reasons)
            else observationFrameStatistics.snapshot()
        return guidance.copy(
            observationStatistics = statistics,
            observationFrameIdentified = if (completedTactileFrame) identified else null,
        )
    }

    fun dispatchFeedback(
        frame: TactileSnapshotFrameResult,
        stale: Boolean,
        deviceGateAllowsAlerts: Boolean,
        nowMs: Long,
        feedbackActuatorOverride: TactileFrameFeedbackActuator? = null,
        independentFreshOutputs: List<UnknownObjectFeedbackBatch> = emptyList(),
        warningContext: WarningRegionContext? = null,
    ): TactileFrameFeedbackDispatch {
        // Expired evidence cannot own a representative region or suppress another source.
        // Missing per-output capture leases remain fail-closed; dispatch time cannot create one.
        // Resolve same-capture state conflicts at dispatch time: per-output leases can expire
        // between frame composition and delivery, and a still-live warning must not disappear.
        val currentOutputs = AndroidRiskSelectionPolicy.resolveConflictingStateFeedback(
            frame.guidance.outputs, nowElapsedRealtimeMs = nowMs,
        )
        fun TrackedObjectDepth.admittedCandidate(stale: Boolean = false): FeedbackCandidate? {
            if (feedbackPolicy.proximityOnly && usesMeasuredProximity(className) &&
                userFacing.messageLevel < MessageLevel.STOP &&
                (confirmedFloorOnly || outsideMeasuredWalkingCorridor || !screenCenterAdmission(this))) return null
            // Only the exact measurement publisher may opt in. Normal checked outputs retain
            // their original observation, confidence and stability requirements.
            if (isMeasuredProximityWarning() &&
                (!feedbackPolicy.proximityOnly || measuredProximityRejection(nowMs) != null)) return null
            return toFeedbackCandidate(stale)
        }
        val currentObservedCandidates = AndroidRiskSelectionPolicy.prioritizedFeedbackOutputs(currentOutputs).mapNotNull { output ->
            output.admittedCandidate(stale)
                ?.let { SourcedFeedbackCandidate(output, it) }
        }
        val currentCandidates = currentObservedCandidates.filter { nowMs <= it.feedback.validUntilMs }
        val independentCandidates = independentFreshOutputs.filter { it.isFreshAt(nowMs) }.flatMap { batch ->
            AndroidRiskSelectionPolicy.prioritizedFeedbackOutputs(batch.outputs).mapNotNull { output ->
                output.admittedCandidate()
                    ?.let { it.copy(validUntilMs = minOf(it.validUntilMs, batch.validUntilElapsedRealtimeMs)) }
                    ?.takeIf { nowMs <= it.validUntilMs }
                    ?.let { SourcedFeedbackCandidate(output, it, batch) }
            }
        }
        val independentObservedCandidates = independentFreshOutputs.flatMap { batch ->
            AndroidRiskSelectionPolicy.prioritizedFeedbackOutputs(batch.outputs).mapNotNull { output ->
                output.admittedCandidate(stale = !batch.isFreshAt(nowMs))
                    ?.let { it.copy(validUntilMs = minOf(it.validUntilMs, batch.validUntilElapsedRealtimeMs)) }
            }
        }
        val structuredCurrent = if (currentCandidates.any { it.output.isMeasuredProximityWarning() }) {
            currentCandidates.filterNot { it.output.isMeasuredProximityWarning() }
        } else currentCandidates
        recordWarningObservation(structuredCurrent, warningContext, stale || !deviceGateAllowsAlerts, nowMs)
        val displayRequested = feedbackPolicy.proximityOnly && measuredWarningDisplayRequested()
        val warningTargets = if (displayRequested || (feedbackPolicy.proximityOnly && warningSelectionTraceEnabled)) buildList {
            fun addTargets(candidates: List<SourcedFeedbackCandidate>, model: SelectedMeasuredWarning.Model) {
                for (candidate in candidates) {
                    val output = candidate.output
                    if (output.measuredProximityRejection(nowMs) != null) continue
                    val until = feedbackPolicy.measuredWarningDisplayDeadline(candidate.feedback, nowMs) ?: continue
                    val capturedAt = candidate.feedback.observedAtElapsedRealtimeMs ?: continue
                    add(SelectedMeasuredWarning(model, output.frameId, output.trackId, output.bboxNorm, capturedAt, until))
                }
            }
            if (displayRequested) addTargets(currentCandidates, SelectedMeasuredWarning.Model.YOLO)
            addTargets(independentCandidates, SelectedMeasuredWarning.Model.FASTSAM)
        } else emptyList()
        // A callback must not claim a reservation between representative selection and its
        // cancellation. Policy entry points synchronize on this same reentrant monitor.
        val dispatch = synchronized(feedbackPolicy) {
            val regions = coalesceCurrentWarningRegions(currentCandidates, independentCandidates, nowMs)
            val selected = regions.candidates
            val selectedTrackIds = selected.mapTo(hashSetOf()) { it.feedback.trackId }
            val suppressedTrackIds = (currentCandidates + independentCandidates).mapTo(hashSetOf()) { it.feedback.trackId }
                .apply { removeAll(selectedTrackIds) }
            // A claimed reservation survives normal missing-frame reconciliation. Explicitly remove
            // a suppressed duplicate so neither its delayed start nor late completion owns a delivery.
            feedbackPolicy.cancelFeedbackForTracks(suppressedTrackIds)
            regions.historyTransfers.forEach { (source, target) ->
                feedbackPolicy.carryCompletedFeedbackHistory(source, target)
            }
            val candidates = selected.map { it.feedback }
                .sortedWith(compareByDescending<FeedbackCandidate> { it.level.ordinal }.thenByDescending { it.confidence })
            val trackBlocks = if (warningSelectionTraceEnabled && warningTargets.isNotEmpty()) HashMap<String, String>() else null
            var frameBlock: String? = null
            val action = feedbackPolicy.evaluateCandidates(candidates, deviceGateAllowsAlerts, nowMs,
                observedCandidates = currentObservedCandidates.map { it.feedback } + independentObservedCandidates,
                selectionBlock = trackBlocks?.let { blocks ->
                    { trackId, reason -> if (trackId == null) frameBlock = reason else blocks[trackId] = reason }
                })
            val outputEvaluation = feedbackPolicy.lastOutputEvaluation()
            val activeKeys = feedbackPolicy.activeFeedbackDeliveryKeys(candidates, deviceGateAllowsAlerts, nowMs)
            val warningSelectionTrace = if (trackBlocks == null) emptyList() else {
                warningTargets.map { target ->
                    val reason = when {
                        !deviceGateAllowsAlerts -> "DEVICE_GATE_BLOCKED"
                        target.trackId in suppressedTrackIds -> "REGION_COALESCED"
                        action?.trackId == target.trackId -> "SELECTED"
                        else -> outputEvaluation?.rejectionsByTrack?.get(target.trackId)?.firstOrNull()?.name
                            ?: trackBlocks[target.trackId] ?: frameBlock
                            ?: if (action != null) "OTHER_OUTPUT_SELECTED" else "NO_QUEUE_SELECTION"
                    }
                    WarningSelectionTrace(target, reason)
                }
            }
            TactileFrameFeedbackDispatch(
                activeRiskTrackIds = feedbackPolicy.activeRiskTrackIds(
                    candidates = candidates,
                    deviceGateAllowsAlerts = deviceGateAllowsAlerts,
                    nowMs = nowMs,
                ),
                activeFeedbackDeliveryKeys = activeKeys,
                deviceGateAllowsAlerts = deviceGateAllowsAlerts,
                action = action,
                policyEvaluatedAtMs = nowMs,
                outputEvaluation = outputEvaluation,
                distanceOutputsByDeliveryKey = selected.filter { !it.feedback.stale }.associate {
                    it.feedback.deliveryKey to it.output.copy(sourceValidUntilElapsedRealtimeMs = it.feedback.validUntilMs)
                },
                measuredWarningBatch = action?.takeIf { it.isMeasuredProximityWarning() }?.let { warning ->
                    val key = warning.deliveryKey
                    selected.singleOrNull { it.feedback.deliveryKey == key }?.independentBatch
                },
                measuredWarningTargets = if (displayRequested) warningTargets else emptyList(),
                warningSelectionTrace = warningSelectionTrace,
            )
        }
        (feedbackActuatorOverride ?: feedbackActuator).emit(dispatch)
        return dispatch
    }

    private fun coalesceCurrentWarningRegions(
        primary: List<SourcedFeedbackCandidate>,
        independent: List<SourcedFeedbackCandidate>,
        nowMs: Long,
    ): WarningRegionSelection {
        val all = primary + independent
        val eligibleKeys = feedbackPolicy.activeFeedbackDeliveryKeys(all.map { it.feedback }, true, nowMs)
        val pairs = primary.flatMap { first ->
            independent.filter { second ->
                !first.output.isMeasuredProximityWarning() && !second.output.isMeasuredProximityWarning() &&
                first.feedback.deliveryKey in eligibleKeys && second.feedback.deliveryKey in eligibleKeys &&
                    (sameCapturedWarningRegion(first, second) || sameContinuouslyObservedWarningRegion(first, second, nowMs))
            }.map { second -> first to second }
        }
        val primaryMatchCounts = pairs.groupingBy { it.first }.eachCount()
        val independentMatchCounts = pairs.groupingBy { it.second }.eachCount()
        val suppressed = hashSetOf<SourcedFeedbackCandidate>()
        val transfers = mutableListOf<Pair<String, String>>()
        pairs.forEach { (first, second) ->
            // Preserve ambiguous nearby objects: only a unique match in both sources is consumed.
            if (primaryMatchCounts[first] != 1 || independentMatchCounts[second] != 1) return@forEach
            // An already accepted equal-severity warning keeps its original source ownership.
            // Cancelling it merely because the primary catches up would restart the same alert.
            val keepIndependent = second.feedback.level.ordinal > first.feedback.level.ordinal ||
                (second.feedback.level == first.feedback.level &&
                    feedbackPolicy.hasClaimedFeedbackDelivery(second.feedback.trackId, second.feedback.level))
            val discarded = if (keepIndependent) first else second
            val retained = if (discarded === first) second else first
            suppressed += discarded
            transfers += discarded.feedback.trackId to retained.feedback.trackId
        }
        return WarningRegionSelection(all.filterNot { it in suppressed }, transfers)
    }

    private fun recordWarningObservation(
        primary: List<SourcedFeedbackCandidate>,
        context: WarningRegionContext?,
        invalid: Boolean,
        nowMs: Long,
    ) {
        if (context != warningContext || invalid || context == null ||
            warningObservations.lastOrNull()?.observedAtMs?.let { nowMs < it } == true
        ) warningObservations.clear()
        warningContext = context.takeUnless { invalid }
        if (warningContext == null) return
        val frameIds = primary.map { it.output.frameId }.distinct()
        // A missing/invalid current observation breaks continuity, even if the ID later returns.
        if (frameIds.size != 1 || frameIds.single() <= 0L) {
            warningObservations.clear()
            return
        }
        val frameId = frameIds.single()
        val previous = warningObservations.lastOrNull()
        if (previous != null && frameId <= previous.frameId) {
            // Replaying a capture cannot extend its observation history.
            if (frameId == previous.frameId && primary == previous.candidates) return
            warningObservations.clear()
        }
        warningObservations.addLast(WarningObservation(frameId, nowMs, primary))
        while (warningObservations.size > warningTrackingLimits.maxHistoryFrames ||
            nowMs - warningObservations.first().observedAtMs > UnknownObjectFeedbackPolicy.MAX_SOURCE_AGE_MS
        ) warningObservations.removeFirst()
    }

    private fun sameContinuouslyObservedWarningRegion(
        primary: SourcedFeedbackCandidate,
        independent: SourcedFeedbackCandidate,
        nowMs: Long,
    ): Boolean {
        val context = warningContext ?: return false
        val batch = independent.independentBatch ?: return false
        if (batch.sourceEpoch != context.epoch || batch.sourceFrameId >= primary.output.frameId ||
            primary.output.timestampMs - batch.sourceTimestampMs !in 1L..UnknownObjectFeedbackPolicy.MAX_SOURCE_AGE_MS
        ) return false
        val history = warningObservations.dropWhile { it.frameId < batch.sourceFrameId }
        val captured = history.firstOrNull()?.takeIf { it.frameId == batch.sourceFrameId } ?: return false
        if (history.last().frameId != primary.output.frameId || history.size < 2) return false
        // Match the auxiliary mask at its actual capture, including every primary peer there.
        // The link is warning-region evidence, not a new object identity or current geometry.
        val captureMatches = captured.candidates.filter { sameCapturedWarningRegion(it, independent) }
        val anchor = captureMatches.singleOrNull()?.takeIf { it.feedback.trackId == primary.feedback.trackId }
            ?: return false
        var previous = captured
        var previousCandidate = anchor
        for (observation in history) {
            val candidate = observation.candidates.singleOrNull { it.feedback.trackId == primary.feedback.trackId }
                ?: return false
            if (candidate.feedback.deliveryKey !in feedbackPolicy.activeFeedbackDeliveryKeys(listOf(candidate.feedback), true, nowMs) ||
                candidate.feedback.stale ||
                !candidate.feedback.alertableLevel || !hasCurrentMetricRegion(candidate.output) ||
                candidate.output.timestampMs != candidate.output.frameId / 1_000_000L ||
                candidate.output.className != anchor.output.className ||
                candidate.output.motionEstimate.direction != anchor.output.motionEstimate.direction ||
                observation.frameId - previous.frameId > warningTrackingLimits.maxFrameGapMs * 1_000_000L ||
                observation.observedAtMs - previous.observedAtMs > warningTrackingLimits.maxFrameGapMs ||
                !compatibleMetricRegions(previousCandidate.output, candidate.output) ||
                !compatibleMetricRegions(anchor.output, candidate.output) ||
                observation.candidates.count { peer ->
                    hasCurrentMetricRegion(peer.output) && compatibleMetricRegions(peer.output, candidate.output)
                } != 1
            ) return false
            previous = observation
            previousCandidate = candidate
        }
        return true
    }

    private fun sameCapturedWarningRegion(
        primary: SourcedFeedbackCandidate,
        independent: SourcedFeedbackCandidate,
    ): Boolean {
        val a = primary.output
        val b = independent.output
        val batch = independent.independentBatch ?: return false
        // This is also the capture-aligned anchor for the bounded temporal continuity check.
        if (a.frameId <= 0L || a.frameId != batch.sourceFrameId || b.frameId != batch.sourceFrameId ||
            a.timestampMs != a.frameId / 1_000_000L || a.timestampMs != batch.sourceTimestampMs ||
            b.timestampMs != batch.sourceTimestampMs ||
            !primary.feedback.alertableLevel || !independent.feedback.alertableLevel ||
            !hasCurrentMetricRegion(a) || !hasCurrentMetricRegion(b)
        ) return false
        return compatibleMetricRegions(a, b)
    }

    private fun compatibleMetricRegions(a: TrackedObjectDepth, b: TrackedObjectDepth): Boolean {
        if (abs(requireNotNull(a.riskDistanceM) - requireNotNull(b.riskDistanceM)) > 0.30f) return false
        val left = a.bboxNorm
        val right = b.bboxNorm
        val width = (minOf(left.x + left.width, right.x + right.width) - maxOf(left.x, right.x)).coerceAtLeast(0f)
        val height = (minOf(left.y + left.height, right.y + right.height) - maxOf(left.y, right.y)).coerceAtLeast(0f)
        val intersection = width * height
        val union = left.area + right.area - intersection
        return union > 0f && intersection / union >= 0.70f
    }

    private fun hasCurrentMetricRegion(output: TrackedObjectDepth): Boolean {
        val box = output.bboxNorm
        return output.source.metric && output.walkingObstacleCandidate &&
            output.riskDistanceM?.let { it.isFinite() && it > 0f } == true &&
            output.confidence.hardGate.isFinite() && output.confidence.hardGate > 0f &&
            output.confidence.freshnessQuality.isFinite() && output.confidence.freshnessQuality > 0f &&
            box.x.isFinite() && box.y.isFinite() && box.width.isFinite() && box.height.isFinite() &&
            box.x >= 0f && box.y >= 0f && box.width > 0f && box.height > 0f &&
            box.x + box.width <= 1f && box.y + box.height <= 1f
    }

    fun <T> matchingFrameEvidenceOrNull(
        evidence: T?,
        identity: AndroidTactileFrameIdentity,
        context: TactileProjectionContext?,
        requireDepthMapper: Boolean,
    ): T? = evidence?.takeIf { identity.matchesCapture(context, requireDepthMapper) }
}

internal fun createProductionAndroidTactileFrameCoordinator(
    feedbackPolicy: WalkSafeFeedbackPolicy,
    feedbackActuator: TactileFrameFeedbackActuator,
): AndroidTactileFrameCoordinator = AndroidTactileFrameCoordinator(
    tactileRouteGuidance = AndroidTactileRouteGuidance(),
    feedbackPolicy = feedbackPolicy,
    feedbackActuator = feedbackActuator,
)

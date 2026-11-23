package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.feedback.NamedWarningProbe
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.AndroidRiskSelectionPolicy
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.CurrentTrackedFrameObservation
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackBatch
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackAction
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackCandidate
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackOutputEvaluationSnapshot
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackOutputRejection
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.OBSTACLE_SPEECH_COOLDOWN_REASON
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning
import kr.co.hanium.dreamup.walksafe.feedback.measuredProximityRejection
import kr.co.hanium.dreamup.walksafe.feedback.proximityFeedbackOutput
import kr.co.hanium.dreamup.walksafe.feedback.usesMeasuredProximity
import kr.co.hanium.dreamup.walksafe.feedback.toFeedbackCandidate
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
    val measuredWarningTargets: List<SelectedMeasuredWarning> = emptyList(),
)

internal fun interface TactileFrameFeedbackActuator {
    fun emit(dispatch: TactileFrameFeedbackDispatch)
}

/** Debug-only output diagnostics shared by frame evaluation and asynchronous delivery. */
internal object ObstacleOutputDiagnostics {
    private val debugClone = BuildConfig.NO_DEVICE_CHECK && BuildConfig.DEBUG
    @Volatile var sink: ((String) -> Unit)? = null
    val enabled: Boolean get() = debugClone && sink != null
    private const val MAX_TRACK_REASONS = 512
    private const val MAX_LINES_PER_SECOND = 32
    private const val DEDUP_MS = 5_000L
    private data class Key(val model: String, val trackId: String, val stage: String, val reason: String)
    private val lastLoggedAtMs = if (debugClone) linkedMapOf<Key, Long>() else null
    private var windowStartMs = 0L
    private var windowCount = 0

    @Synchronized
    fun record(output: TrackedObjectDepth?, stage: String, reason: String) {
        if (output == null) return
        val lastLogged = lastLoggedAtMs ?: return
        val emit = sink ?: return
        val nowMs = System.nanoTime() / 1_000_000L
        if (windowCount == 0 || nowMs - windowStartMs >= 1_000L) {
            windowStartMs = nowMs
            windowCount = 0
        }
        if (windowCount >= MAX_LINES_PER_SECOND) return
        val model = if (output.className == UnknownObjectFeedbackPolicy.CLASS_NAME) "FastSAM" else "YOLO"
        val key = Key(model, output.trackId, stage, reason)
        val last = lastLogged[key]
        if (last != null && nowMs - last < DEDUP_MS) return
        lastLogged.remove(key)
        if (lastLogged.size >= MAX_TRACK_REASONS) lastLogged.remove(lastLogged.keys.first())
        lastLogged[key] = nowMs
        windowCount++
        emit("model=$model stage=$stage frame=${output.frameId} track=${output.trackId} reason=$reason")
    }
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
    @Volatile internal var namedWarningProbe: NamedWarningProbe? = null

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
        val origin = evidence?.visualFrameKey?.let { key ->
            namedWarningProbe?.begin(key.frameId, key.capturedAtElapsedRealtimeMs)
        }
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
        ).also { prepared ->
            if (origin != null) {
                val depth = when {
                    !prepared.depthProcessingAttempted -> 1
                    guidance.outputs.none { it.validSampleCount > 0 } -> 2
                    guidance.outputs.none { it.depthAvailability == kr.co.hanium.dreamup.walksafe.depth.DepthAvailability.MEASURED } -> 3
                    else -> 4
                }
                prepared.namedCapture = origin.probe.finish(origin, depth)
            }
        }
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

    /** Production binds preview-correct screen geometry independently of the debug panel. */
    var screenCenterAdmission: (TrackedObjectDepth) -> Boolean = { true }

    fun dispatchFeedback(
        frame: TactileSnapshotFrameResult,
        stale: Boolean,
        deviceGateAllowsAlerts: Boolean,
        nowMs: Long,
        feedbackActuatorOverride: TactileFrameFeedbackActuator? = null,
        independentFreshOutputs: List<UnknownObjectFeedbackBatch> = emptyList(),
        warningContext: WarningRegionContext? = null,
    ): TactileFrameFeedbackDispatch = dispatchReceiptFeedback(frame, stale, deviceGateAllowsAlerts,
        nowMs, feedbackActuatorOverride, independentFreshOutputs, warningContext, null)

    internal fun dispatchReceiptFeedback(
        frame: TactileSnapshotFrameResult,
        stale: Boolean,
        deviceGateAllowsAlerts: Boolean,
        nowMs: Long,
        feedbackActuatorOverride: TactileFrameFeedbackActuator?,
        independentFreshOutputs: List<UnknownObjectFeedbackBatch>,
        warningContext: WarningRegionContext?,
        proof: NamedWarningProbe.Receipt?,
    ): TactileFrameFeedbackDispatch {
        // Expired evidence cannot own a representative region or suppress another source.
        // Missing per-output capture leases remain fail-closed; dispatch time cannot create one.
        // Resolve same-capture state conflicts at dispatch time: per-output leases can expire
        // between frame composition and delivery, and a still-live warning must not disappear.
        fun prioritized(outputs: List<TrackedObjectDepth>): List<TrackedObjectDepth> {
            val projected = if (!feedbackPolicy.proximityOnly) outputs else outputs.mapNotNull { output ->
                if (usesMeasuredProximity(output.className) && !screenCenterAdmission(output)) {
                    ObstacleOutputDiagnostics.record(output, "output", "OUTSIDE_SCREEN_CENTER_BAND")
                    return@mapNotNull null
                }
                val result = output.proximityFeedbackOutput(nowMs)
                if (ObstacleOutputDiagnostics.enabled && result == null) {
                    output.measuredProximityRejection(nowMs)?.let {
                        ObstacleOutputDiagnostics.record(output, "output", it.name)
                    }
                }
                result
            }
            if (ObstacleOutputDiagnostics.enabled) {
                projected.forEach { output ->
                    val message = output.userFacing.message
                    if (message.isNullOrBlank()) {
                        val reason = if (message == null) "NO_OUTPUT_MESSAGE" else FeedbackOutputRejection.BLANK_MESSAGE.name
                        ObstacleOutputDiagnostics.record(output, "output", reason)
                    }
                }
            }
            return AndroidRiskSelectionPolicy.prioritizedFeedbackOutputs(projected)
        }
        val currentOutputs = AndroidRiskSelectionPolicy.resolveConflictingStateFeedback(
            frame.guidance.outputs, nowElapsedRealtimeMs = nowMs,
        )
        if (ObstacleOutputDiagnostics.enabled && currentOutputs.size < frame.guidance.outputs.size) {
            val retained = currentOutputs.mapTo(hashSetOf()) { it.trackId }
            frame.guidance.outputs.forEach { output ->
                if (output.trackId !in retained) {
                    ObstacleOutputDiagnostics.record(output, "output", "CONFLICTING_STATE_COALESCED")
                }
            }
        }
        val currentObservedCandidates = prioritized(currentOutputs).mapNotNull { output ->
            output.toFeedbackCandidate(stale = stale)
                ?.let { SourcedFeedbackCandidate(output, it) }
        }
        val currentCandidates = currentObservedCandidates.filter { nowMs <= it.feedback.validUntilMs }
        val independentObservedCandidates = independentFreshOutputs.flatMap { batch ->
            val batchFresh = batch.isFreshAt(nowMs)
            prioritized(batch.outputs).mapNotNull { output ->
                output.toFeedbackCandidate(stale = !batchFresh)
                    ?.let { it.copy(validUntilMs = minOf(it.validUntilMs, batch.validUntilElapsedRealtimeMs)) }
                    ?.let { SourcedFeedbackCandidate(output, it, batch) }
            }
        }
        val independentCandidates = independentObservedCandidates.filter {
            !it.feedback.stale && nowMs <= it.feedback.validUntilMs
        }
        recordWarningObservation(currentCandidates, warningContext, stale || !deviceGateAllowsAlerts, nowMs)
        // A speech claim may merge overlapping objects or be cooling down. Display the
        // independently eligible evidence from both models before either decision.
        val warningTargets = if (feedbackPolicy.proximityOnly && deviceGateAllowsAlerts) buildList {
            fun addTargets(candidates: List<SourcedFeedbackCandidate>) {
                for (candidate in candidates) {
                    val untilMs = feedbackPolicy.measuredWarningDisplayDeadline(candidate.feedback, nowMs) ?: continue
                    val output = candidate.output
                    val model = if (candidate.independentBatch == null) SelectedMeasuredWarning.Model.YOLO
                        else SelectedMeasuredWarning.Model.FASTSAM
                    add(SelectedMeasuredWarning(model, output.frameId, output.trackId, output.bboxNorm,
                        requireNotNull(candidate.feedback.observedAtElapsedRealtimeMs), untilMs))
                }
            }
            addTargets(currentCandidates)
            addTargets(independentCandidates)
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
            val observed = currentObservedCandidates.map { it.feedback } + independentObservedCandidates.map { it.feedback }
            val probe = proof?.capture?.origin?.probe
            val action = if (probe == null) {
                feedbackPolicy.evaluateCandidates(candidates, deviceGateAllowsAlerts, nowMs, observedCandidates = observed)
            } else feedbackPolicy.evaluateObservedCandidates(candidates, deviceGateAllowsAlerts, nowMs, observed) { owner, candidate ->
                // Delivery keys are reused across captures. Bind the diagnostic probe to
                // the exact reservation, not to a later frame with the same key.
                val exact = selected.singleOrNull { it.feedback === candidate }
                if (exact != null && proof != null && exact.independentBatch == null &&
                    exact.output.frameId == proof.capture.origin.frameId &&
                    exact.output.source.metric && candidate.level >= MessageLevel.CAUTION
                ) probe.reserve(proof, owner, candidate.level.ordinal)
            }
            val evaluation = feedbackPolicy.lastOutputEvaluation()
            if (probe != null) {
                var reasons = 0
                evaluation?.frameRejection?.let { reasons = reasons or (1 shl it.ordinal) }
                evaluation?.rejectionsByTrack?.values?.forEach { entries ->
                    entries.forEach { reasons = reasons or (1 shl it.ordinal) }
                }
                probe.policy(proof, when {
                    action != null && action.deliveryOwner?.namedWarningProbe === probe -> 4
                    action != null -> 5
                    reasons != 0 -> 2
                    candidates.isEmpty() -> 1
                    else -> 3
                }, reasons)
            }
            val dispatch = TactileFrameFeedbackDispatch(
                activeRiskTrackIds = feedbackPolicy.activeRiskTrackIds(
                    candidates = candidates,
                    deviceGateAllowsAlerts = deviceGateAllowsAlerts,
                    nowMs = nowMs,
                ),
                activeFeedbackDeliveryKeys = feedbackPolicy.activeFeedbackDeliveryKeys(
                    candidates = candidates,
                    deviceGateAllowsAlerts = deviceGateAllowsAlerts,
                    nowMs = nowMs,
                ),
                deviceGateAllowsAlerts = deviceGateAllowsAlerts,
                action = action,
                policyEvaluatedAtMs = nowMs,
                outputEvaluation = evaluation,
                distanceOutputsByDeliveryKey = selected.filter { !it.feedback.stale }.associate {
                    it.feedback.deliveryKey to it.output.copy(sourceValidUntilElapsedRealtimeMs = it.feedback.validUntilMs)
                },
                measuredWarningTargets = warningTargets,
            )
            if (ObstacleOutputDiagnostics.enabled) {
                // The immutable snapshot is from this dispatch, not a later frame on the UI thread.
                val reasons = dispatch.outputEvaluation?.rejectionsByTrack.orEmpty()
                fun logPolicyReasons(candidate: SourcedFeedbackCandidate) {
                    reasons[candidate.feedback.trackId]?.forEach { reason ->
                        ObstacleOutputDiagnostics.record(candidate.output, "output", reason.name)
                    }
                }
                currentObservedCandidates.forEach { logPolicyReasons(it) }
                independentObservedCandidates.forEach { logPolicyReasons(it) }
                val speechCoolingDown = !feedbackPolicy.obstacleSpeechAllowed(nowMs)
                val actionKey = dispatch.action?.deliveryKey
                fun logUnselected(candidate: SourcedFeedbackCandidate) {
                    val feedback = candidate.feedback
                    if (reasons.containsKey(feedback.trackId)) return
                    val key = feedback.deliveryKey
                    if (key == actionKey) return
                    val reason = when {
                        feedback.trackId in suppressedTrackIds -> "WARNING_REGION_COALESCED"
                        key !in dispatch.activeFeedbackDeliveryKeys -> "OUTPUT_NOT_ACTIVE"
                        speechCoolingDown && feedback.alertableLevel -> OBSTACLE_SPEECH_COOLDOWN_REASON
                        actionKey != null -> "ANOTHER_DELIVERY_SELECTED"
                        // The snapshot does not expose pending reservations or queue eligibility.
                        else -> "NO_DELIVERY_SELECTED"
                    }
                    ObstacleOutputDiagnostics.record(candidate.output, "output", reason)
                }
                currentCandidates.forEach { logUnselected(it) }
                independentCandidates.forEach { logUnselected(it) }
            }
            dispatch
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

package kr.co.hanium.dreamup.walksafe.feedback.delivery

import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.feedback.*
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.feedback.shouldSuppressFeedbackDuringVoiceRecognition
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

/** Owns delivery claims, terminal timers and the READY slot; never collects sensor observations. */
internal class RiskFeedbackDeliveryController<Receipt>(
    private val feedbackPolicy: WalkSafeFeedbackPolicy,
    private val frameStateLock: Any,
    private val phoneMountingObservationLock: Any,
    private val admission: RiskFeedbackAdmission,
    private val output: RiskFeedbackOutput,
    private val scheduler: RiskFeedbackScheduler,
    private val log: RiskFeedbackLog,
    private val frames: RiskFeedbackFrameDelivery<Receipt>,
) {
    private data class SpeechReadyRiskInput<Receipt>(
        val frame: TactileSnapshotFrameResult,
        val stale: Boolean,
        val qualitativeMode: Boolean,
        val feedbackGeneration: Int,
        val producerIsCurrent: () -> Boolean,
        val currentGateAllowsAlerts: (Long) -> Boolean,
        val feedbackActuatorOverride: TactileFrameFeedbackActuator?,
        val warningContext: kr.co.hanium.dreamup.walksafe.navigation.WarningRegionContext?,
        val guardedFeedbackDelivery: ((TactileFrameFeedbackDispatch, () -> Boolean) -> Unit)?,
        val sourceReceipt: Receipt?,
        val nowElapsedRealtimeMs: () -> Long,
    )

    private data class FeedbackDeliveryState(
        val activeFeedbackDeliveryKeys: Set<String> = emptySet(),
        val deviceGateAllowsAlerts: Boolean = false,
        val observedAtMs: Long = 0L,
        val distanceOutputsByDeliveryKey: Map<String, TrackedObjectDepth> = emptyMap(),
        val producerScope: FeedbackRejectionProducerScope? = null,
        val producerIsCurrent: (() -> Boolean)? = null,
    )

    private data class MeasuredWarningCapture(
        val source: TrackedObjectDepth,
        val scope: FeedbackRejectionProducerScope,
        val independentBatch: UnknownObjectFeedbackBatch?,
    )

    private data class PendingFeedbackTerminalResolution(
        val action: FeedbackAction,
        val policyEvaluatedAtMs: Long,
        val runnable: Runnable,
    )

    private var latestSpeechReadyRiskInput: SpeechReadyRiskInput<Receipt>? = null

    @Volatile
    private var latestFeedbackDeliveryState = FeedbackDeliveryState()

    private var feedbackRejectionFieldSessionId: String? = null

    private var lastFeedbackRejectionProducerScope: FeedbackRejectionProducerScope? = null

    private var lastFeedbackRejectionLifecycleGeneration: Int? = null

    private var lastFeedbackRejectionReasons: Set<FeedbackOutputRejection> = emptySet()

    private var pendingFeedbackTerminalResolution: PendingFeedbackTerminalResolution? = null

    fun emitTactileFrameFeedback(
        dispatch: TactileFrameFeedbackDispatch,
        producerScope: FeedbackRejectionProducerScope? = null,
        startIsCurrent: (() -> Boolean)? = null,
        producerIsCurrent: (() -> Boolean)? = null,
    ) {
        val feedbackGeneration = admission.generation()
        val activeRiskTrackIds = dispatch.activeRiskTrackIds
        val feedbackAction = dispatch.action
        val elapsedRealtimeMs = dispatch.policyEvaluatedAtMs
        val measuredCapture = if (feedbackAction?.isMeasuredProximityWarning() == true &&
            producerScope != null && producerIsCurrent != null && startIsCurrent != null
        ) {
            dispatch.distanceOutputsByDeliveryKey[feedbackAction.deliveryKey]?.let {
                MeasuredWarningCapture(it, producerScope, dispatch.measuredWarningBatch)
            }
        } else null
        scheduler.runOnUiThread {
            if (!admission.lifecycleCurrent(feedbackGeneration)) {
                feedbackAction?.let { action ->
                    feedbackPolicy.rejectUndeliveredFeedback(action, elapsedRealtimeMs)
                }
                return@runOnUiThread
            }
            if (producerIsCurrent?.invoke() == false) {
                feedbackAction?.let { action ->
                    feedbackPolicy.rejectUndeliveredFeedback(action, elapsedRealtimeMs)
                }
                return@runOnUiThread
            }
            latestFeedbackDeliveryState = FeedbackDeliveryState(
                activeFeedbackDeliveryKeys = dispatch.activeFeedbackDeliveryKeys,
                deviceGateAllowsAlerts = dispatch.deviceGateAllowsAlerts,
                observedAtMs = dispatch.policyEvaluatedAtMs,
                distanceOutputsByDeliveryKey = dispatch.distanceOutputsByDeliveryKey,
                producerScope = producerScope,
                producerIsCurrent = producerIsCurrent.takeIf { dispatch.distanceOutputsByDeliveryKey.isNotEmpty() },
            )
            val outputEvaluation = dispatch.outputEvaluation
            if (
                producerScope != null && producerIsCurrent != null &&
                feedbackRejectionFieldSessionId != null && log.initialized() &&
                outputEvaluation != null &&
                outputEvaluation.evaluatedAtMs == dispatch.policyEvaluatedAtMs &&
                outputEvaluation.deviceGateAllowsAlerts == dispatch.deviceGateAllowsAlerts
            ) {
                val reasons = (
                    outputEvaluation.rejectionsByTrack.values.flatten() +
                        listOfNotNull(outputEvaluation.frameRejection)
                    ).distinct().toSet()
                if (
                    lastFeedbackRejectionProducerScope != producerScope ||
                    lastFeedbackRejectionLifecycleGeneration != feedbackGeneration ||
                    lastFeedbackRejectionReasons != reasons
                ) {
                    reasons.forEach { reason ->
                        log.recordEvent(
                            "feedback_output_rejected",
                            mapOf(
                                "reason" to reason.name,
                                "elapsed_realtime_ms" to outputEvaluation.evaluatedAtMs,
                            ),
                        )
                    }
                    lastFeedbackRejectionProducerScope = producerScope
                    lastFeedbackRejectionLifecycleGeneration = feedbackGeneration
                    lastFeedbackRejectionReasons = reasons
                }
            }
            output.reconcileTalkBackRiskTracks(activeRiskTrackIds)
            feedbackAction?.let { emitFeedbackAction(it, elapsedRealtimeMs, startIsCurrent, measuredCapture) }
        }
    }

    fun resetFeedbackOutputRejectionDiagnostics() {
        lastFeedbackRejectionProducerScope = null
        lastFeedbackRejectionLifecycleGeneration = null
        lastFeedbackRejectionReasons = emptySet()
    }

    /** App-owned risk feedback retains explicit speech completion, including with TalkBack. */
    private fun emitFeedbackAction(
        action: FeedbackAction,
        policyEvaluatedAtMs: Long,
        startIsCurrent: (() -> Boolean)? = null,
        submittedCapture: MeasuredWarningCapture? = null,
    ) {
        val generation = admission.generation()
        if (!scheduler.isMainThread()) {
            scheduler.runOnUiThread {
                if (!admission.lifecycleCurrent(generation)) {
                    feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
                    return@runOnUiThread
                }
                emitFeedbackAction(action, policyEvaluatedAtMs, startIsCurrent, submittedCapture)
            }
            return
        }
        val measuredWarning = action.isMeasuredProximityWarning()
        val obstacleSpeech = action.deliveryOwner?.usesObstacleSpeechSlot == true || measuredWarning
        if (!admission.lifecycleCurrent(generation) || startIsCurrent?.invoke() == false ||
            (measuredWarning && action.deliveryOwner == null) ||
            !isFeedbackActionStillDeliverable(action, submittedCapture)) {
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        // A nonurgent caution waits for a fresh observation after the current sentence. Do not
        // claim it or confirm vibration-only delivery, which would consume its speech retry.
        if (action.level == MessageLevel.CAUTION && output.currentActor()?.isAppSpeechActive() == true) {
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        // A rejected replacement proposal must leave the accepted old waveform's timer intact.
        if (action.replacesDeliveryOwner == null) cancelPendingFeedbackTerminalResolution()
        if (!feedbackPolicy.claimFeedbackDelivery(action, policyEvaluatedAtMs, scheduler.nowMs())) return
        if (!feedbackPolicy.hasClaimedFeedbackDelivery(action)) {
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        val expectedWalkEpoch = admission.runtimeEpochOrNull()
        var measuredSpeechAccepted = false
        var obstacleActor: AndroidFeedbackActuator? = null
        var cancelled = false
        val completionCurrent: () -> Boolean = {
            !cancelled && expectedWalkEpoch != null &&
                admission.lifecycleCurrent(generation) &&
                admission.runtimeEpochOrNull() == expectedWalkEpoch &&
                feedbackPolicy.hasClaimedFeedbackDelivery(action)
        }
        val outputCurrent: () -> Boolean = {
            completionCurrent() && (measuredSpeechAccepted || startIsCurrent?.invoke() != false) &&
                isFeedbackActionStillDeliverable(action, submittedCapture, measuredSpeechAccepted) &&
                (action.level != MessageLevel.INFO || !output.guidanceVoiceInputActive()) &&
                (!obstacleSpeech || ((obstacleActor == null || output.currentActor() === obstacleActor) &&
                    feedbackPolicy.obstacleSpeechAllowed(scheduler.nowMs())))
        }
        val cancelDelivery: () -> Unit = {
            scheduler.runOnUiThread {
                cancelled = true
                // An old callback must not retire a newer action's terminal timer.
                val pending = pendingFeedbackTerminalResolution
                if (pending?.action == action && pending.policyEvaluatedAtMs == policyEvaluatedAtMs) {
                    cancelPendingFeedbackTerminalResolution()
                }
                feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            }
        }
        if (!outputCurrent()) {
            cancelDelivery()
            return
        }
        val isRisk = action.level != MessageLevel.INFO
        if (isRisk) output.cancelGatewaySpeechInteraction("risk_feedback")
        if (isRisk && output.recognitionActive()) output.cancelVoiceCommandRecognition()
        if (shouldSuppressFeedbackDuringVoiceRecognition(output.guidanceVoiceInputActive(), isRisk) || !outputCurrent()) {
            cancelDelivery()
            return
        }
        val actuator = output.ensureActor()
        if (obstacleSpeech) obstacleActor = actuator
        if (isRisk) {
            val warningState = latestFeedbackDeliveryState
            val warningSource = warningState.distanceOutputsByDeliveryKey[action.deliveryKey]
            val warningScope = warningState.producerScope
            val feedbackStartedAtMs = scheduler.nowMs()
            var vibrationAccepted = false
            val dispatch = actuator.emit(
                action = action,
                isStillValidAtStart = outputCurrent,
                onSpeechCompleted = {
                    scheduler.runOnUiThread {
                        if (completionCurrent()) {
                            confirmFeedbackDelivery(action, policyEvaluatedAtMs, outputCompleted = true)
                        } else {
                            cancelDelivery()
                        }
                    }
                },
                onSpeechFailed = {
                    scheduler.runOnUiThread {
                        if (!completionCurrent()) {
                            cancelDelivery()
                        } else if (vibrationAccepted) {
                            scheduleFeedbackTerminalResolution(
                                action = action,
                                policyEvaluatedAtMs = policyEvaluatedAtMs,
                                generation = generation,
                                delayMs = (
                                    feedbackStartedAtMs + vibrationDurationMs(action) -
                                        scheduler.nowMs()
                                    ).coerceAtLeast(1L),
                            )
                        } else {
                            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
                        }
                    }
                },
                onSpeechCancelled = cancelDelivery,
                distanceAfterWarning = distance@{
                    if (obstacleSpeech) return@distance null
                    val source = latestFeedbackDeliveryState.distanceOutputsByDeliveryKey[action.deliveryKey] ?: return@distance null
                    val refreshed = action.copy(validUntilMs = source.sourceValidUntilElapsedRealtimeMs ?: return@distance null)
                    val text = source.distanceBriefingFor(action, scheduler.nowMs()) ?: return@distance null
                    fun detailCurrent(): Boolean {
                        if (cancelled || expectedWalkEpoch == null ||
                            !admission.lifecycleCurrent(generation) || admission.runtimeEpochOrNull() != expectedWalkEpoch) return false
                        val currentState = latestFeedbackDeliveryState
                        val currentSource = currentState.distanceOutputsByDeliveryKey[action.deliveryKey]
                        val currentScope = currentState.producerScope
                        if (warningScope != null && currentScope != null && !currentScope.sameRuntimeProducer(warningScope)) return false
                        val originalCurrent = startIsCurrent?.invoke() != false
                        // A later measurement may own the numeric sentence after the original warning started.
                        val currentProducer = currentState.producerIsCurrent?.invoke()
                        val corroborated = currentProducer == true && currentScope != null && warningScope != null &&
                            currentScope.sameRuntimeProducer(warningScope) &&
                            currentScope.epoch == expectedWalkEpoch && currentSource != null &&
                            warningSource != null && currentSource.isSubsequentMeasurementOf(warningSource)
                        return currentProducer != false && (originalCurrent || corroborated) &&
                            isFeedbackActionStillDeliverable(refreshed) &&
                            currentUnknownSupportsDistance(source, action, text, expectedWalkEpoch) &&
                            latestFeedbackDeliveryState === currentState
                    }
                    if (!detailCurrent()) null
                    else ObstacleDistanceSpeech(text, source.toFeedbackCandidate()!!.validUntilMs) {
                        val current = latestFeedbackDeliveryState.distanceOutputsByDeliveryKey[action.deliveryKey]
                        // A later frame may corroborate the exact prepared sentence before native START.
                        detailCurrent() && current != null &&
                            (current === source || current.isSubsequentMeasurementOf(source)) &&
                            current.distanceBriefingFor(action, scheduler.nowMs()) == text
                    }
                },
            )
            // The receipt authorized only this original submission. Later frames may neither
            // renew its lease nor revoke it just by publishing a newer, still-authorized receipt.
            measuredSpeechAccepted = measuredWarning && dispatch.speech == NavigationSpeechDispatchResult.ACCEPTED
            vibrationAccepted = dispatch.vibrationAccepted
            if (dispatch.speech != NavigationSpeechDispatchResult.ACCEPTED && !cancelled) {
                if (vibrationAccepted) {
                    scheduleFeedbackTerminalResolution(
                        action = action,
                        policyEvaluatedAtMs = policyEvaluatedAtMs,
                        generation = generation,
                        delayMs = (
                            feedbackStartedAtMs + vibrationDurationMs(action) - scheduler.nowMs()
                            ).coerceAtLeast(1L),
                    )
                } else {
                    feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
                }
            }
        } else {
            val speech = actuator.speakNavigation(
                message = action.message,
                isStillValidAtStart = outputCurrent,
                requiresExplicitTerminalCallback = true,
                onCompleted = {
                    scheduler.runOnUiThread {
                        if (completionCurrent()) {
                            confirmFeedbackDelivery(action, policyEvaluatedAtMs, outputCompleted = true)
                        } else {
                            cancelDelivery()
                        }
                    }
                },
                onFailed = cancelDelivery,
                onCancelled = cancelDelivery,
            )
            if (speech != NavigationSpeechDispatchResult.ACCEPTED) cancelDelivery()
        }
    }

    private fun TrackedObjectDepth.isSubsequentMeasurementOf(original: TrackedObjectDepth): Boolean {
        val previousAt = original.sourceObservedAtElapsedRealtimeMs ?: return false
        val currentAt = sourceObservedAtElapsedRealtimeMs ?: return false
        return trackId == original.trackId && source == original.source &&
            frameId > original.frameId && currentAt >= previousAt
    }

    private fun currentUnknownSupportsDistance(source: TrackedObjectDepth, action: FeedbackAction,
        text: String, epoch: WalkRuntimeEpoch): Boolean {
        if (!action.trackId.startsWith("unknown:")) return true
        val now = scheduler.nowMs()
        return admission.freshUnknownFeedbackBatches(now).any { batch ->
            batch.sourceEpoch == epoch && batch.isFreshAt(now) && batch.outputs.any { candidate ->
                candidate.trackId == source.trackId && candidate.source == source.source &&
                    candidate.userFacing.messageLevel == action.level && candidate.userFacing.message == action.message &&
                    ((candidate.frameId == source.frameId &&
                        candidate.sourceObservedAtElapsedRealtimeMs == source.sourceObservedAtElapsedRealtimeMs) ||
                        candidate.isSubsequentMeasurementOf(source)) && candidate.distanceBriefingFor(action, now) == text
            }
        }
    }

    private fun isFeedbackActionStillDeliverable(
        action: FeedbackAction,
        measuredCapture: MeasuredWarningCapture? = null,
        measuredSpeechAccepted: Boolean = false,
    ): Boolean {
        val current = latestFeedbackDeliveryState
        val nowMs = scheduler.nowMs()
        val measuredWarning = action.isMeasuredProximityWarning()
        val requiresRuntimeSafetyPermission = action.reason == "fresh_metric_depth_alert" ||
            action.reason == "fresh_metric_path_guidance" ||
            action.reason == "fresh_qualitative_depth_caution"
        if (requiresRuntimeSafetyPermission) {
            val epoch = admission.runtimeEpochOrNull() ?: return false
            val decision = admission.evaluateSafety(nowMs)
            if (!admission.runtimeEpochCurrent(epoch) ||
                decision.epoch != epoch || !decision.safetyOutputsAllowed
            ) return false
        }
        if (feedbackPolicy.proximityOnly && !measuredWarning && action.level >= MessageLevel.CAUTION) {
            val source = current.distanceOutputsByDeliveryKey[action.deliveryKey] ?: return false
            if (!source.checkedObstacleFeedbackAllowed(nowMs)) return false
        }
        if (measuredWarning) {
            val capture = measuredCapture ?: return false
            val source = capture.source
            if (!feedbackPolicy.proximityOnly || !source.isMeasuredProximityWarning() ||
                source.trackId != action.trackId || source.measuredProximityRejection(nowMs) != null ||
                !admission.runtimeEpochCurrent(capture.scope.epoch) ||
                admission.runtimeEpochOrNull() != capture.scope.epoch ||
                !admission.measuredCaptureScopeCurrent(capture.scope) ||
                current.producerScope?.sameRuntimeProducer(capture.scope) == false) return false
            if (!measuredSpeechAccepted && current.distanceOutputsByDeliveryKey[action.deliveryKey] !== source) return false
            if (action.trackId.startsWith("unknown:")) {
                val originalBatch = capture.independentBatch ?: return false
                if (!admission.unknownFeedbackTrackIsCurrent(action.trackId)) return false
                if (!measuredSpeechAccepted && admission.freshUnknownFeedbackBatches(nowMs).none { batch ->
                        batch.sourceEpoch == capture.scope.epoch && batch.isFreshAt(nowMs) &&
                            batch.sharesCaptureWith(originalBatch) && batch.outputs.any { output ->
                                output.frameId == source.frameId && output.timestampMs == source.timestampMs &&
                                    output.sourceObservedAtElapsedRealtimeMs == source.sourceObservedAtElapsedRealtimeMs &&
                                    output.trackId == source.trackId && output.source == source.source &&
                                    output.riskDistanceM == source.riskDistanceM && output.isMeasuredProximityWarning()
                            }
                    }) return false
            }
        }
        if (!measuredWarning && action.trackId.startsWith("unknown:") &&
            admission.freshUnknownFeedbackBatches(nowMs).none { batch ->
                batch.outputs.any { output ->
                    output.trackId == action.trackId && output.userFacing.message == action.message &&
                        output.userFacing.messageLevel == action.level
                }
            }
        ) return false
        val currentDeliveryGateAllowsAlerts = if (action.reason == "fresh_qualitative_depth_caution") {
            admission.qualitativeAllowsWork(nowMs)
        } else {
            admission.deviceGateAllowsAlerts()
        }
        return nowMs <= action.validUntilMs &&
            (measuredSpeechAccepted || action.deliveryKey in current.activeFeedbackDeliveryKeys) &&
            current.deviceGateAllowsAlerts &&
            current.observedAtMs <= nowMs &&
            currentDeliveryGateAllowsAlerts
    }

    private fun vibrationDurationMs(action: FeedbackAction): Long =
        action.vibrationPatternMs?.sum()?.coerceAtLeast(1L) ?: 1L

    private fun scheduleFeedbackTerminalResolution(
        action: FeedbackAction,
        policyEvaluatedAtMs: Long,
        generation: Int,
        delayMs: Long,
    ) {
        cancelPendingFeedbackTerminalResolution()
        if (!scheduler.hasTerminalView()) {
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        lateinit var resolution: Runnable
        resolution = Runnable {
            if (pendingFeedbackTerminalResolution?.runnable !== resolution) return@Runnable
            pendingFeedbackTerminalResolution = null
            if (admission.lifecycleCurrent(generation)) {
                // Only an accepted, uncancelled waveform owns this timer. Its completion can
                // outlive the capture deadline, which was checked before output started.
                confirmFeedbackDelivery(action, policyEvaluatedAtMs, outputCompleted = true)
            } else {
                feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            }
        }
        pendingFeedbackTerminalResolution = PendingFeedbackTerminalResolution(
            action = action,
            policyEvaluatedAtMs = policyEvaluatedAtMs,
            runnable = resolution,
        )
        scheduler.postTerminal(resolution, delayMs.coerceAtLeast(1L))
    }

    fun cancelPendingFeedbackTerminalResolution() {
        val pending = pendingFeedbackTerminalResolution ?: return
        pendingFeedbackTerminalResolution = null
        if (scheduler.hasTerminalView()) scheduler.removeTerminal(pending.runnable)
        feedbackPolicy.rejectUndeliveredFeedback(
            pending.action,
            pending.policyEvaluatedAtMs,
        )
    }

    private fun confirmFeedbackDelivery(
        action: FeedbackAction,
        policyEvaluatedAtMs: Long,
        outputCompleted: Boolean = false,
    ) {
        // Capture freshness limits output START, not completion of accepted speech/vibration.
        // Completion still requires the caller's lifecycle fence and the policy's claimed lease.
        val unknownContextCurrent = if (action.trackId.startsWith("unknown:"))
            admission.unknownFeedbackTrackIsCurrent(action.trackId)
            else true
        if (!unknownContextCurrent || !admission.deviceGateAllowsAlerts() ||
            (!outputCompleted && !isFeedbackActionStillDeliverable(action))
        ) {
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        val deliveredAtMs = scheduler.nowMs()
        val confirmed = synchronized(phoneMountingObservationLock) {
            if (!admission.phoneMountingOutputsAllowed()) {
                feedbackPolicy.rejectUndeliveredFeedback(
                    action,
                    policyEvaluatedAtMs,
                )
                false
            } else {
                feedbackPolicy.confirmFeedbackDelivery(
                    action,
                    policyEvaluatedAtMs,
                    deliveredAtMs,
                )
            }
        }
        if (!confirmed) return
        log.recordEvent(
            if (action.level == kr.co.hanium.dreamup.walksafe.depth.MessageLevel.INFO) {
                "path_guidance_emitted"
            } else {
                "risk_feedback_emitted"
            },
            mapOf("level" to action.level.name, "reason" to action.reason),
        )
    }

    fun reevaluateCurrentRiskAfterSpeechReady(
        expectedActuator: AndroidFeedbackActuator,
        expectedLifecycleGeneration: Int,
        nowMs: Long,
    ) = reevaluateRisk(expectedActuator, expectedLifecycleGeneration, nowMs, null, null)

    fun reevaluateCompletedUnknownRisk(batch: UnknownObjectFeedbackBatch, feedbackGeneration: Int,
        nowMs: Long, currentCaptureGate: () -> Boolean) =
        reevaluateRisk(null, feedbackGeneration, nowMs, batch, currentCaptureGate)

    private fun reevaluateRisk(
        expectedActuator: AndroidFeedbackActuator?,
        expectedLifecycleGeneration: Int,
        nowMs: Long,
        completedBatch: UnknownObjectFeedbackBatch?,
        currentCaptureGate: (() -> Boolean)?,
    ) {
        val input = synchronized(frameStateLock) { latestSpeechReadyRiskInput } ?: return
        if (completedBatch != null && (input.qualitativeMode || input.sourceReceipt == null ||
                completedBatch.outputs.none { it.userFacing.messageLevel >= MessageLevel.CAUTION })) return
        fun actorIsCurrent() = expectedActuator == null || output.currentActor() === expectedActuator
        fun inputCurrent(atMs: Long): Boolean {
            if (input.feedbackGeneration != expectedLifecycleGeneration ||
                !admission.lifecycleCurrent(expectedLifecycleGeneration) ||
                !actorIsCurrent() || (completedBatch == null && input.stale) ||
                synchronized(frameStateLock) { latestSpeechReadyRiskInput !== input }) return false
            // Source and capability checks can take other locks; the slot lock protects only identity.
            if (!input.producerIsCurrent()) return false
            if (completedBatch != null && (completedBatch.sourceEpoch != admission.runtimeEpochOrNull() ||
                    !completedBatch.isFreshAt(atMs))) return false
            if (!(currentCaptureGate?.invoke() ?: input.currentGateAllowsAlerts(atMs))) return false
            return admission.lifecycleCurrent(expectedLifecycleGeneration) &&
                actorIsCurrent() &&
                synchronized(frameStateLock) { latestSpeechReadyRiskInput === input }
        }
        if (!inputCurrent(nowMs)) return
        // The original receipt and both source deadlines still govern shared warning selection.
        val independentRisk = if (input.qualitativeMode) emptyList() else admission.freshUnknownFeedbackBatches(nowMs)
        if (completedBatch != null && independentRisk.none { current -> current.sharesCaptureWith(completedBatch) &&
                current.outputs.any { it.userFacing.messageLevel >= MessageLevel.CAUTION } }) return
        if (input.frame.guidance.outputs.none { it.userFacing.messageLevel >= MessageLevel.CAUTION } &&
            independentRisk.none { batch -> batch.outputs.any { it.userFacing.messageLevel >= MessageLevel.CAUTION } }) return
        if (!inputCurrent(nowMs)) return
        val delivery = TactileFrameFeedbackActuator { dispatch ->
            val action = dispatch.action
            fun actionCurrent(atMs: Long): Boolean {
                if (!inputCurrent(atMs)) return false
                if (completedBatch == null || action == null || !action.trackId.startsWith("unknown:")) return true
                return admission.freshUnknownFeedbackBatches(atMs).any { current ->
                    current.isFreshAt(atMs) && current.sharesCaptureWith(completedBatch) && current.outputs.any {
                        it.trackId == action.trackId && it.userFacing.messageLevel == action.level &&
                            it.userFacing.message == action.message
                    }
                }
            }
            if (!actionCurrent(nowMs) || action?.level?.let { it < MessageLevel.CAUTION } == true) {
                dispatch.action?.let { feedbackPolicy.rejectUndeliveredFeedback(it, dispatch.policyEvaluatedAtMs) }
            } else {
                val stillCurrent = { actionCurrent(input.nowElapsedRealtimeMs()) }
                val guarded = input.guardedFeedbackDelivery
                if (guarded != null) guarded(dispatch, stillCurrent)
                else if (completedBatch != null) emitTactileFrameFeedback(dispatch,
                    startIsCurrent = stillCurrent, producerIsCurrent = stillCurrent)
                else (input.feedbackActuatorOverride ?: TactileFrameFeedbackActuator {
                    frames.deliver(it)
                }).emit(dispatch)
            }
        }
        val receipt = input.sourceReceipt
        if (receipt != null) frames.dispatchConsumedTactileFrameFeedback(
            receipt = receipt,
            frame = input.frame,
            stale = input.stale,
            deviceGateAllowsAlerts = true,
            nowMs = nowMs,
            feedbackActuatorOverride = delivery,
            independentFreshOutputs = independentRisk,
            warningContext = input.warningContext,
        ) else frames.dispatchTactileFrameFeedback(
            frame = input.frame,
            stale = false,
            deviceGateAllowsAlerts = true,
            nowMs = nowMs,
            feedbackActuatorOverride = delivery,
            independentFreshOutputs = independentRisk,
            warningContext = input.warningContext,
        )
    }

    /** Retains only the latest input values; it owns no action, utterance, or camera buffer. */
    fun rememberSpeechReadyRiskInput(
        frame: TactileSnapshotFrameResult,
        stale: Boolean,
        qualitativeMode: Boolean,
        producerIsCurrent: () -> Boolean,
        currentGateAllowsAlerts: (Long) -> Boolean,
        feedbackActuatorOverride: TactileFrameFeedbackActuator? = null,
        warningContext: kr.co.hanium.dreamup.walksafe.navigation.WarningRegionContext? = null,
        guardedFeedbackDelivery: ((TactileFrameFeedbackDispatch, () -> Boolean) -> Unit)? = null,
        sourceReceipt: Receipt? = null,
        nowElapsedRealtimeMs: () -> Long = scheduler::nowMs,
    ) {
        val input = SpeechReadyRiskInput<Receipt>(
            frame = frame.copy(matchedEvidence = null, depthDetections = emptyList()),
            stale = stale,
            qualitativeMode = qualitativeMode,
            feedbackGeneration = admission.generation(),
            producerIsCurrent = producerIsCurrent,
            currentGateAllowsAlerts = currentGateAllowsAlerts,
            feedbackActuatorOverride = feedbackActuatorOverride,
            warningContext = warningContext,
            guardedFeedbackDelivery = guardedFeedbackDelivery,
            sourceReceipt = sourceReceipt,
            nowElapsedRealtimeMs = nowElapsedRealtimeMs,
        )
        synchronized(frameStateLock) { latestSpeechReadyRiskInput = input }
    }

    fun clearSpeechReadyRiskInput() {
        synchronized(frameStateLock) { latestSpeechReadyRiskInput = null }
    }

    fun cancelTerminalForTrackPrefix(prefix: String) {
        pendingFeedbackTerminalResolution?.takeIf { it.action.trackId.startsWith(prefix) }
            ?.let { cancelPendingFeedbackTerminalResolution() }
    }
    fun resetDeliveryState() { latestFeedbackDeliveryState = FeedbackDeliveryState() }
    fun latestDeviceGateAllowsAlerts(): Boolean = latestFeedbackDeliveryState.deviceGateAllowsAlerts
    fun clearRejectionFieldSession() { feedbackRejectionFieldSessionId = null }
    fun setRejectionFieldSession(sessionId: String?) { feedbackRejectionFieldSessionId = sessionId }
    fun rejectionFieldSessionId(): String? = feedbackRejectionFieldSessionId
    fun canSpeakNavigation(nowMs: Long) = feedbackPolicy.canSpeakNavigation(nowMs)
    fun cancelFeedbackForTrackPrefix(prefix: String) = feedbackPolicy.cancelFeedbackForTrackPrefix(prefix)
    fun discardUnstartedFeedbackForTrackPrefix(prefix: String) = feedbackPolicy.discardUnstartedFeedbackForTrackPrefix(prefix)
    fun cancelPendingFeedbackDeliveries() = feedbackPolicy.cancelPendingFeedbackDeliveries()
    fun resetForNewWalk() = feedbackPolicy.resetForNewWalk()
}

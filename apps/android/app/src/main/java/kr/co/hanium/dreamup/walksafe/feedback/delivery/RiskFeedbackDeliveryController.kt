package kr.co.hanium.dreamup.walksafe.feedback.delivery

import kr.co.hanium.dreamup.walksafe.feedback.NamedWarningProbe
import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.feedback.*
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.feedback.shouldSuppressFeedbackDuringVoiceRecognition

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
    private val publishMeasuredWarningTarget: ((SelectedMeasuredWarning, Long) -> Unit)? = null,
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
    )

    private data class PendingFeedbackTerminalResolution(
        val action: FeedbackAction,
        val policyEvaluatedAtMs: Long,
        val runnable: Runnable,
    )

    private data class PendingRiskReevaluation<Receipt>(
        val input: SpeechReadyRiskInput<Receipt>,
        val dispatch: TactileFrameFeedbackDispatch,
        val producerScope: FeedbackRejectionProducerScope?,
        val startIsCurrent: (() -> Boolean)?,
        val producerIsCurrent: () -> Boolean,
    )

    private var pendingRiskReevaluation: PendingRiskReevaluation<Receipt>? = null
    private var riskReevaluationTask: Runnable? = null

    private var latestSpeechReadyRiskInput: SpeechReadyRiskInput<Receipt>? = null

    @Volatile
    private var latestFeedbackDeliveryState = FeedbackDeliveryState()

    private var feedbackRejectionFieldSessionId: String? = null

    private var lastFeedbackRejectionProducerScope: FeedbackRejectionProducerScope? = null

    private var lastFeedbackRejectionLifecycleGeneration: Int? = null

    private var lastFeedbackRejectionReasons: Set<FeedbackOutputRejection> = emptySet()

    private var pendingFeedbackTerminalResolution: PendingFeedbackTerminalResolution? = null

    private fun logDeliveryRejection(dispatch: TactileFrameFeedbackDispatch, reason: String) {
        if (!ObstacleOutputDiagnostics.enabled) return
        val action = dispatch.action ?: return
        ObstacleOutputDiagnostics.record(dispatch.distanceOutputsByDeliveryKey[action.deliveryKey], "delivery", reason)
    }

    /** Receipt publication lane; unrelated/immediate feedback keeps the original entry. */
    fun emitConsumedTactileFrameFeedback(
        dispatch: TactileFrameFeedbackDispatch,
        producerScope: FeedbackRejectionProducerScope? = null,
        startIsCurrent: (() -> Boolean)? = null,
        producerIsCurrent: () -> Boolean,
    ) {
        val input = synchronized(frameStateLock) { latestSpeechReadyRiskInput }
        if (input?.sourceReceipt == null || input.producerIsCurrent !== producerIsCurrent) {
            logDeliveryRejection(dispatch, "RECEIPT_NOT_CURRENT")
            dispatch.action?.let { feedbackPolicy.rejectUndeliveredFeedback(it, dispatch.policyEvaluatedAtMs) }
            return
        }
        val turnPending = synchronized(frameStateLock) { riskReevaluationTask != null }
        if (!scheduler.isMainThread() || turnPending) {
            enqueueRiskReevaluation(PendingRiskReevaluation(input, dispatch, producerScope,
                startIsCurrent, producerIsCurrent))
        } else {
            emitTactileFrameFeedback(dispatch, producerScope, startIsCurrent, producerIsCurrent)
        }
    }

    fun emitTactileFrameFeedback(
        dispatch: TactileFrameFeedbackDispatch,
        producerScope: FeedbackRejectionProducerScope? = null,
        startIsCurrent: (() -> Boolean)? = null,
        producerIsCurrent: (() -> Boolean)? = null,
    ) {
        val feedbackGeneration = admission.generation()
        val activeRiskTrackIds = dispatch.activeRiskTrackIds
        val feedbackAction = dispatch.action
        val namedOwner = feedbackAction?.deliveryOwner
        val elapsedRealtimeMs = dispatch.policyEvaluatedAtMs
        scheduler.runOnUiThread {
            if (!admission.lifecycleCurrent(feedbackGeneration)) {
                logDeliveryRejection(dispatch, "LIFECYCLE_BLOCKED")
                namedOwner?.namedWarningProbe?.deliveryStage(namedOwner, NamedWarningProbe.LIFECYCLE_BLOCKED)
                feedbackAction?.let { action ->
                    feedbackPolicy.rejectUndeliveredFeedback(action, elapsedRealtimeMs)
                }
                return@runOnUiThread
            }
            if (producerIsCurrent?.invoke() == false) {
                logDeliveryRejection(dispatch, "PRODUCER_BLOCKED")
                namedOwner?.namedWarningProbe?.deliveryStage(namedOwner, NamedWarningProbe.PRODUCER_BLOCKED)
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
            publishMeasuredWarningTargets(dispatch, feedbackGeneration, startIsCurrent)
            feedbackAction?.let { emitFeedbackAction(it, elapsedRealtimeMs, startIsCurrent) }
        }
    }

    private fun publishMeasuredWarningTargets(
        dispatch: TactileFrameFeedbackDispatch,
        feedbackGeneration: Int,
        sourceIsCurrent: (() -> Boolean)?,
    ) {
        val publish = publishMeasuredWarningTarget ?: return
        if (dispatch.measuredWarningTargets.isEmpty() || !dispatch.deviceGateAllowsAlerts ||
            sourceIsCurrent?.invoke() == false || !admission.deviceGateAllowsAlerts()
        ) return
        val epoch = admission.runtimeEpochOrNull() ?: return
        val nowMs = scheduler.nowMs()
        if (!admission.evaluateSafety(nowMs).permitsDemoObstacleWarning(epoch) ||
            !admission.runtimeEpochCurrent(epoch) || !admission.lifecycleCurrent(feedbackGeneration)
        ) return
        for (target in dispatch.measuredWarningTargets) {
            if (nowMs in target.observedAtMs..target.validUntilMs) publish(target, nowMs)
        }
    }

    private fun rejectPendingRisk(pending: PendingRiskReevaluation<Receipt>) {
        pending.dispatch.action?.let {
            feedbackPolicy.rejectUndeliveredFeedback(it, pending.dispatch.policyEvaluatedAtMs)
        }
    }

    private fun enqueueRiskReevaluation(pending: PendingRiskReevaluation<Receipt>) {
        var post: Runnable? = null
        val discarded = synchronized(frameStateLock) {
            if (latestSpeechReadyRiskInput !== pending.input) pending else {
                val old = pendingRiskReevaluation
                pendingRiskReevaluation = pending
                if (riskReevaluationTask == null) {
                    val task = newRiskReevaluationTask()
                    riskReevaluationTask = task
                    post = task
                }
                old
            }
        }
        discarded?.let { logDeliveryRejection(it.dispatch, "REEVALUATION_SUPERSEDED") }
        discarded?.let(::rejectPendingRisk)
        post?.let(scheduler::postRiskReevaluation)
    }

    private fun newRiskReevaluationTask(): Runnable {
        lateinit var task: Runnable
        task = Runnable {
            val pending = synchronized(frameStateLock) {
                if (riskReevaluationTask !== task) return@Runnable
                pendingRiskReevaluation.also { pendingRiskReevaluation = null }
            }
            try {
                if (pending != null) consumeRiskReevaluation(pending)
            } finally {
                // Never loop in a main turn, even if a producer replenishes while consuming.
                val next = synchronized(frameStateLock) {
                    if (riskReevaluationTask !== task) null else {
                        riskReevaluationTask = null
                        if (pendingRiskReevaluation == null) null else newRiskReevaluationTask().also {
                            riskReevaluationTask = it
                        }
                    }
                }
                next?.let(scheduler::postRiskReevaluation)
            }
        }
        return task
    }

    private fun consumeRiskReevaluation(pending: PendingRiskReevaluation<Receipt>) {
        val input = pending.input
        fun current() = admission.lifecycleCurrent(input.feedbackGeneration) &&
            synchronized(frameStateLock) { latestSpeechReadyRiskInput === input } &&
            pending.producerIsCurrent() && pending.startIsCurrent?.invoke() != false &&
            synchronized(frameStateLock) { latestSpeechReadyRiskInput === input }
        if (!current()) {
            logDeliveryRejection(pending.dispatch, "REEVALUATION_NOT_CURRENT")
            rejectPendingRisk(pending)
            return
        }
        // The exact current receipt may carry no action because an older queued proposal held
        // a reservation. Release this proposal too, publish only its current gate/key facts,
        // then ask the real receipt coordinator/policy again at the UI clock. No old action is
        // promoted to a newer receipt and no capture deadline is extended.
        val info = pending.dispatch.action?.level?.let { it < MessageLevel.CAUTION } == true
        if (info) {
            emitTactileFrameFeedback(pending.dispatch, pending.producerScope,
                pending.startIsCurrent, pending.producerIsCurrent)
            return
        }
        rejectPendingRisk(pending)
        emitTactileFrameFeedback(pending.dispatch.copy(action = null), pending.producerScope,
            pending.startIsCurrent, pending.producerIsCurrent)
        if (!current()) return
        val actor = output.currentActor() ?: output.ensureActor()
        reevaluateRiskInputAfterSpeechReady(actor, input.feedbackGeneration, scheduler.nowMs()) { dispatch, current ->
            emitTactileFrameFeedback(dispatch.copy(measuredWarningTargets = emptyList()), pending.producerScope,
                { current() && pending.startIsCurrent?.invoke() != false }, pending.producerIsCurrent)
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
        startIsCurrent: (() -> Boolean)?,
    ) {
        val demoWarning = isDemoMeasuredWarning(action)
        val namedOwner = action.deliveryOwner
        val debugOutput = if (ObstacleOutputDiagnostics.enabled)
            latestFeedbackDeliveryState.distanceOutputsByDeliveryKey[action.deliveryKey] else null
        fun logRejection(reason: String) {
            if (debugOutput != null) ObstacleOutputDiagnostics.record(debugOutput, "delivery", reason)
        }
        val generation = admission.generation()
        if (!scheduler.isMainThread()) {
            scheduler.runOnUiThread {
                if (!admission.lifecycleCurrent(generation)) {
                    logRejection("LIFECYCLE_BLOCKED")
                    feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
                    return@runOnUiThread
                }
                emitFeedbackAction(action, policyEvaluatedAtMs, startIsCurrent)
            }
            return
        }
        val startRejection = when {
            !admission.lifecycleCurrent(generation) -> "LIFECYCLE_BLOCKED"
            startIsCurrent?.invoke() == false -> "START_RECEIPT_NOT_CURRENT"
            else -> feedbackStartRejection(action)
        }
        if (startRejection != null) {
            logRejection(startRejection)
            namedOwner?.namedWarningProbe?.deliveryStage(namedOwner, NamedWarningProbe.START_BLOCKED)
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        // A nonurgent caution waits for a fresh observation after the current sentence. Do not
        // claim it or confirm vibration-only delivery, which would consume its speech retry.
        if (action.level == MessageLevel.CAUTION && output.currentActor()?.isAppSpeechActive() == true) {
            logRejection("CAUTION_DEFERRED_WHILE_SPEAKING")
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        // Re-evaluate a fresh frame after the turn; do not consume this speech reservation.
        if (demoWarning && action.level == MessageLevel.WARNING && output.currentActor()?.isMappedTurnPending() == true) {
            logRejection("ORDINARY_WARNING_DEFERRED_DURING_MAPPED_TURN")
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        // A rejected replacement proposal must leave the accepted old waveform's timer intact.
        if (action.replacesDeliveryOwner == null) cancelPendingFeedbackTerminalResolution()
        if (!feedbackPolicy.claimFeedbackDelivery(action, policyEvaluatedAtMs, scheduler.nowMs())) {
            logRejection("DELIVERY_CLAIM_REJECTED")
            return
        }
        if (!feedbackPolicy.hasClaimedFeedbackDelivery(action)) {
            logRejection("DELIVERY_OWNERSHIP_LOST")
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        namedOwner?.namedWarningProbe?.deliveryStage(namedOwner, NamedWarningProbe.CLAIMED)
        val expectedWalkEpoch = admission.runtimeEpochOrNull()
        var cancelled = false
        val completionCurrent: () -> Boolean = {
            !cancelled && expectedWalkEpoch != null &&
                admission.lifecycleCurrent(generation) &&
                admission.runtimeEpochOrNull() == expectedWalkEpoch &&
                feedbackPolicy.hasClaimedFeedbackDelivery(action).also { claimed ->
                    if (!claimed) logRejection("DELIVERY_OWNERSHIP_LOST")
                }
        }
        var demoSpeechSubmitted = false
        val submittedScreenSource = latestFeedbackDeliveryState.distanceOutputsByDeliveryKey[action.deliveryKey]
        fun outputRejection(): String? = when {
            !completionCurrent() -> "DELIVERY_OWNERSHIP_LOST"
            !demoSpeechSubmitted && startIsCurrent?.invoke() == false -> "START_RECEIPT_NOT_CURRENT"
            action.level == MessageLevel.INFO && output.guidanceVoiceInputActive() -> "VOICE_INPUT_ACTIVE"
            else -> feedbackStartRejection(action, useSubmittedCapture = demoSpeechSubmitted,
                submittedScreenSource = submittedScreenSource)
        }
        val outputCurrent: () -> Boolean = { outputRejection() == null }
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
        outputRejection()?.let { reason ->
            logRejection(reason)
            cancelDelivery()
            return
        }
        val isRisk = action.level != MessageLevel.INFO
        if (isRisk) output.cancelGatewaySpeechInteraction("risk_feedback")
        if (isRisk && output.recognitionActive()) output.cancelVoiceCommandRecognition()
        val recognitionSuppressesOutput = shouldSuppressFeedbackDuringVoiceRecognition(output.guidanceVoiceInputActive(), isRisk)
        val afterVoiceRejection = if (recognitionSuppressesOutput) "VOICE_RECOGNITION_SUPPRESSED" else outputRejection()
        if (afterVoiceRejection != null) {
            logRejection(afterVoiceRejection)
            cancelDelivery()
            return
        }
        val actuator = output.ensureActor()
        if (isRisk) {
            val feedbackStartedAtMs = scheduler.nowMs()
            var vibrationAccepted = false
            var validatedSpeechStart = false
            val dispatch = actuator.emit(
                action = action,
                isStillValidAtStart = {
                    val current = outputRejection()
                    val allowed = current == null &&
                        (validatedSpeechStart || feedbackPolicy.obstacleSpeechAllowed(scheduler.nowMs()))
                    if (!allowed) logRejection(current ?: OBSTACLE_SPEECH_COOLDOWN_REASON)
                    if (allowed && actuator.validatingStartedSpeech) validatedSpeechStart = true
                    allowed
                },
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
                            logRejection("SPEECH_FAILED_WITHOUT_VIBRATION")
                            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
                        }
                    }
                },
                onSpeechCancelled = cancelDelivery,
                distanceAfterWarning = {
                    if (feedbackPolicy.proximityOnly && action.message == kr.co.hanium.dreamup.walksafe.feedback.PROXIMITY_WARNING_MESSAGE)
                        return@emit null
                    val source = latestFeedbackDeliveryState.distanceOutputsByDeliveryKey[action.deliveryKey]
                    val refreshed = source?.sourceValidUntilElapsedRealtimeMs?.let { action.copy(validUntilMs = it) }
                    val detailCurrent = {
                        !cancelled && expectedWalkEpoch != null &&
                            admission.lifecycleCurrent(generation) &&
                            admission.runtimeEpochOrNull() == expectedWalkEpoch &&
                            startIsCurrent?.invoke() != false && refreshed != null && isFeedbackActionStillDeliverable(refreshed)
                    }
                    val text = source?.distanceBriefingFor(action, scheduler.nowMs())
                    if (!detailCurrent() || source == null || text == null) null
                    else ObstacleDistanceSpeech(text, source.toFeedbackCandidate()!!.validUntilMs) {
                        detailCurrent() &&
                            latestFeedbackDeliveryState.distanceOutputsByDeliveryKey[action.deliveryKey] === source &&
                            source.distanceBriefingFor(action, scheduler.nowMs()) != null
                    }
                },
            )
            // Receipt identity binds submission, not playback of an already queued generic warning.
            // Its original deadline and live session/camera/safety checks still fence native START.
            demoSpeechSubmitted = demoWarning && dispatch.speech == NavigationSpeechDispatchResult.ACCEPTED
            vibrationAccepted = dispatch.vibrationAccepted
            if (vibrationAccepted) namedOwner?.namedWarningProbe?.deliveryStage(namedOwner, NamedWarningProbe.VIBRATION_ACCEPTED)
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
                    logRejection("OUTPUT_NOT_ACCEPTED")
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
            if (speech != NavigationSpeechDispatchResult.ACCEPTED) {
                logRejection("OUTPUT_NOT_ACCEPTED")
                cancelDelivery()
            }
        }
    }

    private fun isFeedbackActionStillDeliverable(action: FeedbackAction): Boolean = feedbackStartRejection(action) == null

    private fun isDemoMeasuredWarning(action: FeedbackAction): Boolean =
        feedbackPolicy.proximityOnly && action.message == PROXIMITY_WARNING_MESSAGE &&
            action.reason == "fresh_metric_depth_alert"

    private fun feedbackStartRejection(action: FeedbackAction, useSubmittedCapture: Boolean = false,
        submittedScreenSource: TrackedObjectDepth? = null): String? {
        val current = latestFeedbackDeliveryState
        val nowMs = scheduler.nowMs()
        if (isDemoMeasuredWarning(action)) {
            val source = if (useSubmittedCapture) submittedScreenSource else current.distanceOutputsByDeliveryKey[action.deliveryKey]
            if (source == null || !admission.screenCenterAllows(source)) return "OUTSIDE_SCREEN_CENTER_BAND"
        }
        val requiresRuntimeSafetyPermission = action.reason == "fresh_metric_depth_alert" ||
            action.reason == "fresh_metric_path_guidance" ||
            action.reason == "fresh_qualitative_depth_caution"
        if (requiresRuntimeSafetyPermission) {
            val epoch = admission.runtimeEpochOrNull() ?: return "WALK_EPOCH_MISSING"
            val decision = admission.evaluateSafety(nowMs)
            if (!admission.runtimeEpochCurrent(epoch) || decision.epoch != epoch) return "WALK_EPOCH_RETIRED"
            if (if (isDemoMeasuredWarning(action)) !decision.permitsDemoObstacleWarning(epoch) else !decision.safetyOutputsAllowed)
                return "SAFETY_${decision.disposition.name}"
        }
        if (!useSubmittedCapture && action.trackId.startsWith("unknown:") && admission.freshUnknownFeedbackBatches(nowMs).none { batch ->
                batch.outputs.any { output ->
                    val currentOutput = if (feedbackPolicy.proximityOnly) output.proximityFeedbackOutput(nowMs) else output
                    currentOutput?.trackId == action.trackId && currentOutput.userFacing.message == action.message &&
                        currentOutput.userFacing.messageLevel == action.level
                }
            }
        ) return "FASTSAM_BATCH_NOT_CURRENT"
        val currentDeliveryGateAllowsAlerts = if (action.reason == "fresh_qualitative_depth_caution") {
            admission.qualitativeAllowsWork(nowMs)
        } else {
            admission.deviceGateAllowsAlerts()
        }
        return when {
            nowMs > action.validUntilMs -> "CAPTURE_EXPIRED"
            !useSubmittedCapture && action.deliveryKey !in current.activeFeedbackDeliveryKeys -> "DELIVERY_KEY_NOT_CURRENT"
            !current.deviceGateAllowsAlerts -> "FRAME_DEVICE_GATE_BLOCKED"
            current.observedAtMs > nowMs -> "FRAME_CLOCK_INVALID"
            !currentDeliveryGateAllowsAlerts -> "LIVE_CAMERA_BLOCKED"
            else -> null
        }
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
    ) = reevaluateRiskInputAfterSpeechReady(expectedActuator, expectedLifecycleGeneration, nowMs, null)

    private fun reevaluateRiskInputAfterSpeechReady(
        expectedActuator: AndroidFeedbackActuator,
        expectedLifecycleGeneration: Int,
        nowMs: Long,
        deliveryOverride: ((TactileFrameFeedbackDispatch, () -> Boolean) -> Unit)?,
    ) {
        val input = synchronized(frameStateLock) { latestSpeechReadyRiskInput } ?: return
        fun inputCurrent(atMs: Long): Boolean {
            if (input.feedbackGeneration != expectedLifecycleGeneration ||
                !admission.lifecycleCurrent(expectedLifecycleGeneration) ||
                output.currentActor() !== expectedActuator || input.stale ||
                synchronized(frameStateLock) { latestSpeechReadyRiskInput !== input }) return false
            // Source and capability checks can take other locks; the slot lock protects only identity.
            if (!input.producerIsCurrent() || !input.currentGateAllowsAlerts(atMs)) return false
            return admission.lifecycleCurrent(expectedLifecycleGeneration) &&
                output.currentActor() === expectedActuator &&
                synchronized(frameStateLock) { latestSpeechReadyRiskInput === input }
        }
        if (!inputCurrent(nowMs)) return
        // Keep the complete original capture for warning-region continuity. Only risk actions
        // may leave this READY evaluation; INFO/AWARE are never replayed as deferred speech.
        val independentRisk = if (input.qualitativeMode) emptyList() else admission.freshUnknownFeedbackBatches(nowMs)
        fun needsRisk(output: TrackedObjectDepth): Boolean {
            val candidate = if (feedbackPolicy.proximityOnly) output.proximityFeedbackOutput(nowMs) else output
            return candidate?.userFacing?.messageLevel?.let { it >= MessageLevel.CAUTION } == true
        }
        if (input.frame.guidance.outputs.none(::needsRisk) &&
            independentRisk.none { batch -> batch.outputs.any(::needsRisk) }) return
        if (!inputCurrent(nowMs)) return
        val delivery = TactileFrameFeedbackActuator { dispatch ->
            if (!inputCurrent(nowMs) || dispatch.action?.level?.let { it < MessageLevel.CAUTION } == true) {
                logDeliveryRejection(dispatch, "READY_REEVALUATION_NOT_DELIVERABLE")
                dispatch.action?.let { feedbackPolicy.rejectUndeliveredFeedback(it, dispatch.policyEvaluatedAtMs) }
            } else {
                val stillCurrent = { inputCurrent(input.nowElapsedRealtimeMs()) }
                val guarded = deliveryOverride ?: input.guardedFeedbackDelivery
                if (guarded != null) guarded(dispatch, stillCurrent)
                else (input.feedbackActuatorOverride ?: TactileFrameFeedbackActuator {
                    frames.deliver(it)
                }).emit(dispatch)
            }
        }
        val receipt = input.sourceReceipt
        if (receipt != null) frames.dispatchConsumedTactileFrameFeedback(
            receipt = receipt,
            frame = input.frame,
            stale = false,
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
        synchronized(frameStateLock) {
            if (!qualitativeMode && sourceReceipt != null) {
                val proof = frame.namedReceipt
                input.frame.namedReceipt = proof?.capture?.origin?.probe?.readyCopy(proof, sourceReceipt)
            }
            latestSpeechReadyRiskInput = input
        }
    }

    fun clearSpeechReadyRiskInput() {
        val (pending, task) = synchronized(frameStateLock) {
            latestSpeechReadyRiskInput = null
            val old = pendingRiskReevaluation to riskReevaluationTask
            pendingRiskReevaluation = null
            riskReevaluationTask = null
            old
        }
        pending?.let { logDeliveryRejection(it.dispatch, "READY_INPUT_CLEARED") }
        pending?.let(::rejectPendingRisk)
        task?.let(scheduler::removeRiskReevaluation)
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

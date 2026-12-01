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
    private val publishMeasuredWarningTarget: ((SelectedMeasuredWarning, Long) -> Unit)? = null,
    private val warningTrace: ((String) -> Unit)? = null,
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
        val independentGate: (() -> Boolean)? = null,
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
        val carriedReservationAtMs: Long? = null,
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

    // Use fixed model/reason keys, not an ever-growing table of camera track IDs.
    private val lastSelectionTraceAtMs = HashMap<Pair<SelectedMeasuredWarning.Model, String>, Long>()

    private fun traceWarningSelection(dispatch: TactileFrameFeedbackDispatch) {
        val sink = warningTrace ?: return
        for ((target, reason) in dispatch.warningSelectionTrace) {
            if (reason != "SELECTED") {
                val key = target.model to reason
                val now = dispatch.policyEvaluatedAtMs
                if (lastSelectionTraceAtMs[key]?.let { now >= it && now - it < 500L } == true) continue
                lastSelectionTraceAtMs[key] = now
            }
            sink("model=${target.model.label} frame=${target.frameId} track=${target.trackId} stage=selection reason=$reason")
        }
    }

    /** Receipt publication lane; unrelated/immediate feedback keeps the original entry. */
    fun emitConsumedTactileFrameFeedback(
        dispatch: TactileFrameFeedbackDispatch,
        producerScope: FeedbackRejectionProducerScope? = null,
        startIsCurrent: (() -> Boolean)? = null,
        producerIsCurrent: () -> Boolean,
        warningPanelIsCurrent: (() -> Boolean)? = null,
    ) {
        val input = synchronized(frameStateLock) { latestSpeechReadyRiskInput }
        if (input?.sourceReceipt == null || input.producerIsCurrent !== producerIsCurrent) {
            dispatch.action?.let { feedbackPolicy.rejectUndeliveredFeedback(it, dispatch.policyEvaluatedAtMs) }
            return
        }
        // This receipt qualifies the original measurement now. The main-thread speech slot
        // may coalesce it away, but a newer camera frame cannot withdraw a visual admission.
        queueMeasuredWarningTargets(dispatch.measuredWarningTargets, input.feedbackGeneration, producerScope,
            startIsCurrent, warningPanelIsCurrent)
        val turnPending = synchronized(frameStateLock) { riskReevaluationTask != null }
        if (!scheduler.isMainThread() || turnPending) {
            enqueueRiskReevaluation(PendingRiskReevaluation(input, dispatch, producerScope,
                startIsCurrent, producerIsCurrent))
        } else {
            emitTactileFrameFeedback(dispatch, producerScope, startIsCurrent, producerIsCurrent, presentWarnings = false)
        }
    }

    fun emitTactileFrameFeedback(
        dispatch: TactileFrameFeedbackDispatch,
        producerScope: FeedbackRejectionProducerScope? = null,
        startIsCurrent: (() -> Boolean)? = null,
        producerIsCurrent: (() -> Boolean)? = null,
        presentWarnings: Boolean = true,
    ) {
        val feedbackGeneration = admission.generation()
        if (presentWarnings) queueMeasuredWarningTargets(dispatch.measuredWarningTargets, feedbackGeneration,
            producerScope, startIsCurrent)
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
            traceWarningSelection(dispatch)
            feedbackAction?.let { emitFeedbackAction(it, elapsedRealtimeMs, startIsCurrent, measuredCapture) }
        }
    }

    private fun queueMeasuredWarningTargets(
        targets: List<SelectedMeasuredWarning>,
        feedbackGeneration: Int,
        scope: FeedbackRejectionProducerScope?,
        sourceIsCurrent: (() -> Boolean)?,
        warningPanelIsCurrent: (() -> Boolean)? = null,
    ) {
        val publish = publishMeasuredWarningTarget ?: return
        if (targets.isEmpty() || scope == null || sourceIsCurrent?.invoke() != true) return
        scheduler.runOnUiThread {
            if (warningPanelIsCurrent?.invoke() == false ||
                !synchronized(phoneMountingObservationLock) { admission.phoneMountingOutputsAllowed() }) return@runOnUiThread
            val nowMs = scheduler.nowMs()
            if (!admission.measuredWarningDisplayScopeCurrent(scope, nowMs) ||
                !admission.evaluateSafety(nowMs).allowsInformationalOutput(scope.epoch) ||
                admission.runtimeEpochOrNull() != scope.epoch || !admission.runtimeEpochCurrent(scope.epoch) ||
                !admission.lifecycleCurrent(feedbackGeneration)) return@runOnUiThread
            for (target in targets) {
                if (nowMs !in target.observedAtMs..target.validUntilMs ||
                    (target.model == SelectedMeasuredWarning.Model.FASTSAM &&
                        !admission.unknownFeedbackTrackIsCurrent(target.trackId))) continue
                publish(target, nowMs)
            }
        }
    }

    private fun rejectPendingRisk(pending: PendingRiskReevaluation<Receipt>) {
        pending.dispatch.action?.let {
            feedbackPolicy.rejectUndeliveredFeedback(it, pending.carriedReservationAtMs ?: pending.dispatch.policyEvaluatedAtMs)
        }
    }

    private fun enqueueRiskReevaluation(pending: PendingRiskReevaluation<Receipt>) {
        var post: Runnable? = null
        val discarded = synchronized(frameStateLock) {
            if (latestSpeechReadyRiskInput !== pending.input) pending else {
                val old = pendingRiskReevaluation
                val carried = old?.dispatch?.action?.takeIf { action ->
                    pending.dispatch.action == null && action.isMeasuredProximityWarning() &&
                        old.input.feedbackGeneration == pending.input.feedbackGeneration &&
                        pending.dispatch.deviceGateAllowsAlerts &&
                        pending.producerScope?.let { old.producerScope?.sameRuntimeProducer(it) } == true &&
                        pending.dispatch.policyEvaluatedAtMs <= action.validUntilMs &&
                        action.deliveryKey in pending.dispatch.activeFeedbackDeliveryKeys &&
                        old.dispatch.distanceOutputsByDeliveryKey[action.deliveryKey]?.let { captured ->
                            pending.dispatch.distanceOutputsByDeliveryKey[action.deliveryKey]
                                ?.isSameWarningMeasurement(captured) == true
                        } == true
                }
                // Transfer the reservation, not the receipt or the measurement's deadline.
                pendingRiskReevaluation = if (carried == null) pending else
                    pending.copy(dispatch = pending.dispatch.copy(action = carried),
                        carriedReservationAtMs = old?.carriedReservationAtMs ?: requireNotNull(old).dispatch.policyEvaluatedAtMs)
                if (riskReevaluationTask == null) {
                    val task = newRiskReevaluationTask()
                    riskReevaluationTask = task
                    post = task
                }
                old.takeIf { carried == null }
            }
        }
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

    private fun queuedFrameAllowsMeasurement(
        action: FeedbackAction,
        scope: FeedbackRejectionProducerScope,
        source: TrackedObjectDepth,
    ): Boolean = synchronized(frameStateLock) {
        val queued = pendingRiskReevaluation ?: return@synchronized true
        queued.dispatch.deviceGateAllowsAlerts &&
            queued.producerScope?.sameRuntimeProducer(scope) == true &&
            queued.dispatch.distanceOutputsByDeliveryKey[action.deliveryKey]
                ?.isSameWarningMeasurement(source) == true
    }

    private fun consumeRiskReevaluation(pending: PendingRiskReevaluation<Receipt>) {
        val input = pending.input
        fun current() = admission.lifecycleCurrent(input.feedbackGeneration) &&
            synchronized(frameStateLock) { latestSpeechReadyRiskInput === input } &&
            pending.producerIsCurrent() && pending.startIsCurrent?.invoke() != false &&
            synchronized(frameStateLock) { latestSpeechReadyRiskInput === input }
        val scope = pending.producerScope
        val action = pending.dispatch.action
        if (!current()) {
            rejectPendingRisk(pending)
            return
        }
        val reservedAt = pending.carriedReservationAtMs
        if (reservedAt != null && scope != null && action?.isMeasuredProximityWarning() == true) {
            val source = pending.dispatch.distanceOutputsByDeliveryKey[action.deliveryKey]
            if (source != null) {
                // Native START can outlive a render receipt, but not this exact measurement,
                // runtime scope, or a newer queued frame withdrawing its eligibility.
                fun captureCurrent(): Boolean =
                    admission.lifecycleCurrent(input.feedbackGeneration) &&
                        admission.measuredCaptureScopeCurrent(scope) &&
                        source.measuredProximityRejection(scheduler.nowMs()) == null &&
                        queuedFrameAllowsMeasurement(action, scope, source)
                val trace = pending.dispatch.warningSelectionTrace.map { entry ->
                    if (entry.target.trackId == action.trackId && entry.target.frameId == source.frameId)
                        entry.copy(reason = "SELECTED") else entry
                }
                emitTactileFrameFeedback(pending.dispatch.copy(policyEvaluatedAtMs = reservedAt, warningSelectionTrace = trace),
                    scope, ::captureCurrent, pending.producerIsCurrent, presentWarnings = false)
                return
            }
        }
        // The exact current receipt may carry no action because an older queued proposal held
        // a reservation. Release this proposal too, publish only its current gate/key facts,
        // then ask the real receipt coordinator/policy again at the UI clock. No old action is
        // promoted to a newer receipt and no capture deadline is extended.
        val info = pending.dispatch.action?.level?.let { it < MessageLevel.CAUTION } == true
        if (info) {
            emitTactileFrameFeedback(pending.dispatch, pending.producerScope,
                pending.startIsCurrent, pending.producerIsCurrent, presentWarnings = false)
            return
        }
        rejectPendingRisk(pending)
        emitTactileFrameFeedback(pending.dispatch.copy(action = null, warningSelectionTrace = emptyList()), pending.producerScope,
            pending.startIsCurrent, pending.producerIsCurrent, presentWarnings = false)
        if (!current()) return
        reevaluateRisk(null, input.feedbackGeneration, scheduler.nowMs(), null, null) { dispatch, current ->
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
        val earlyWarning = action.isEarlyMeasuredYoloWarning()
        val trace = if (measuredWarning && warningTrace != null) {
            val model = if (action.trackId.startsWith("unknown:")) SelectedMeasuredWarning.Model.FASTSAM
                else SelectedMeasuredWarning.Model.YOLO
            val frame = submittedCapture?.source?.frameId
                ?: latestFeedbackDeliveryState.distanceOutputsByDeliveryKey[action.deliveryKey]?.frameId
            val prefix = "model=${model.label} frame=${frame ?: "unknown"} track=${action.trackId}" +
                if (earlyWarning) " tier=early" else ""
            val reporter: (String, String) -> Unit = { stage, reason ->
                warningTrace.invoke("$prefix stage=$stage reason=$reason")
            }
            reporter
        } else null
        val traceAdmission = trace?.let { reporter -> { reason: String -> reporter("delivery_gate", reason) } }
        val obstacleSpeech = action.deliveryOwner?.usesObstacleSpeechSlot == true || measuredWarning
        val entryBlock = when {
            !admission.lifecycleCurrent(generation) -> "LIFECYCLE_RETIRED"
            startIsCurrent?.invoke() == false -> "SOURCE_RECEIPT_RETIRED"
            measuredWarning && action.deliveryOwner == null -> "NO_DELIVERY_OWNER"
            else -> null
        }
        if (entryBlock != null || !isFeedbackActionStillDeliverable(action, submittedCapture, traceBlock = traceAdmission)) {
            if (entryBlock != null) traceAdmission?.invoke(entryBlock)
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        // A nonurgent caution waits for a fresh observation after the current sentence. Do not
        // claim it or confirm vibration-only delivery, which would consume its speech retry.
        if (action.level == MessageLevel.CAUTION && output.currentActor()?.isAppSpeechActive() == true) {
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        if (obstacleSpeech && output.currentActor()?.isMappedTurnPending() == true) {
            traceAdmission?.invoke("MAPPED_TURN_PENDING")
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        // A rejected replacement proposal must leave the accepted old waveform's timer intact.
        if (action.replacesDeliveryOwner == null) cancelPendingFeedbackTerminalResolution()
        if (!feedbackPolicy.claimFeedbackDelivery(action, policyEvaluatedAtMs, scheduler.nowMs())) {
            traceAdmission?.invoke("DELIVERY_CLAIM_REJECTED")
            return
        }
        if (!feedbackPolicy.hasClaimedFeedbackDelivery(action)) {
            traceAdmission?.invoke("DELIVERY_CLAIM_RETIRED")
            feedbackPolicy.rejectUndeliveredFeedback(action, policyEvaluatedAtMs)
            return
        }
        val independentScope = submittedCapture?.takeIf { it.independentGate != null }?.scope
        val expectedWalkEpoch = admission.runtimeEpochOrNull()
        var measuredSpeechAccepted = false
        var earlySpeechStarted = false
        var obstacleActor: AndroidFeedbackActuator? = null
        var cancelled = false
        val completionCurrent: () -> Boolean = {
            !cancelled && expectedWalkEpoch != null &&
                admission.lifecycleCurrent(generation) &&
                admission.runtimeEpochOrNull() == expectedWalkEpoch &&
                feedbackPolicy.hasClaimedFeedbackDelivery(action)
        }
        val outputCurrent: () -> Boolean = {
            when {
                !completionCurrent() -> { traceAdmission?.invoke("DELIVERY_OWNER_RETIRED"); false }
                // The exact capture, not the renderer's receipt, owns a claimed measured warning.
                submittedCapture == null && startIsCurrent?.invoke() == false -> {
                    traceAdmission?.invoke("SOURCE_RECEIPT_RETIRED"); false
                }
                !isFeedbackActionStillDeliverable(action, submittedCapture,
                    measuredSpeechAccepted && !earlyWarning, traceAdmission) -> false
                action.level == MessageLevel.INFO && output.guidanceVoiceInputActive() -> false
                earlyWarning && (output.guidanceVoiceInputActive() || output.recognitionActive()) -> false
                obstacleSpeech && obstacleActor != null && output.currentActor() !== obstacleActor -> {
                    traceAdmission?.invoke("OUTPUT_ACTOR_REPLACED"); false
                }
                obstacleSpeech && !earlySpeechStarted &&
                    !feedbackPolicy.obstacleSpeechAllowed(scheduler.nowMs(), earlyYolo = earlyWarning) -> {
                    traceAdmission?.invoke("OBSTACLE_COOLDOWN"); false
                }
                else -> true
            }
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
        val preemptsInteraction = isRisk && !earlyWarning
        if (preemptsInteraction) output.cancelGatewaySpeechInteraction("risk_feedback")
        if (preemptsInteraction && output.recognitionActive()) output.cancelVoiceCommandRecognition()
        if (shouldSuppressFeedbackDuringVoiceRecognition(output.guidanceVoiceInputActive(), preemptsInteraction) || !outputCurrent()) {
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
                // The renderer's receipt authorizes submission, not the rest of the original
                // warning's lifetime. Adopt the accepted capture before the companion vibration.
                onSpeechAccepted = { measuredSpeechAccepted = measuredWarning },
                onEarlyYoloWarningStarted = if (earlyWarning) {
                    {
                        earlySpeechStarted = true
                        feedbackPolicy.noteEarlyYoloWarningOutput(scheduler.nowMs())
                    }
                } else null,
                onSpeechCompleted = {
                    trace?.invoke("tts_callback", "COMPLETED")
                    scheduler.runOnUiThread {
                        if (completionCurrent()) {
                            confirmFeedbackDelivery(action, policyEvaluatedAtMs, outputCompleted = true,
                                independentScope = independentScope)
                        } else {
                            cancelDelivery()
                        }
                    }
                },
                onSpeechFailed = {
                    trace?.invoke("tts_callback", "FAILED")
                    scheduler.runOnUiThread {
                        if (!completionCurrent()) {
                            cancelDelivery()
                        } else if (vibrationAccepted) {
                            if (earlyWarning && !earlySpeechStarted) feedbackPolicy.noteEarlyYoloWarningOutput(scheduler.nowMs())
                            scheduleFeedbackTerminalResolution(
                                action = action,
                                policyEvaluatedAtMs = policyEvaluatedAtMs,
                                generation = generation,
                                independentScope = independentScope,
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
                onSpeechCancelled = {
                    trace?.invoke("tts_callback", "CANCELLED")
                    cancelDelivery()
                },
                distanceAfterWarning = distance@{
                    // The supplemental alert does not claim a surface distance. A structured
                    // hazard can retain its fresh, independently validated distance continuation.
                    if (measuredWarning) return@distance null
                    val source = latestFeedbackDeliveryState.distanceOutputsByDeliveryKey[action.deliveryKey] ?: return@distance null
                    val refreshed = action.copy(validUntilMs = source.sourceValidUntilElapsedRealtimeMs ?: return@distance null)
                    val text = source.distanceBriefingFor(action, scheduler.nowMs()) ?: return@distance null
                    fun detailCurrent(): Boolean {
                        if (cancelled || expectedWalkEpoch == null ||
                            !admission.lifecycleCurrent(generation) || admission.runtimeEpochOrNull() != expectedWalkEpoch) return false
                        if (obstacleSpeech && (actuator.isMappedTurnPending() || output.guidanceVoiceInputActive())) return false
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
                outputTrace = trace,
            )
            vibrationAccepted = dispatch.vibrationAccepted
            trace?.invoke("tts_submission", dispatch.speech.name)
            if (dispatch.speech != NavigationSpeechDispatchResult.ACCEPTED && !cancelled) {
                if (vibrationAccepted) {
                    if (earlyWarning) feedbackPolicy.noteEarlyYoloWarningOutput(scheduler.nowMs())
                    scheduleFeedbackTerminalResolution(
                        action = action,
                        policyEvaluatedAtMs = policyEvaluatedAtMs,
                        generation = generation,
                        independentScope = independentScope,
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
        traceBlock: ((String) -> Unit)? = null,
    ): Boolean {
        fun blocked(reason: String): Boolean {
            traceBlock?.invoke(reason)
            return false
        }
        val current = latestFeedbackDeliveryState
        val nowMs = scheduler.nowMs()
        val measuredWarning = action.isMeasuredProximityWarning()
        val requiresRuntimeSafetyPermission = measuredWarning || action.reason == MEASURED_PROXIMITY_WARNING_REASON ||
            action.reason == "fresh_metric_path_guidance" ||
            action.reason == "fresh_qualitative_depth_caution"
        if (requiresRuntimeSafetyPermission) {
            val epoch = admission.runtimeEpochOrNull() ?: return blocked("NO_RUNTIME_EPOCH")
            val decision = admission.evaluateSafety(nowMs)
            val safetyAllowed = if (measuredWarning) decision.permitsMeasuredProximityWarning(epoch)
            else decision.epoch == epoch && decision.safetyOutputsAllowed
            if (!admission.runtimeEpochCurrent(epoch)) return blocked("RUNTIME_EPOCH_RETIRED")
            if (!safetyAllowed) return blocked(decision.disposition.name)
        }
        if (feedbackPolicy.proximityOnly && !measuredWarning && action.level >= MessageLevel.CAUTION) {
            val source = current.distanceOutputsByDeliveryKey[action.deliveryKey] ?: return false
            if (!source.checkedObstacleFeedbackAllowed(nowMs)) return false
            if (action.deliveryOwner?.usesObstacleSpeechSlot == true && source.source.metric &&
                !admission.screenCenterAllows(source)) return false
        }
        if (measuredWarning) {
            val capture = measuredCapture ?: return blocked("NO_MEASUREMENT_CAPTURE")
            val source = capture.source
            if (!feedbackPolicy.proximityOnly || !source.isMeasuredProximityWarning() ||
                source.trackId != action.trackId) return blocked("MEASUREMENT_NOT_WARNING")
            if (action.isEarlyMeasuredYoloWarning() != source.hasEarlyYoloCorridorEvidence())
                return blocked("MEASUREMENT_TIER_MISMATCH")
            source.measuredProximityRejection(nowMs)?.let { return blocked(it.name) }
            if (!admission.screenCenterAllows(source)) return blocked("OUTSIDE_CENTER")
            if (!admission.runtimeEpochCurrent(capture.scope.epoch) ||
                admission.runtimeEpochOrNull() != capture.scope.epoch) return blocked("MEASUREMENT_EPOCH_RETIRED")
            if (!admission.measuredCaptureScopeCurrent(capture.scope)) return blocked("MEASUREMENT_SCOPE_BLOCKED")
            val independentGate = capture.independentGate
            if (independentGate == null) {
                if (current.producerScope?.sameRuntimeProducer(capture.scope) == false) return blocked("MEASUREMENT_SCOPE_BLOCKED")
                if (!measuredSpeechAccepted && current.distanceOutputsByDeliveryKey[action.deliveryKey]
                        ?.isSameWarningMeasurement(source) != true) return blocked("MEASUREMENT_REPLACED")
                if (!measuredSpeechAccepted && !queuedFrameAllowsMeasurement(action, capture.scope, source))
                    return blocked("QUEUED_MEASUREMENT_WITHDRAWN")
            } else if (!independentGate()) {
                return blocked("FASTSAM_CAPTURE_GATE_BLOCKED")
            }
            if (action.trackId.startsWith("unknown:")) {
                val originalBatch = capture.independentBatch ?: return blocked("NO_FASTSAM_BATCH")
                if (!admission.unknownFeedbackTrackIsCurrent(action.trackId)) return blocked("FASTSAM_TRACK_RETIRED")
                if ((!measuredSpeechAccepted || independentGate != null) && admission.freshUnknownFeedbackBatches(nowMs).none { batch ->
                        batch.sourceEpoch == capture.scope.epoch && batch.isFreshAt(nowMs) &&
                            batch.sharesCaptureWith(originalBatch) && batch.outputs.any { output ->
                                output.frameId == source.frameId && output.timestampMs == source.timestampMs &&
                                    output.sourceObservedAtElapsedRealtimeMs == source.sourceObservedAtElapsedRealtimeMs &&
                                    output.trackId == source.trackId && output.source == source.source &&
                                    output.riskDistanceM == source.riskDistanceM && output.isMeasuredProximityWarning()
                            }
                    }) return blocked("FASTSAM_BATCH_RETIRED")
            }
            // This lane has no render receipt after selection. Its exact lease and live gate
            // above are authoritative; the unrelated renderer's state cannot withdraw it.
            if (independentGate != null) return nowMs <= action.validUntilMs || blocked("ACTION_EXPIRED")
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
        return when {
            nowMs > action.validUntilMs -> blocked("ACTION_EXPIRED")
            !measuredSpeechAccepted && action.deliveryKey !in current.activeFeedbackDeliveryKeys -> blocked("ACTION_NOT_ACTIVE")
            !current.deviceGateAllowsAlerts -> blocked("FRAME_DEVICE_GATE_BLOCKED")
            current.observedAtMs > nowMs -> blocked("FRAME_CLOCK_INVALID")
            !currentDeliveryGateAllowsAlerts -> blocked("CURRENT_DEVICE_GATE_BLOCKED")
            else -> true
        }
    }

    private fun TrackedObjectDepth.isSameWarningMeasurement(other: TrackedObjectDepth): Boolean =
        isMeasuredProximityWarning() && trackId == other.trackId && frameId == other.frameId &&
            timestampMs == other.timestampMs && source == other.source &&
            depthObservedAtMs == other.depthObservedAtMs &&
            sourceObservedAtElapsedRealtimeMs == other.sourceObservedAtElapsedRealtimeMs &&
            inMeasuredEarlyYoloCorridor == other.inMeasuredEarlyYoloCorridor &&
            riskDistanceM == other.riskDistanceM && bboxNorm == other.bboxNorm

    private fun vibrationDurationMs(action: FeedbackAction): Long =
        action.vibrationPatternMs?.sum()?.coerceAtLeast(1L) ?: 1L

    private fun scheduleFeedbackTerminalResolution(
        action: FeedbackAction,
        policyEvaluatedAtMs: Long,
        generation: Int,
        delayMs: Long,
        independentScope: FeedbackRejectionProducerScope? = null,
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
                confirmFeedbackDelivery(action, policyEvaluatedAtMs, outputCompleted = true,
                    independentScope = independentScope)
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
        independentScope: FeedbackRejectionProducerScope? = null,
    ) {
        // Capture freshness limits output START, not completion of accepted speech/vibration.
        // Completion still requires the caller's lifecycle fence and the policy's claimed lease.
        val unknownContextCurrent = if (action.trackId.startsWith("unknown:"))
            admission.unknownFeedbackTrackIsCurrent(action.trackId)
            else true
        val deviceGateCurrent = if (independentScope == null) admission.deviceGateAllowsAlerts()
            else admission.measuredCaptureScopeCurrent(independentScope)
        if (!unknownContextCurrent || !deviceGateCurrent ||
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

    fun reevaluateIndependentMeasuredRisk(batch: UnknownObjectFeedbackBatch, feedbackGeneration: Int,
        nowMs: Long, scope: FeedbackRejectionProducerScope, currentCaptureGate: () -> Boolean) =
        reevaluateRisk(null, feedbackGeneration, nowMs, batch, currentCaptureGate, completedScope = scope)

    private fun reevaluateRisk(
        expectedActuator: AndroidFeedbackActuator?,
        expectedLifecycleGeneration: Int,
        nowMs: Long,
        completedBatch: UnknownObjectFeedbackBatch?,
        currentCaptureGate: (() -> Boolean)?,
        completedScope: FeedbackRejectionProducerScope? = null,
        retryFrameChange: Boolean = true,
        deliveryOverride: ((TactileFrameFeedbackDispatch, () -> Boolean) -> Unit)? = null,
    ) {
        fun traceCompleted(reason: String) {
            if (completedBatch != null) warningTrace?.invoke(
                "model=FASTSAM frame=${completedBatch.sourceFrameId} stage=risk_evaluation reason=$reason " +
                    "age_ms=${nowMs - completedBatch.sourceCapturedAtElapsedRealtimeNs / 1_000_000L}")
        }
        var retryPosted = false
        fun retryOnNextFrameTurn() {
            if (!retryFrameChange || retryPosted || completedScope == null || completedBatch == null) return
            retryPosted = true
            scheduler.postRiskReevaluation(Runnable {
                val now = scheduler.nowMs()
                if (admission.lifecycleCurrent(expectedLifecycleGeneration) && completedBatch.isFreshAt(now) &&
                    currentCaptureGate?.invoke() == true) {
                    reevaluateRisk(null, expectedLifecycleGeneration, now, completedBatch, currentCaptureGate,
                        completedScope, retryFrameChange = false)
                }
            })
        }
        fun waitForNextFrame(reason: String) {
            traceCompleted(reason)
            retryOnNextFrameTurn()
        }
        val input = synchronized(frameStateLock) { latestSpeechReadyRiskInput }
            ?: return waitForNextFrame("NO_CURRENT_RISK_FRAME")
        fun needsRisk(output: TrackedObjectDepth, atMs: Long = nowMs): Boolean {
            val candidate = if (feedbackPolicy.proximityOnly) output.proximityFeedbackOutput(atMs) else output
            return candidate?.userFacing?.messageLevel?.let { it >= MessageLevel.CAUTION } == true
        }
        if (completedBatch != null) {
            if (input.qualitativeMode) return traceCompleted("QUALITATIVE_FRAME")
            if (input.sourceReceipt == null) return waitForNextFrame("NO_RISK_RECEIPT")
            if (completedBatch.outputs.none { needsRisk(it) }) return traceCompleted(
                if (completedBatch.isFreshAt(nowMs)) "NO_ELIGIBLE_MEASUREMENT" else "DEPTH_CAPTURE_EXPIRED")
        }
        fun actorIsCurrent() = expectedActuator == null || output.currentActor() === expectedActuator
        fun inputCurrent(atMs: Long): Boolean {
            val reason = when {
                input.feedbackGeneration != expectedLifecycleGeneration ||
                    !admission.lifecycleCurrent(expectedLifecycleGeneration) -> "FEEDBACK_LIFECYCLE_CHANGED"
                !actorIsCurrent() -> "ACTUATOR_CHANGED"
                completedBatch == null && input.stale -> "RISK_FRAME_STALE"
                synchronized(frameStateLock) { latestSpeechReadyRiskInput !== input } -> "RISK_FRAME_REPLACED"
                // Source and capability checks can take other locks; the slot lock protects only identity.
                !input.producerIsCurrent() -> "RISK_FRAME_OWNER_RETIRED"
                completedBatch != null && completedBatch.sourceEpoch != admission.runtimeEpochOrNull() -> "WALK_EPOCH_CHANGED"
                completedBatch != null && !completedBatch.isFreshAt(atMs) -> "DEPTH_CAPTURE_EXPIRED"
                !(currentCaptureGate?.invoke() ?: input.currentGateAllowsAlerts(atMs)) -> "OUTPUT_GATE_BLOCKED"
                !admission.lifecycleCurrent(expectedLifecycleGeneration) -> "FEEDBACK_LIFECYCLE_CHANGED"
                !actorIsCurrent() -> "ACTUATOR_CHANGED"
                synchronized(frameStateLock) { latestSpeechReadyRiskInput !== input } -> "RISK_FRAME_REPLACED"
                else -> null
            }
            if (reason == null) return true
            traceCompleted(reason)
            if (reason == "RISK_FRAME_REPLACED" || reason == "RISK_FRAME_OWNER_RETIRED") retryOnNextFrameTurn()
            return false
        }
        if (!inputCurrent(nowMs)) return
        // The current receipt arbitrates priority with other obstacles; it does not own an
        // independently measured FastSAM capture once the shared policy has selected it.
        val independentRisk = if (input.qualitativeMode) emptyList() else admission.freshUnknownFeedbackBatches(nowMs)
        if (completedBatch != null && independentRisk.none { current -> current.sharesCaptureWith(completedBatch) &&
                current.outputs.any { needsRisk(it) } }) return traceCompleted("FASTSAM_BATCH_REPLACED_OR_INELIGIBLE")
        if (input.frame.guidance.outputs.none { needsRisk(it) } &&
            independentRisk.none { batch -> batch.outputs.any { needsRisk(it) } }) return
        if (!inputCurrent(nowMs)) return
        val delivery = TactileFrameFeedbackActuator { dispatch ->
            val action = dispatch.action
            if (completedBatch != null && warningTrace != null) {
                val selection = dispatch.warningSelectionTrace.firstOrNull { it.target.frameId == completedBatch.sourceFrameId }
                traceCompleted(when {
                    dispatch.measuredWarningBatch?.sharesCaptureWith(completedBatch) == true -> "SELECTED"
                    selection != null -> selection.reason
                    completedBatch.outputs.none(admission::screenCenterAllows) -> "OUTSIDE_CENTER"
                    action != null -> "OTHER_OUTPUT_SELECTED_OR_NO_MATCHING_BATCH"
                    else -> "NO_QUEUE_SELECTION"
                })
            }
            val independentBatch = dispatch.measuredWarningBatch
            if (completedScope != null && completedBatch != null && action?.isMeasuredProximityWarning() == true &&
                independentBatch?.sharesCaptureWith(completedBatch) == true) {
                val source = dispatch.distanceOutputsByDeliveryKey[action.deliveryKey]
                if (source == null || currentCaptureGate == null || !dispatch.deviceGateAllowsAlerts) {
                    feedbackPolicy.rejectUndeliveredFeedback(action, dispatch.policyEvaluatedAtMs)
                    return@TactileFrameFeedbackActuator
                }
                traceWarningSelection(dispatch)
                emitFeedbackAction(action, dispatch.policyEvaluatedAtMs, submittedCapture =
                    MeasuredWarningCapture(source, completedScope, independentBatch, currentCaptureGate))
                return@TactileFrameFeedbackActuator
            }
            fun actionCurrent(atMs: Long): Boolean {
                if (!inputCurrent(atMs)) return false
                if (completedBatch == null || action == null || !action.trackId.startsWith("unknown:")) return true
                return admission.freshUnknownFeedbackBatches(atMs).any { current ->
                    current.isFreshAt(atMs) && current.sharesCaptureWith(completedBatch) && current.outputs.any {
                        val candidate = if (feedbackPolicy.proximityOnly) it.proximityFeedbackOutput(atMs) else it
                        candidate?.trackId == action.trackId && candidate.userFacing.messageLevel == action.level &&
                            candidate.userFacing.message == action.message
                    }
                }
            }
            if (!actionCurrent(nowMs) || action?.level?.let { it < MessageLevel.CAUTION } == true) {
                dispatch.action?.let { feedbackPolicy.rejectUndeliveredFeedback(it, dispatch.policyEvaluatedAtMs) }
            } else {
                val stillCurrent = { actionCurrent(input.nowElapsedRealtimeMs()) }
                val guarded = deliveryOverride ?: input.guardedFeedbackDelivery
                if (guarded != null) guarded(dispatch, stillCurrent)
                else if (completedBatch != null) emitTactileFrameFeedback(dispatch,
                    startIsCurrent = stillCurrent, producerIsCurrent = stillCurrent)
                else (input.feedbackActuatorOverride ?: TactileFrameFeedbackActuator {
                    frames.deliver(it)
                }).emit(dispatch)
            }
        }
        val receipt = input.sourceReceipt
        val dispatched = if (receipt != null) frames.dispatchConsumedTactileFrameFeedback(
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
        if (completedBatch != null && dispatched == null) waitForNextFrame("RISK_RECEIPT_RETIRED")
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
        val (pending, task) = synchronized(frameStateLock) {
            latestSpeechReadyRiskInput = null
            val old = pendingRiskReevaluation to riskReevaluationTask
            pendingRiskReevaluation = null
            riskReevaluationTask = null
            old
        }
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

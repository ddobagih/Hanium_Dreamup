package kr.co.hanium.dreamup.walksafe.depth

import android.app.Instrumentation
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDecision
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDisposition
import kr.co.hanium.dreamup.walksafe.feedback.AndroidFeedbackActuator
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackAction
import kr.co.hanium.dreamup.walksafe.feedback.SpeechOutputKind
import kr.co.hanium.dreamup.walksafe.feedback.SpeechOutputOutcome
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.distanceBriefingFor
import kr.co.hanium.dreamup.walksafe.feedback.delivery.*
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.json.JSONArray
import org.json.JSONObject

/** Injects a mounted, READY walk and an isolated foreground window. Selection, leases,
 * re-announcements, distance follow-up and Android speech run through the production owners. */
internal class RecordedWalkingSpeech(private val instrumentation: Instrumentation, private val secondaryClip: String? = null) : Closeable {
    val events = JSONArray()
    val epoch = WalkRuntimeEpoch(secondaryClip ?: "recorded-walk", 1L)
    private val receiptGuards = InstrumentationRegistry.getArguments().getString("walkingReceiptGuards") == "true"
    private val producerScope = FeedbackRejectionProducerScope(epoch, 1, 1L)
    private val regions = secondaryClip?.let { WarningRegionContext(epoch, it, 1) }
    private var independent = emptyList<UnknownObjectFeedbackBatch>()
    private var latestReceipt: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val policy = WalkSafeFeedbackPolicy()
    private val guidance = AndroidTactileRouteGuidance()
    private lateinit var actor: AndroidFeedbackActuator
    private var active = true
    private var issuing: JSONObject? = null
    private var issuingAction: FeedbackAction? = null
    private var currentMeasurements = emptyMap<String, TrackedObjectDepth>()
    private var latestWarning: FeedbackAction? = null
    private var warningMeasurement: TrackedObjectDepth? = null
    private var warningReceipt: String? = null
    private var requestedRole: String? = null
    private val ready = CountDownLatch(1)
    private var koreanVoice = false

    private val delivery = RiskFeedbackDeliveryController(
        policy, Any(), Any(),
        object : RiskFeedbackAdmission {
            override fun generation() = 1
            override fun lifecycleCurrent(generation: Int) = active && generation == 1
            override fun runtimeEpochOrNull() = epoch.takeIf { active }
            override fun runtimeEpochCurrent(epoch: WalkRuntimeEpoch) = active && epoch == this@RecordedWalkingSpeech.epoch
            override fun evaluateSafety(nowMs: Long) =
                WalkRuntimeSafetyDecision(WalkRuntimeSafetyDisposition.ALLOW_SAFETY_OUTPUT, epoch)
            override fun qualitativeAllowsWork(nowMs: Long) = active
            override fun deviceGateAllowsAlerts() = active
            override fun freshUnknownFeedbackBatches(nowMs: Long) =
                independent.filter { active && it.sourceEpoch == epoch && it.isFreshAt(nowMs) }
            override fun unknownFeedbackTrackIsCurrent(trackId: String) =
                active && secondaryClip != null && trackId.startsWith("unknown:$secondaryClip:")
            override fun phoneMountingOutputsAllowed() = active
        },
        object : RiskFeedbackOutput {
            override fun currentActor() = actor
            override fun ensureActor() = actor
            override fun reconcileTalkBackRiskTracks(trackIds: Set<String>) = Unit
            override fun guidanceVoiceInputActive() = false
            override fun recognitionActive() = false
            override fun cancelGatewaySpeechInteraction(reason: String) = Unit
            override fun cancelVoiceCommandRecognition() = Unit
        },
        object : RiskFeedbackScheduler {
            override fun nowMs() = SystemClock.elapsedRealtime()
            override fun isMainThread() = Looper.myLooper() == Looper.getMainLooper()
            override fun runOnUiThread(action: () -> Unit) {
                if (isMainThread()) action() else handler.post(action)
            }
            override fun hasTerminalView() = active
            override fun postTerminal(task: Runnable, delayMs: Long) { handler.postDelayed(task, delayMs) }
            override fun removeTerminal(task: Runnable) { handler.removeCallbacks(task) }
        },
        object : RiskFeedbackLog {
            override fun initialized() = true
            override fun recordEvent(name: String, fields: Map<String, Any?>) {
                events.put(JSONObject().put("type", name).put("at", SystemClock.elapsedRealtime())
                    .put("fields", JSONObject(fields)))
            }
        },
        // Real camera permission, a live walk and a consumed platform frame are injected boundaries.
        // Only the current primary fixture publication can be reused by a completed secondary result.
        object : RiskFeedbackFrameDelivery<String> {
            override fun deliver(dispatch: TactileFrameFeedbackDispatch) = error("Unexpected READY retry")
            override fun dispatchTactileFrameFeedback(frame: TactileSnapshotFrameResult, stale: Boolean,
                deviceGateAllowsAlerts: Boolean, nowMs: Long, feedbackActuatorOverride: TactileFrameFeedbackActuator?,
                independentFreshOutputs: List<UnknownObjectFeedbackBatch>, warningContext: WarningRegionContext?
            ): TactileFrameFeedbackDispatch = error("Unexpected READY retry")
            override fun dispatchConsumedTactileFrameFeedback(receipt: String, frame: TactileSnapshotFrameResult,
                stale: Boolean, deviceGateAllowsAlerts: Boolean, nowMs: Long, feedbackActuatorOverride: TactileFrameFeedbackActuator?,
                independentFreshOutputs: List<UnknownObjectFeedbackBatch>, warningContext: WarningRegionContext?
            ): TactileFrameFeedbackDispatch? = if (active && latestReceipt == receipt) coordinator.dispatchFeedback(
                frame, stale, deviceGateAllowsAlerts, nowMs, feedbackActuatorOverride, independentFreshOutputs, warningContext
            ) else null
        },
    )
    private val coordinator: AndroidTactileFrameCoordinator =
        createProductionAndroidTactileFrameCoordinator(policy, TactileFrameFeedbackActuator { emit(it) })

    private fun emit(dispatch: TactileFrameFeedbackDispatch, guard: (() -> Boolean)? = null,
                     producer: (() -> Boolean)? = guard) {
        val action = dispatch.action
        currentMeasurements = dispatch.distanceOutputsByDeliveryKey
        issuingAction = action
        issuing = action?.let { a -> JSONObject().put("track", a.trackId).put("level", a.level.name)
            .put("text", a.message).put("deadline", a.validUntilMs).also { identity ->
                if (secondaryClip != null || receiptGuards) dispatch.distanceOutputsByDeliveryKey[a.deliveryKey]?.let { source ->
                    identity.put("sourceFrameId", source.frameId).put("class", source.className)
                        .put("box", JSONArray(listOf(source.bboxNorm.x, source.bboxNorm.y,
                            source.bboxNorm.x + source.bboxNorm.width, source.bboxNorm.y + source.bboxNorm.height)))
                        .put("observed", source.sourceObservedAtElapsedRealtimeMs).put("index", source.sourceDetectionIndex)
                }
            } }
        if (issuing != null && secondaryClip != null) events.put(JSONObject().put("type", "OFFERED")
            .put("at", SystemClock.elapsedRealtime()).put("issuing", issuing))
        try { delivery.emitTactileFrameFeedback(dispatch, producerScope = producerScope.takeIf { receiptGuards },
            startIsCurrent = guard, producerIsCurrent = producer) }
        finally { issuing = null; issuingAction = null }
    }

    /** The foreground fixture has exactly two RISK producers: the selected warning and its
     * optional measured distance. This local join adds no text or id to production diagnostics. */
    private fun distanceContext(at: Long): JSONObject {
        val warning = latestWarning
        val current = warning?.let { currentMeasurements[it.deliveryKey] }
        val text = if (warning != null) current?.distanceBriefingFor(warning, at) else null
        return JSONObject().put("warningTrack", warning?.trackId).put("warningReceipt", warningReceipt)
            .put("latestReceipt", latestReceipt).put("originalReceiptCurrent", warningReceipt != null && warningReceipt == latestReceipt)
            .put("producerCurrent", active).put("warningFrameId", warningMeasurement?.frameId)
            .put("currentFrameId", current?.frameId).put("currentObserved", current?.sourceObservedAtElapsedRealtimeMs)
            .put("currentDeadline", current?.sourceValidUntilElapsedRealtimeMs).put("measuredSurfaceRangeM", current?.measuredSurfaceRangeM)
            .put("currentSource", current?.source?.name).put("candidateAtCallback", text)
    }

    init {
        instrumentation.runOnMainSync {
            actor = AndroidFeedbackActuator(instrumentation.targetContext, hapticAllowed = { false },
                onOfflineKoreanSpeechReady = { koreanVoice = true; ready.countDown() },
                onOfflineKoreanSpeechUnavailable = { ready.countDown() })
            actor.speechOutputListener = { event ->
                val row = JSONObject().put("type", event.outcome.name).put("kind", event.kind.name)
                    .put("at", event.atElapsedRealtimeMs).put("issuing", issuing)
                if (receiptGuards && event.kind == SpeechOutputKind.RISK) {
                    when (event.outcome) {
                        SpeechOutputOutcome.REQUESTED -> {
                            val warning = issuingAction
                            requestedRole = if (warning == null) "distance" else "warning"
                            if (warning != null) {
                                latestWarning = warning
                                warningMeasurement = currentMeasurements[warning.deliveryKey]
                                warningReceipt = latestReceipt
                            }
                            if (warning == null) row.put("distance", distanceContext(event.atElapsedRealtimeMs))
                            row.put("fixtureRole", requestedRole)
                        }
                        SpeechOutputOutcome.STARTED, SpeechOutputOutcome.DONE -> {
                            row.put("fixtureRole", requestedRole)
                            if (event.outcome == SpeechOutputOutcome.DONE || requestedRole == "distance") {
                                row.put("distance", distanceContext(event.atElapsedRealtimeMs))
                            }
                        }
                        else -> Unit
                    }
                }
                events.put(row)
            }
        }
        try { check(ready.await(25, TimeUnit.SECONDS) && koreanVoice) { "Native offline Korean TTS unavailable" } }
        catch (failure: Throwable) { close(); throw failure }
    }

    fun publish(id: String, detections: List<DetectionCandidate>, outputs: List<TrackedObjectDepth>): JSONObject {
        val row = JSONObject()
        val frame = TactileSnapshotFrameResult(null, detections, true,
            guidance.apply(outputs, context = null, navigationActive = false, tmapOnRoute = false))
        instrumentation.runOnMainSync {
            val now = SystemClock.elapsedRealtime()
            val sourceIsCurrent = { active && latestReceipt == id }
            if (secondaryClip != null || receiptGuards) {
                latestReceipt = id
                delivery.rememberSpeechReadyRiskInput(frame, stale = false, qualitativeMode = false,
                    producerIsCurrent = sourceIsCurrent, currentGateAllowsAlerts = { active },
                    warningContext = regions,
                    guardedFeedbackDelivery = { dispatch, start -> emit(dispatch, start, sourceIsCurrent) }, sourceReceipt = id)
            }
            // FramePublicationController supplies the original receipt guard at START. The
            // current state's own producer guard is replaced by the next frame of this prefix.
            val frameActuator = if (receiptGuards) TactileFrameFeedbackActuator {
                emit(it, guard = sourceIsCurrent, producer = sourceIsCurrent)
            } else null
            val dispatch = coordinator.dispatchFeedback(frame, stale = false, deviceGateAllowsAlerts = true, nowMs = now,
                feedbackActuatorOverride = frameActuator,
                independentFreshOutputs = independent.filter { it.sourceEpoch == epoch && it.isFreshAt(now) }, warningContext = regions)
            if (receiptGuards) row.put("receipt", id).put("detectorGeneration", producerScope.detectorGeneration)
                .put("arSessionGeneration", producerScope.arSessionGeneration)
            row.put("decisionAt", now).put("activeTracks", JSONArray(dispatch.activeRiskTrackIds))
            row.put("reject", JSONObject(dispatch.outputEvaluation?.rejectionsByTrack.orEmpty().mapValues { entry ->
                JSONArray(entry.value.map { it.name })
            }))
            dispatch.action?.let { a -> row.put("offered", JSONObject().put("track", a.trackId)
                .put("level", a.level.name).put("text", a.message).put("deadline", a.validUntilMs)) }
        }
        return row.put("id", id)
    }

    fun updateSecondary(batch: UnknownObjectFeedbackBatch?, retained: Set<String>, asynchronous: Boolean) {
        check(secondaryClip != null)
        instrumentation.runOnMainSync {
            val now = SystemClock.elapsedRealtime()
            independent = UnknownObjectFeedbackPolicy.mergeRetainedRegions(independent, batch, retained, epoch, now)
            if (asynchronous && batch != null) {
                delivery.reevaluateCompletedUnknownRisk(batch, 1, now) {
                    active && independent.any { it === batch } && batch.isFreshAt(SystemClock.elapsedRealtime())
                }
            }
        }
    }

    fun drain() {
        val deadline = SystemClock.elapsedRealtime() + 25_000L
        do {
            var speaking = false
            instrumentation.runOnMainSync { speaking = actor.isAppSpeechActive() }
            if (!speaking) return
            SystemClock.sleep(30)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Native speech did not reach a terminal state")
    }

    override fun close() {
        instrumentation.runOnMainSync {
            active = false
            delivery.cancelPendingFeedbackTerminalResolution()
            actor.close()
            handler.removeCallbacksAndMessages(null)
        }
    }
}

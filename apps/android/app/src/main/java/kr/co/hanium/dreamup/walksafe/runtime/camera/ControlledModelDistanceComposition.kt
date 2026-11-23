package kr.co.hanium.dreamup.walksafe.runtime.camera

import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.feedback.*
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.UnknownRuntimeAttachment

/** Explicit emulator input, never a measured depth or capability proof.
 * BOTH callback ROIs must still be current. Distance is the ONLY synthetic risk input:
 * MessagePolicy computes severity; WalkSafeFeedbackPolicy owns stability/admission/delivery.
 * Historical SAM completion can inform display but cannot authorize this risk path.
 */
internal class ControlledModelDistanceComposition(
    private val targetClass: String, private val region: RectNorm, val controlledMeters: Float,
    private val expectedSamEpoch: Long, private val startedAtMs: Long, private val durationMs: Long,
    private val now: () -> Long, private val ownerCurrent: () -> Boolean,
    private val request: (FeedbackAction, () -> Boolean, () -> Unit, () -> Unit, () -> Unit) -> Unit,
    private val cancel: (FeedbackAction) -> Unit,
) {
    enum class Source { EMULATOR_CONTROLLED_NOT_MEASURED }
    val source = Source.EMULATOR_CONTROLLED_NOT_MEASURED
    private data class Evidence(val timestampNs: Long, val atMs: Long, val confidence: Float)
    private var named: Evidence? = null
    private var sam: Evidence? = null
    private var retired = false
    private var action: FeedbackAction? = null
    private var evaluatedAtMs = 0L
    private var proposed = false
    private val messages = MessagePolicy().forFeedbackQueue()
    private val feedback = WalkSafeFeedbackPolicy(FeedbackPolicyConfig(
        minStableFrames = 1,
        minStableMs = 0L,
        maxObservationAgeMs = TEST_EVIDENCE_MAX_AGE_MS,
    ))
    @Volatile var primaryMatches = 0L; private set
    @Volatile var samMatches = 0L; private set
    @Volatile var dispatchAttempts = 0L; private set
    @Volatile var nativeDone = 0L; private set
    @Volatile var nativeFailed = 0L; private set
    @Volatile var nativeCancelled = 0L; private set
    @Volatile var policyLevel = MessageLevel.NONE; private set
    enum class PairDecision { UNOBSERVED, PRIMARY_MISSING, SAM_MISSING, RETIRED, OWNER_RETIRED, TEST_EXPIRED, PRIMARY_STALE, SAM_STALE, TIMESTAMP, CURRENT }
    private var pairDecision = PairDecision.UNOBSERVED
    /** Last original evaluation only. Never invokes ownerCurrent, isCurrent, policy or actuator. */
    @Synchronized fun scalarSnapshot() = longArrayOf(if(retired) 0 else 1, primaryMatches, samMatches,
        dispatchAttempts, nativeDone, nativeFailed, nativeCancelled, policyLevel.ordinal.toLong(),
        if(pairDecision == PairDecision.CURRENT) 1 else if(pairDecision == PairDecision.UNOBSERVED) -1 else 0,
        named?.timestampNs ?: -1, sam?.timestampNs ?: -1, pairDecision.ordinal.toLong(), expectedSamEpoch, startedAtMs, durationMs)
    init {
        check(BuildConfig.DEBUG && BuildConfig.NO_DEVICE_CHECK &&
            BuildConfig.APPLICATION_ID == "kr.co.hanium.dreamup.walksafe.e7nocheck")
        require(targetClass.isNotBlank() && controlledMeters.isFinite() && controlledMeters > 0f)
        require(expectedSamEpoch > 0L && durationMs in 1L..120_000L && startedAtMs >= 0L)
        require(region.x >= 0 && region.y >= 0 && region.width > 0 && region.height > 0 &&
            region.x + region.width <= 1f && region.y + region.height <= 1f)
    }
    @Synchronized fun primary(result: AndroidDetectionResult, timestampNs: Long, capturedAtMs: Long) {
        if (capturedAtMs < startedAtMs || timestampNs <= (named?.timestampNs ?: 0L)) return
        val confidence = result.detections.filter { it.className == targetClass &&
            it.detectionConfidence.isFinite() && it.detectionConfidence >= 0.55f && overlaps(it.bboxNorm) }
            .maxOfOrNull { it.detectionConfidence }
        named = if (result.inferenceCompleted && confidence != null) Evidence(timestampNs, capturedAtMs, confidence) else null
        if (named != null) primaryMatches++
        evaluate()
    }
    @Synchronized fun segmentation(result: FastSamResult<UnknownRuntimeAttachment>) {
        val token = result.token
        val capturedAtMs = token.capturedElapsedNs / 1_000_000L
        if (capturedAtMs < startedAtMs) return
        val confidence = result.masks.filter { it.area() > 0 && it.score().isFinite() && it.score() >= 0.55f &&
            overlaps(RectNorm(it.bboxLeft() / token.width, it.bboxTop() / token.height,
                (it.bboxRight() - it.bboxLeft()) / token.width, (it.bboxBottom() - it.bboxTop()) / token.height)) }
            .maxOfOrNull { it.score() }
        sam = if (token.source == FastSamFrameToken.Source.LIVE_CAMERA && token.sessionEpoch == expectedSamEpoch &&
            token.geometryId.startsWith("camerax:$expectedSamEpoch:") && confidence != null &&
            token.cpuImageTimestampNs > (sam?.timestampNs ?: 0L))
            Evidence(token.cpuImageTimestampNs, capturedAtMs, confidence) else null
        if (sam != null) samMatches++
        evaluate()
    }
    private fun overlaps(other: RectNorm): Boolean {
        val w = (minOf(region.x + region.width, other.x + other.width) - maxOf(region.x, other.x)).coerceAtLeast(0f)
        val h = (minOf(region.y + region.height, other.y + other.height) - maxOf(region.y, other.y)).coerceAtLeast(0f)
        return w * h >= region.width * region.height * 0.25f
    }
    @Synchronized fun isCurrent(): Boolean {
        val time = now(); val p = named ?: run { pairDecision=PairDecision.PRIMARY_MISSING; return false }
        val s = sam ?: run { pairDecision=PairDecision.SAM_MISSING; return false }
        pairDecision = when {
            retired -> PairDecision.RETIRED
            !ownerCurrent() -> PairDecision.OWNER_RETIRED
            time - startedAtMs !in 0L..durationMs -> PairDecision.TEST_EXPIRED
            time - p.atMs !in 0L..TEST_EVIDENCE_MAX_AGE_MS -> PairDecision.PRIMARY_STALE
            time - s.atMs !in 0L..TEST_EVIDENCE_MAX_AGE_MS -> PairDecision.SAM_STALE
            !(p.timestampNs > 0L && s.timestampNs > 0L &&
                kotlin.math.abs(p.timestampNs - s.timestampNs) <= TEST_EVIDENCE_MAX_AGE_MS * 1_000_000L) -> PairDecision.TIMESTAMP
            else -> PairDecision.CURRENT
        }
        return pairDecision == PairDecision.CURRENT
    }
    private fun withdraw() {
        val old = action
        action = null // Reentrant native cancellation cannot cancel the same action recursively.
        old?.let { feedback.rejectUndeliveredFeedback(it, evaluatedAtMs); cancel(it) }
        feedback.cancelPendingFeedbackDeliveries()
    }

    private fun ownsTestSpeech(time: Long): Boolean =
        !retired && time - startedAtMs in 0L..durationMs && ownerCurrent()

    private fun evaluate() {
        if (proposed) {
            // Native start still validates this pair and its deadline. Once started, a sample gap
            // must not truncate the labelled mock utterance; retiring its test owner still cancels it.
            if (action != null && !ownsTestSpeech(now())) withdraw()
            return
        }
        if (!isCurrent()) { withdraw(); return }
        val time = now(); val p = requireNotNull(named); val s = requireNotNull(sam)
        val confidence = minOf(p.confidence, s.confidence)
        val decision = messages.evaluate(MetricDepthDecision(targetClass,
            DepthSource.EMULATOR_CONTROLLED_NOT_MEASURED, controlledMeters, Trend.STABLE,
            confidence, trackKey = "controlled-model-distance-test"), time)
        policyLevel = decision.userFacing.messageLevel
        val observedAt = minOf(p.atMs, s.atMs)
        val candidate = decision.userFacing.message?.let { message -> FeedbackCandidate(
            "controlled-model-distance-test", message, policyLevel, DepthSource.EMULATOR_CONTROLLED_NOT_MEASURED,
            confidence, minOf(p.timestampNs, s.timestampNs) / 1_000_000L, 1, 0L, false,
            validUntilMs = observedAt + TEST_EVIDENCE_MAX_AGE_MS, riskDistanceM = controlledMeters,
            observedAtElapsedRealtimeMs = observedAt, observationMaxAgeMs = TEST_EVIDENCE_MAX_AGE_MS) }
        val output = feedback.evaluate(candidate, ownerCurrent(), time) ?: return
        if (!feedback.claimFeedbackDelivery(output, time, time)) {
            feedback.rejectUndeliveredFeedback(output, time); return
        }
        action = output; evaluatedAtMs = time; proposed = true; dispatchAttempts++
        request(output, { synchronized(this) { action === output && isCurrent() && now() <= output.validUntilMs &&
                feedback.hasClaimedFeedbackDelivery(output) } },
            { synchronized(this) {
                val deliveredAt = now()
                if (action === output && ownsTestSpeech(deliveredAt) &&
                    feedback.confirmFeedbackDelivery(output, time, deliveredAt)) {
                    nativeDone++; action = null
                }
            } },
            { synchronized(this) { if (action === output) { nativeFailed++; withdraw() } } },
            { synchronized(this) { if (action === output) { nativeCancelled++; withdraw() } } })
    }
    @Synchronized fun retire() { if (retired) return; retired = true; withdraw(); named = null; sam = null }

    private companion object {
        // Stationary emulator QA only. The real measured-risk pipeline keeps its own age and stability budgets.
        const val TEST_EVIDENCE_MAX_AGE_MS = 5_000L
    }
}

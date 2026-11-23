package kr.co.hanium.dreamup.walksafe.feedback

import java.util.Locale
import kr.co.hanium.dreamup.walksafe.depth.*

/** Optional continuation of an already delivered warning, with a fresh source lease of its own. */
data class ObstacleDistanceSpeech(
    val message: String,
    val validUntilMs: Long,
    val isStillValidAtStart: () -> Boolean,
)

/** No fallback to risk/Z/median/predicted distance, and no new risk or confidence thresholds. */
internal fun TrackedObjectDepth.distanceBriefingFor(action: FeedbackAction, nowMs: Long): String? {
    val candidate = toFeedbackCandidate() ?: return null
    if (candidate.deliveryKey != action.deliveryKey ||
        action.level !in setOf(MessageLevel.WARNING, MessageLevel.STOP) ||
        nowMs > candidate.validUntilMs ||
        source !in setOf(DepthSource.ARCORE_RAW_DEPTH, DepthSource.ARCORE_FULL_DEPTH) ||
        depthAvailability != DepthAvailability.MEASURED || prediction != null ||
        !confidence.finalScore.isFinite() || confidence.finalScore < (defaultMetricSourceMinConfidence()[source] ?: 1f)
    ) return null
    val range = measuredSurfaceRangeM?.takeIf { it.isFinite() && it > 0f } ?: return null
    // Put the approximate value and unit before a repeat warning can interrupt the detail.
    // An explicit Korean decimal marker is audible on offline voices that skip punctuation.
    val spokenRange = String.format(Locale.ROOT, "%.1f", range).replace('.', '점')
    return "카메라 기준 약 ${spokenRange}미터, 감지된 표면까지입니다."
}

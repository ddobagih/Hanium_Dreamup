package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.inference.ObstacleLabels

internal class NonMetricObstacleAdvisoryAction(
    val message: String,
    val validUntilMs: Long,
)

/** Camera-only recognition from upright image boxes. The caller serializes source and delivery state. */
internal class AndroidNonMetricObstacleAdvisoryPolicy {
    private class Sighting(
        val category: String,
        var box: RectNorm,
        var lastSeenAtMs: Long,
    ) {
        var firstSeenAtMs = lastSeenAtMs
        var consecutiveFrames = 0
        var deliveredAtMs: Long? = null
        var matches = 0
        var seen = false
    }

    private class Reservation(
        val action: NonMetricObstacleAdvisoryAction,
        val sighting: Sighting,
        val observedAtMs: Long,
        val direction: String,
    ) {
        var claimed = false
        var sourceCurrent = true
    }

    private val sightings = ArrayList<Sighting>()
    private var frameMatches = IntArray(0)
    private var pending: Reservation? = null
    private var lastDoneAtMs: Long? = null
    private var hasFrame = false
    private var lastFrameId = 0L
    private var hasObservation = false
    private var lastObservedAtMs = 0L

    fun evaluate(
        detections: List<DetectionCandidate>,
        gate: NonMetricAdvisoryGate,
        frameId: Long,
        observedAtMs: Long,
        nowMs: Long,
    ): NonMetricObstacleAdvisoryAction? {
        pending?.let { if (nowMs > it.action.validUntilMs) retireSource(it) }
        if (!gate.cameraPermissionGranted || !gate.cameraFallbackRunning || !gate.detectorAvailable || !gate.imuFresh) {
            // Live authority outweighs the image watermark, even for an old/repeated image.
            if (!hasFrame || frameId > lastFrameId) lastFrameId = frameId
            hasFrame = true
            pending?.let(::retireSource)
            interruptSightings(nowMs)
            return null
        }
        if (frameId <= 0L || (hasFrame && frameId <= lastFrameId)) return null
        hasFrame = true
        lastFrameId = frameId
        if (observedAtMs !in 0L..nowMs || nowMs - observedAtMs > ACTION_TTL_MS ||
            (hasObservation && observedAtMs < lastObservedAtMs)
        ) {
            pending?.let(::retireSource)
            interruptSightings(nowMs)
            return null
        }
        hasObservation = true
        lastObservedAtMs = observedAtMs

        sightings.removeAll { !identityReusable(it, observedAtMs, nowMs) }
        for (sighting in sightings) {
            sighting.matches = 0
            sighting.seen = false
        }
        if (frameMatches.size < detections.size) frameMatches = IntArray(detections.size)
        // Only an unambiguous one-to-one overlap can inherit stability or a DONE cooldown.
        // Match against the previous boxes before mutating any sighting with this frame.
        for (index in detections.indices) {
            val candidate = detections[index]
            val category = candidate.advisoryCategory()
            if (category == null) {
                frameMatches[index] = INELIGIBLE
                continue
            }
            var match = NO_MATCH
            for (oldIndex in sightings.indices) {
                val old = sightings[oldIndex]
                if (old.category != category || old.box.iouWith(candidate.bboxNorm) < MIN_IOU) continue
                old.matches++
                match = if (match == NO_MATCH) oldIndex else AMBIGUOUS
            }
            frameMatches[index] = match
        }

        var selected: Sighting? = null
        var selectedPriority = 0f
        var selectedCenter = false
        val globalIntervalElapsed = lastDoneAtMs?.let { nowMs - it >= GLOBAL_INTERVAL_MS } != false
        for (index in detections.indices) {
            val match = frameMatches[index]
            if (match == INELIGIBLE) continue
            val candidate = detections[index]
            val old = if (match >= 0) sightings[match].takeIf { it.matches == 1 } else null
            val sighting = old ?: Sighting(categoryFor(candidate.className)!!, candidate.bboxNorm, observedAtMs)
                .also(sightings::add)
            if (sighting.consecutiveFrames == 0 || observedAtMs - sighting.lastSeenAtMs > CONTINUITY_GAP_MS) {
                sighting.firstSeenAtMs = observedAtMs
                sighting.consecutiveFrames = 0
            }
            if (sighting.consecutiveFrames < STABLE_FRAMES) sighting.consecutiveFrames++
            sighting.box = candidate.bboxNorm
            sighting.lastSeenAtMs = observedAtMs
            sighting.seen = true
            if (!globalIntervalElapsed || !sighting.stableAt(observedAtMs) ||
                sighting.deliveredAtMs?.let { nowMs - it < SAME_OBJECT_INTERVAL_MS } == true
            ) continue
            val center = sighting.box.centerX in LEFT_ZONE_END..RIGHT_ZONE_START
            val priority = candidate.detectionConfidence + sighting.box.area
            if (selected == null || (center && !selectedCenter) || (center == selectedCenter && priority > selectedPriority)) {
                selected = sighting
                selectedCenter = center
                selectedPriority = priority
            }
        }

        pending?.let {
            if (!it.sighting.seen || !it.sighting.stableAt(observedAtMs) ||
                it.sighting.box.horizontalDirection() != it.direction
            ) retireSource(it)
        }
        sightings.removeAll { sighting ->
            if (sighting.seen) false else {
                sighting.consecutiveFrames = 0
                !retainAbsentIdentity(sighting, nowMs)
            }
        }
        if (pending != null) return null
        val sighting = selected ?: return null
        val direction = sighting.box.horizontalDirection()
        val label = ObstacleLabels.withSubjectParticle(sighting.category)
        val action = NonMetricObstacleAdvisoryAction(
            "카메라 참고 안내입니다. 화면 ${direction}에 $label 감지됐습니다. 거리는 확인할 수 없습니다.",
            observedAtMs + ACTION_TTL_MS,
        )
        pending = Reservation(action, sighting, observedAtMs, direction)
        return action
    }

    fun claimDelivery(action: NonMetricObstacleAdvisoryAction): Boolean {
        val reservation = pending ?: return false
        if (reservation.action !== action || reservation.claimed || !reservation.sourceCurrent) return false
        reservation.claimed = true
        return true
    }

    fun isDeliveryCurrent(action: NonMetricObstacleAdvisoryAction): Boolean =
        pending?.let { it.action === action && it.sourceCurrent } == true

    /** A claimed, actually started utterance can finish after source loss or START expiry. */
    fun confirmDelivery(action: NonMetricObstacleAdvisoryAction, deliveredAtMs: Long): Boolean {
        val reservation = pending ?: return false
        if (reservation.action !== action || !reservation.claimed) return false
        val doneAtMs = maxOf(deliveredAtMs, reservation.observedAtMs)
        lastDoneAtMs = doneAtMs
        reservation.sighting.deliveredAtMs = doneAtMs
        pending = null
        return true
    }

    fun rejectDelivery(action: NonMetricObstacleAdvisoryAction): Boolean {
        if (pending?.action !== action) return false
        pending = null
        return true
    }

    fun reset() {
        sightings.clear()
        pending = null
        lastDoneAtMs = null
        hasFrame = false
        hasObservation = false
    }

    private fun retireSource(reservation: Reservation) {
        if (reservation.claimed) reservation.sourceCurrent = false else pending = null
    }

    private fun interruptSightings(nowMs: Long) {
        sightings.removeAll { !identityReusable(it, nowMs, nowMs) }
        for (sighting in sightings) sighting.consecutiveFrames = 0
    }

    private fun identityReusable(sighting: Sighting, observedAtMs: Long, nowMs: Long): Boolean =
        observedAtMs - sighting.lastSeenAtMs in 0L..CONTINUITY_GAP_MS || retainAbsentIdentity(sighting, nowMs)

    private fun retainAbsentIdentity(sighting: Sighting, nowMs: Long): Boolean =
        pending?.sighting === sighting || sighting.deliveredAtMs?.let { nowMs - it in 0L..SAME_OBJECT_INTERVAL_MS } == true

    private fun Sighting.stableAt(observedAtMs: Long): Boolean =
        consecutiveFrames >= STABLE_FRAMES && observedAtMs - firstSeenAtMs >= STABLE_SPAN_MS

    private fun DetectionCandidate.advisoryCategory(): String? {
        if (!detectionConfidence.isFinite() || detectionConfidence < 0.70f) return null
        val box = bboxNorm
        val right = box.x + box.width
        val bottom = box.y + box.height
        if (!box.x.isFinite() || !box.y.isFinite() || !box.width.isFinite() || !box.height.isFinite() ||
            box.x < 0f || box.y < 0f || box.width <= 0f || box.height <= 0f ||
            right > 1f || bottom > 1f || bottom < 0.58f || box.area < 0.015f
        ) return null
        return categoryFor(className)
    }

    private val RectNorm.centerX: Float get() = x + width * 0.5f

    private fun RectNorm.horizontalDirection(): String = when {
        centerX < LEFT_ZONE_END -> "왼쪽"
        centerX > RIGHT_ZONE_START -> "오른쪽"
        else -> "가운데"
    }

    private fun RectNorm.iouWith(other: RectNorm): Float {
        val width = (minOf(x + width, other.x + other.width) - maxOf(x, other.x)).coerceAtLeast(0f)
        val height = (minOf(y + height, other.y + other.height) - maxOf(y, other.y)).coerceAtLeast(0f)
        val intersection = width * height
        return intersection / (area + other.area - intersection)
    }

    private companion object {
        const val STABLE_FRAMES = 3
        const val STABLE_SPAN_MS = 700L
        const val CONTINUITY_GAP_MS = 1_600L
        const val ACTION_TTL_MS = 1_500L
        const val GLOBAL_INTERVAL_MS = 4_000L
        const val SAME_OBJECT_INTERVAL_MS = 8_000L
        const val LEFT_ZONE_END = 0.38f
        const val RIGHT_ZONE_START = 0.62f
        const val MIN_IOU = 0.10f
        const val NO_MATCH = -1
        const val AMBIGUOUS = -2
        const val INELIGIBLE = -3

        val categories = setOf(
            "person", "bicycle", "car", "passenger_car", "motorcycle", "bus", "truck", "bench",
            "normal_tactile_block", "linear_tactile_paving", "dot_tactile_paving", "curb_step", "uneven_sidewalk",
            "e_scooter_obstruction", "e_scooter", "abandoned_e_scooter", "moving_e_scooter", "construction_fence",
            "barricade", "traffic_cone", "bollard", "utility_or_streetlight_pole", "trash_bin", "portable_sign",
        ).associateWith(ObstacleLabels::labelFor)

        fun categoryFor(className: String): String? = categories[className] ?: categories[className.lowercase()]
    }
}

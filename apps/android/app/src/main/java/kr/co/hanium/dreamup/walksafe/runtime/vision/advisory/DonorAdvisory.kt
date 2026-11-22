package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import kr.co.hanium.dreamup.walksafe.UprightCameraImage
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import kotlin.math.roundToInt

internal data class AdvisoryBox(val left: Float, val top: Float, val right: Float, val bottom: Float,
    val score: Float, val id: Int) {
    private val width get() = right - left
    private val height get() = bottom - top
    val area get() = width * height
    fun sensorRect(w: Int, h: Int, turns: Int) =
        UprightCameraImage.toSensor(RectNorm(left / w, top / h, width / w, height / h), turns)

    fun iou(other: AdvisoryBox): Float {
        val overlap = (minOf(right, other.right) - maxOf(left, other.left)).coerceAtLeast(0f) *
            (minOf(bottom, other.bottom) - maxOf(top, other.top)).coerceAtLeast(0f)
        return overlap / (area + other.area - overlap).coerceAtLeast(1e-9f)
    }
}

/** Donor Canvas letterbox geometry (including ties-to-even rounding) in upright image space. */
internal class AdvisoryFit(private val w: Int, private val h: Int) {
    val padX = Math.rint(w * .35).toInt()
    val padY = Math.rint(h * .35).toInt()
    val paddedWidth = w + 2 * padX
    val paddedHeight = h + 2 * padY
    private val scale = minOf(SIZE.toDouble() / paddedWidth, SIZE.toDouble() / paddedHeight)
    val gain = scale.toFloat()
    val width = Math.rint(paddedWidth * scale).toInt()
    val height = Math.rint(paddedHeight * scale).toInt()
    val x = Math.rint((SIZE - width) / 2.0 - .1).toInt()
    val y = Math.rint((SIZE - height) / 2.0 - .1).toInt()

    fun decode(row: FloatArray): AdvisoryBox? {
        if (row.size != 6 || row.any { !it.isFinite() } || row[4] !in .05f..1f ||
            row[2] <= row[0] || row[3] <= row[1] || row[5] !in -.0001f..20.0001f) return null
        val id = row[5].roundToInt()
        if (kotlin.math.abs(row[5] - id) > .0001f) return null
        fun unmap(v: Float, fit: Int, padding: Int, size: Int) = ((v - fit) / gain - padding).coerceIn(0f, size.toFloat())
        val box = AdvisoryBox(unmap(row[0], x, padX, w), unmap(row[1], y, padY, h),
            unmap(row[2], x, padX, w), unmap(row[3], y, padY, h), row[4], id)
        val threshold = if (box.area / (w * h.toFloat()) >= .04f) .10f else .35f
        return box.takeIf { it.right > it.left && it.bottom > it.top && it.score >= threshold }
    }

    companion object { const val SIZE = 768 }
}

internal object DonorAdvisory {
    const val MAX_AGE_MS = 1500L
    private val primaryNames = listOf("linear_tactile_paving", "damaged_linear_tactile_paving", "dot_tactile_paving",
        "damaged_dot_tactile_paving", "passenger_car", "bus", "truck", "motorcycle", "bicycle", "e_scooter",
        "e_scooter", "traffic_light", "crosswalk", "construction_fence", "barricade", "traffic_cone", "bollard",
        "utility_or_streetlight_pole", "trash_bin", "portable_sign", "person")
    private val excluded = setOf(0, 1, 2, 3, 11, 12)
    private fun eligible(b: AdvisoryBox, w: Int, h: Int): Boolean =
        b.id in primaryNames.indices && b.id !in excluded && b.left >= 0f && b.top >= 0f &&
            b.right <= w && b.bottom <= h && b.right > b.left && b.bottom > b.top &&
            (if (b.id == 16) b.bottom - b.top >= .18f * h else b.area >= .04f * w * h) &&
            b.bottom >= .45f * h && b.right > .25f * w && b.left < .75f * w

    fun due(now: Long, last: Long, occupied: Boolean, hot: Boolean) =
        !hot && (last < 0L || now - last >= if (occupied) 5000L else 2000L)

    fun fresh(now: Long, capturedAt: Long) = now - capturedAt in 0L..MAX_AGE_MS

    fun occupied(base: List<AdvisoryBox>, w: Int, h: Int) = base.any { eligible(it, w, h) }

    fun extras(base: List<AdvisoryBox>, candidates: List<AdvisoryBox>, w: Int, h: Int): List<AdvisoryBox> = buildList {
        for (box in candidates.sortedByDescending { it.score }) {
            if (box.score in .5f..1f && eligible(box, w, h) &&
                (base.asSequence() + asSequence()).none { primaryNames.getOrNull(it.id) == primaryNames[box.id] && it.iou(box) >= .55f }) add(box)
        }
    }

    /** E7 collapses scooter IDs 9/10 to one label; conservatively suppress overlap with either. */
    fun primaryBoxes(base: List<DetectionCandidate>, w: Int, h: Int, turns: Int): List<AdvisoryBox> =
        base.mapNotNull { detection ->
            val id = primaryNames.indexOf(detection.className).takeIf { it >= 0 } ?: return@mapNotNull null
            val rect = UprightCameraImage.toSensor(detection.bboxNorm, (4 - turns) % 4)
            AdvisoryBox(rect.x * w, rect.y * h, (rect.x + rect.width) * w, (rect.y + rect.height) * h,
                detection.detectionConfidence, id)
        }

    fun displayItem(box: AdvisoryBox, mapped: RectNorm, capturedAt: Long,
        surfaceRange: AdvisorySurfaceRange? = null): GuidanceRecognitionDisplay.Item {
        val item = GuidanceRecognitionDisplay.item(primaryNames[box.id], box.score, mapped, capturedAt,
            validUntilMs = capturedAt + MAX_AGE_MS)
        val name = when (box.id) { 9 -> "방치 전동 킥보드"; 10 -> "이동 전동 킥보드"; else -> item.name }
        return item.copy(name = "보조 후보 · $name", distanceM = surfaceRange?.meters,
            distanceUntilMs = surfaceRange?.let { capturedAt + AdvisorySurfaceRange.MAX_AGE_MS },
            distanceKind = "표면 거리(Raw)")
    }
}

internal fun GuidanceRecognitionDisplay.Frame.withAdvisory(extras: List<GuidanceRecognitionDisplay.Item>) =
    copy(items = items + extras.take((GuidanceRecognitionDisplay.MAX_BOXES - items.size).coerceAtLeast(0)))

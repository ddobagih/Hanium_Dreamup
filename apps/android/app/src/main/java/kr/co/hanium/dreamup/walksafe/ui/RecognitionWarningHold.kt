package kr.co.hanium.dreamup.walksafe.ui

import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.feedback.DEMO_MEASURED_WARNING_MAX_AGE_MS
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning

/** The original projection in viewport fractions; a resize only changes its pixel rendering. */
internal data class RecognitionWarningBox(
    val rect: RectNorm,
    val model: SelectedMeasuredWarning.Model,
    val trackId: String,
    val sourceObservedAtMs: Long,
) {
    val label = "${model.label} · 장애물 경고"
}

/** Main-thread visual state. Each newer capture starts or renews only its own track's hold. */
internal class RecognitionWarningHold {
    private class Display(var box: RecognitionWarningBox, var ownerIsCurrent: () -> Boolean) {
        var expiresAtMs = 0L
    }

    private class Layer {
        val displays = LinkedHashMap<String, Display>()
        // Keep capture ordering after expiry so reevaluation cannot resurrect an old box.
        val latestSourceByTrack = HashMap<String, Long>()

        fun clear() {
            displays.clear()
            latestSourceByTrack.clear()
        }
    }

    private val fastSam = Layer()
    private val yolo = Layer()

    fun admit(box: RecognitionWarningBox, ownerIsCurrent: () -> Boolean): Boolean {
        val layer = when (box.model) {
            SelectedMeasuredWarning.Model.FASTSAM -> fastSam
            SelectedMeasuredWarning.Model.YOLO -> yolo
        }
        val latestSource = layer.latestSourceByTrack[box.trackId]
        if (latestSource != null && box.sourceObservedAtMs <= latestSource) return false
        if (!ownerIsCurrent()) return false
        layer.latestSourceByTrack[box.trackId] = box.sourceObservedAtMs
        val display = layer.displays[box.trackId]
        if (display == null) {
            layer.displays[box.trackId] = Display(box, ownerIsCurrent)
        } else {
            display.box = box
            display.ownerIsCurrent = ownerIsCurrent
            display.expiresAtMs = 0L
        }
        return true
    }

    /** Paint both layers and return the delay until the next box expires, if any. */
    fun paint(nowMs: Long, draw: (RecognitionWarningBox) -> Unit): Long? {
        val nextExpiry = minOf(paintLayer(fastSam, nowMs, draw), paintLayer(yolo, nowMs, draw))
        return if (nextExpiry == Long.MAX_VALUE) null else nextExpiry - nowMs
    }

    private inline fun paintLayer(
        layer: Layer,
        nowMs: Long,
        draw: (RecognitionWarningBox) -> Unit,
    ): Long {
        var nextExpiry = Long.MAX_VALUE
        val iterator = layer.displays.values.iterator()
        while (iterator.hasNext()) {
            val display = iterator.next()
            val expiresAt = display.expiresAtMs
            if ((expiresAt != 0L && nowMs >= expiresAt) || !display.ownerIsCurrent()) {
                iterator.remove()
                continue
            }
            if (expiresAt == 0L) display.expiresAtMs = nowMs + MIN_VISIBLE_MS
            draw(display.box)
            nextExpiry = minOf(nextExpiry, display.expiresAtMs)
        }
        // After the capture's admission window, upstream cannot replay it.
        layer.latestSourceByTrack.entries.removeIf {
            nowMs - it.value > DEMO_MEASURED_WARNING_MAX_AGE_MS && it.key !in layer.displays
        }
        return nextExpiry
    }

    fun clear() {
        fastSam.clear()
        yolo.clear()
    }

    companion object { const val MIN_VISIBLE_MS = 1_000L }
}

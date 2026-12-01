package kr.co.hanium.dreamup.walksafe

import android.graphics.RectF
import java.util.Locale
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.DepthPredictionPresentation
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownDepthObservation
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.OBJECT_RECOGNITION_MAX_AGE_MS

/** Shared HOME/check selection, mapping, merge and overlay update; callers retain source/UI leases. */
internal object CameraScenePresentation {
    data class UnknownSnapshot(
        val capture: CameraObjectPresentation.Capture,
        val selected: List<CameraUnknownObservation.DisplayCandidate>,
        val regions: List<CameraObjectPresentation.Region>,
        val boxes: List<DebugBboxOverlayView.DebugOverlayBox>,
        val predictionDeadlinesMs: List<Long?>,
    )

    data class RenderedUnknown(val merged: Map<Int, Int>, val visibleIndices: List<Int>, val updated: Boolean)

    fun prepareUnknown(capture: CameraObjectPresentation.Capture,
        observations: List<UnknownDepthObservation>, outputs: List<TrackedObjectDepth>,
        admitted: List<TrackedObjectDepth>, viewBasis: FloatArray, compactHomeCaptions: Boolean = false): UnknownSnapshot {
        require(viewBasis.size >= 6 && viewBasis.all { it.isFinite() })
        val selected = CameraUnknownObservation.selectForDisplay(observations, outputs, admitted,
            limit = Int.MAX_VALUE, homeCaptions = compactHomeCaptions)
        val mapped = selected.map { candidate ->
            mappedUnknownBox(viewBasis, candidate.bboxNorm,
                if (compactHomeCaptions) HomeCameraCaptions.fastSam(candidate) else label(candidate),
                trackKey = candidate.feedbackId.takeIf { compactHomeCaptions })
        }
        val regions = selected.map { candidate ->
            CameraObjectPresentation.Region(candidate.bboxNorm, candidate.feedbackId,
                candidate.output.trustedPresentationDistanceM()?.takeIf { distance ->
                    candidate.distanceM?.let { kotlin.math.abs(it - distance) <= 0.30 } == true
                }, candidate.output?.detectionConfidence ?: 0f)
        }
        val deadlines = if (compactHomeCaptions) emptyList() else selected.map { candidate ->
            candidate.output?.prediction?.let {
                DepthPredictionPresentation.validUntilMs(it, capture.capturedAtMs) ?: capture.capturedAtMs - 1L
            }
        }
        return UnknownSnapshot(capture, selected, regions, mapped, deadlines)
    }

    /** Display-only RGB geometry from this exact capture. No range, tracking, or warning output. */
    fun prepareHistoricalUnknown(capture: CameraObjectPresentation.Capture, token: FastSamFrameToken,
        masks: List<InstanceMask>, viewBasis: FloatArray): UnknownSnapshot {
        require(viewBasis.size >= 6 && viewBasis.all { it.isFinite() })
        val boxes = ArrayList<DebugBboxOverlayView.DebugOverlayBox>(minOf(6, masks.size))
        for (index in 0 until minOf(6, masks.size)) {
            val mask = masks[index]
            val rect = RectNorm(mask.maskLeft().toFloat() / token.width, mask.maskTop().toFloat() / token.height,
                (mask.maskRightExclusive() - mask.maskLeft()).toFloat() / token.width,
                (mask.maskBottomExclusive() - mask.maskTop()).toFloat() / token.height)
            boxes += mappedUnknownBox(viewBasis, rect, HomeCameraCaptions.SAM_AREA)
        }
        return UnknownSnapshot(capture, emptyList(), emptyList(), boxes, emptyList())
    }

    fun budgetSamAdditions(viewBasis: FloatArray, masks: List<InstanceMask>): List<DebugBboxOverlayView.DebugOverlayBox> =
        masks.map { mask ->
            val w = mask.imageWidth().toFloat()
            val h = mask.imageHeight().toFloat()
            val rect = RectNorm(mask.maskLeft() / w, mask.maskTop() / h,
                (mask.maskRightExclusive() - mask.maskLeft()) / w,
                (mask.maskBottomExclusive() - mask.maskTop()) / h)
            mappedUnknownBox(viewBasis, rect, "FastSAM 추가 영역 · 경고 아님")
        }

    fun homeYoloBox(basis: FloatArray, detection: DetectionCandidate, depth: TrackedObjectDepth?,
        estimateM: Float?, helper: Boolean = false): DebugBboxOverlayView.DebugOverlayBox {
        val caption = HomeCameraCaptions.yolo(detection.className, depth, estimateM)
        return DebugBboxOverlayView.DebugOverlayBox(mapRect(basis, detection.bboxNorm),
            if (helper) "보조 YOLO $caption" else caption, false, detection.className, trackKey = depth?.trackId)
    }

    private fun mappedUnknownBox(basis: FloatArray, rect: RectNorm, label: String,
        trackKey: String? = null): DebugBboxOverlayView.DebugOverlayBox =
        DebugBboxOverlayView.DebugOverlayBox(mapRect(basis, rect), label, true, "unnamed-obstacle", trackKey = trackKey)

    private fun mapRect(basis: FloatArray, rect: RectNorm): RectF {
        val dx = basis[2] - basis[0]
        val dy = basis[4] - basis[0]
        val ex = basis[3] - basis[1]
        val ey = basis[5] - basis[1]
        val right = rect.x + rect.width
        val bottom = rect.y + rect.height
        return RectF(
            basis[0] + minOf(dx * rect.x, dx * right) + minOf(dy * rect.y, dy * bottom),
            basis[1] + minOf(ex * rect.x, ex * right) + minOf(ey * rect.y, ey * bottom),
            basis[0] + maxOf(dx * rect.x, dx * right) + maxOf(dy * rect.y, dy * bottom),
            basis[1] + maxOf(ex * rect.x, ex * right) + maxOf(ey * rect.y, ey * bottom))
    }

    /** Called on UI after source authority checks; returns the exact set sent to the actual View. */
    fun renderUnknown(presentation: CameraObjectPresentation, snapshot: UnknownSnapshot,
        nowMs: Long, overlay: DebugBboxOverlayView,
        maxSourceAgeMs: Long = OBJECT_RECOGNITION_MAX_AGE_MS,
        shouldRender: (Map<Int, Int>, List<Int>) -> Boolean = { _, _ -> true }): RenderedUnknown {
        val merged = if (snapshot.regions.isEmpty()) emptyMap() else
            presentation.mergedUnknownIndices(snapshot.capture, snapshot.regions, nowMs)
        val fresh = nowMs - snapshot.capture.capturedAtMs in 0L..maxSourceAgeMs
        val visible = if (!fresh) emptyList() else snapshot.boxes.indices.filter { index -> index !in merged &&
            snapshot.predictionDeadlinesMs.getOrNull(index)?.let { nowMs <= it } != false }.take(6)
        val updated = shouldRender(merged, visible)
        if (updated) overlay.updateMapped(visible.map { snapshot.boxes[it] }, snapshot.capture.frameId,
            snapshot.capture.capturedAtMs, sourceComplete = true, animate = false)
        return RenderedUnknown(merged, visible, updated)
    }

    private fun label(candidate: CameraUnknownObservation.DisplayCandidate): String {
        val observation = candidate.observation
        val output = candidate.output
        if (observation == null) {
            val warning = requireNotNull(output)
            val kind = if (warning.source == DepthSource.ARCORE_FULL_DEPTH) "Full 추정" else "Raw 측정"
            val alert = if (warning.userFacing.messageLevel == MessageLevel.STOP) "정지 경고 후보" else "주의 경고 후보"
            return String.format(Locale.US, "근접 경고 영역 · %s %.2fm · %s", kind, candidate.distanceM, alert)
        }
        val distance = output?.rayDistanceM?.toDouble() ?: candidate.distanceM
        val kind = if (output?.prediction != null) "단기 예측" else if (observation.depth.source == "ARCORE_FULL_DEPTH") "Full 추정" else "Raw 측정"
        val alert = when (output?.userFacing?.messageLevel) {
            MessageLevel.STOP -> " · 정지 경고 후보"
            MessageLevel.WARNING -> " · 주의 경고 후보"
            else -> ""
        }
        return (if (observation.proximityDistanceM != null) "근접 표면 · " else "전방 영역 · ") + (distance?.let {
            String.format(Locale.US, "%s %.2fm", kind, it)
        } ?: "거리 미확인") + (observation.metricExtent?.takeIf {
            observation.proximityDistanceM == null && distance != null
        }?.let {
            String.format(Locale.US, " · 관측 폭 %.2fm/높이 %.2fm", it.widthM, it.heightM)
        } ?: "") + (output?.prediction?.let {
            String.format(Locale.US, " ±%.2fm · 공백 %dms", it.errorBoundM, it.predictionAgeMs)
        } ?: "") + alert
    }

    private fun TrackedObjectDepth?.trustedPresentationDistanceM(): Double? = this?.takeIf {
        it.source.metric && it.confidence.hardGate > 0f && it.confidence.freshnessQuality > 0f
    }?.riskDistanceM?.takeIf { it.isFinite() && it > 0f }?.toDouble()
}

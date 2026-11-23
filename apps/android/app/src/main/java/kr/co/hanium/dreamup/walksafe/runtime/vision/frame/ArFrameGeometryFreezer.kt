package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.runtime.vision.advisory.*
import kr.co.hanium.dreamup.walksafe.depth.FrozenImageToTextureCoordinateMapper
import android.graphics.RectF
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.ProximityDepthDisplay
import kr.co.hanium.dreamup.walksafe.depth.ImageSize
import kr.co.hanium.dreamup.walksafe.depth.Point2
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.navigation.FrozenImageToDepthTransform
import kr.co.hanium.dreamup.walksafe.DebugBboxOverlayView
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualTrackingStatus
import kr.co.hanium.dreamup.walksafe.navigation.CurrentTrackedFrameEvidence
import kr.co.hanium.dreamup.walksafe.navigation.TactileSnapshotFrameResult
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot

internal class ArFrameGeometryFreezer(private val elapsedRealtimeMs: () -> Long,
    private val viewportSize: () -> ImageSize,
    private val percent: (Float) -> String,
    private val geometryVersion: () -> Long = { 0L },
) {
    private val screenMapping = ScreenCenterWarningGate()
    fun screenCenterAllows(output: TrackedObjectDepth): Boolean = screenMapping.allows(output.frameId,
        output.bboxNorm, surfaceWidth, surfaceHeight, geometryVersion(), elapsedRealtimeMs())

    fun mappedCapturedRect(frameId: Long, box: RectNorm): RectNorm? = screenMapping.mappedRect(frameId,
        box, surfaceWidth, surfaceHeight, geometryVersion(), elapsedRealtimeMs())
    private val surfaceWidth get() = viewportSize().width
    private val surfaceHeight get() = viewportSize().height

    /** Freezes the current ARCore image-to-depth transform; the Frame is never retained. */
    fun createFrozenDepthMapper(
        frame: Frame,
        frameId: Long,
        imageWidth: Int,
        imageHeight: Int,
        snapshot: DepthFrameSnapshot,
        allowMissingDepth: Boolean = false,
    ): FrozenImageToTextureCoordinateMapper? {
        if (imageWidth <= 0 || imageHeight <= 0) return null
        val viewBasis = FloatArray(6)
        try {
            frame.transformCoordinates2d(Coordinates2d.IMAGE_NORMALIZED,
                floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), Coordinates2d.VIEW, viewBasis)
            screenMapping.capture(frameId, viewBasis, surfaceWidth, surfaceHeight,
                geometryVersion(), elapsedRealtimeMs())
        } catch (_: RuntimeException) { /* no mapping means no screen-qualified speech */ }
        val depthSize = when {
            snapshot.rawDepth != null -> ImageSize(snapshot.rawDepth.width, snapshot.rawDepth.height)
            snapshot.fullDepth != null -> ImageSize(snapshot.fullDepth.width, snapshot.fullDepth.height)
            // The mapper returns normalized UVs. With no depth samples this neutral size permits
            // current geometry validation only; it does not create pixels or reuse an old mapping.
            allowMissingDepth -> ImageSize(1, 1)
            else -> return null
        }
        if (depthSize.width <= 0 || depthSize.height <= 0) return null
        val input = floatArrayOf(
            0f, 0f,
            imageWidth.toFloat(), 0f,
            0f, imageHeight.toFloat(),
            imageWidth.toFloat(), imageHeight.toFloat(),
            imageWidth / 2f, imageHeight / 2f,
        )
        val output = FloatArray(input.size)
        return try {
            frame.transformCoordinates2d(
                Coordinates2d.IMAGE_PIXELS,
                input,
                Coordinates2d.TEXTURE_NORMALIZED,
                output,
            )
            val points = output.toList().chunked(2).map { values -> Point2(values[0], values[1]) }
            val transform = FrozenImageToDepthTransform.create(
                frameId = frameId,
                mappedCorners = points.take(4),
                mappedCenter = points[4],
            ) ?: return null
            FrozenImageToTextureCoordinateMapper(
                frameId = frameId,
                transform = transform,
                depthSize = depthSize,
            )
        } catch (_: RuntimeException) {
            null
        }
    }

    private inline fun <T> RectNorm.mapViewRect(frame: Frame, imageWidth: Int, imageHeight: Int,
        mapped: (left: Float, top: Float, right: Float, bottom: Float) -> T,
    ): T? {
        if (imageWidth <= 0 || imageHeight <= 0) return null
        val left = x.coerceIn(0f, 1f) * imageWidth
        val top = y.coerceIn(0f, 1f) * imageHeight
        val right = (x + width).coerceIn(0f, 1f) * imageWidth
        val bottom = (y + height).coerceIn(0f, 1f) * imageHeight
        val imageCorners = floatArrayOf(
            left, top,
            right, top,
            right, bottom,
            left, bottom,
        )
        val viewCorners = FloatArray(imageCorners.size)
        return try {
            frame.transformCoordinates2d(
                Coordinates2d.IMAGE_PIXELS,
                imageCorners,
                Coordinates2d.VIEW,
                viewCorners,
            )
            if (viewCorners.any { !it.isFinite() }) return null
            val xs = floatArrayOf(viewCorners[0], viewCorners[2], viewCorners[4], viewCorners[6])
            val ys = floatArrayOf(viewCorners[1], viewCorners[3], viewCorners[5], viewCorners[7])
            val maxWidth = surfaceWidth.takeIf { it > 0 }?.toFloat() ?: return null
            val maxHeight = surfaceHeight.takeIf { it > 0 }?.toFloat() ?: return null
            val mappedLeft = xs.minOrNull()?.coerceIn(0f, maxWidth) ?: return null
            val mappedTop = ys.minOrNull()?.coerceIn(0f, maxHeight) ?: return null
            val mappedRight = xs.maxOrNull()?.coerceIn(mappedLeft, maxWidth) ?: return null
            val mappedBottom = ys.maxOrNull()?.coerceIn(mappedTop, maxHeight) ?: return null
            mapped(mappedLeft, mappedTop, mappedRight, mappedBottom)
        } catch (_: RuntimeException) {
            null
        }
    }

    fun buildDebugOverlayBoxes(
        frame: Frame,
        detections: List<DetectionCandidate>,
        bestOutput: TrackedObjectDepth?,
        imageWidth: Int?,
        imageHeight: Int?,
        capturedAtElapsedRealtimeMs: Long? = null,
    ): List<DebugBboxOverlayView.DebugOverlayBox> {
        if (imageWidth == null || imageHeight == null) {
            return emptyList()
        }
        val mappedDetectionBoxes = detections
            .sortedByDescending { it.detectionConfidence }
            .take(MAX_OVERLAY_DETECTION_BOXES)
            .mapNotNull { detection ->
                val rect = detection.bboxNorm.mapViewRect(frame, imageWidth, imageHeight, ::RectF)
                    ?: return@mapNotNull null
                DebugBboxOverlayView.DebugOverlayBox(
                    rectPx = rect,
                    label = "${detection.className} ${percent(detection.detectionConfidence)}",
                    best = false,
                    className = detection.className,
                )
            }
        val bestBox = bestOutput?.let { output ->
            output.bboxNorm.mapViewRect(frame, imageWidth, imageHeight, ::RectF)?.let { rect ->
                DebugBboxOverlayView.DebugOverlayBox(
                    rectPx = rect,
                    label = ProximityDepthDisplay.labelFor(output, capturedAtElapsedRealtimeMs, elapsedRealtimeMs()),
                    best = true,
                    className = output.className,
                    trackKey = output.trackId,
                )
            }
        }
        val boxes = if (bestBox == null) mappedDetectionBoxes else listOf(bestBox) +
            mappedDetectionBoxes.filterNot { it.className == bestBox.className && it.rectPx == bestBox.rectPx }
        return boxes
    }
    /** Map already computed outputs on the owning GL callback; no extra inference or depth sampling. */
    fun recognitionFrame(frame: Frame, detection: DetectionSnapshot, frozen: TactileSnapshotFrameResult?,
        current: CurrentTrackedFrameEvidence?, outputs: List<TrackedObjectDepth>,
        trackedWidth: Int?, trackedHeight: Int?, capturedAtMs: Long, allowBoxes: Boolean,
    ): GuidanceRecognitionDisplay.Frame {
        val evidence = requireNotNull(detection.frameEvidence)
        val nowMs = elapsedRealtimeMs()
        val tracked = current?.observation?.takeIf {
            it.sourceKey == evidence.visualFrameKey && it.targetKey.frameId == frame.timestamp &&
                it.isFreshAt(nowMs)
        }
        // The frozen coordinator passes the original candidate list through unchanged. A list
        // rebuilt or reordered by any other consumer is not the owner of these output indices.
        val captureOutputs = frozen?.takeIf {
            allowBoxes && !detection.partial && it.depthProcessingAttempted && it.matchedEvidence === evidence &&
                it.depthDetections === detection.detections && evidence.depthMapper?.frameId == evidence.frameId &&
                evidence.depthSnapshot.frameTimestampNs == evidence.frameId &&
                detection.frameTimestampMs == evidence.frameTimestampMs
        }?.guidance?.outputs.orEmpty()
        val trackedCandidates = tracked?.observations.orEmpty().filter { it.status == VisualTrackingStatus.TRACKED }
        val trackedByIndex = trackedCandidates.associateBy { it.sourceIndex }
        val indices = if (trackedCandidates.isEmpty()) detection.detections.indices.toList()
            else trackedCandidates.map { it.sourceIndex }
        val currentItems = mutableListOf<GuidanceRecognitionDisplay.Item>()
        val historicalItems = mutableListOf<GuidanceRecognitionDisplay.Item>()
        val unmeasuredItems = mutableListOf<GuidanceRecognitionDisplay.Item>()
        val validUntilMs = capturedAtMs + GuidanceRecognitionDisplay.MAX_AGE_MS
        fun mapped(rect: RectNorm, width: Int?, height: Int?): RectNorm? {
            if (width == null || height == null || !allowBoxes) return null
            if (!rect.x.isFinite() || !rect.y.isFinite() || !rect.width.isFinite() || !rect.height.isFinite() ||
                rect.width <= 0f || rect.height <= 0f) return null
            return rect.mapViewRect(frame, width, height) { l, t, r, b ->
                if (r > l && b > t) RectNorm(l, t, r - l, b - t) else null
            }
        }
        for (index in indices.sortedByDescending { detection.detections[it].detectionConfidence }) {
            val original = detection.detections[index]
            val trackedGeometry = trackedByIndex[index]?.geometry
            val liveAt = tracked?.targetKey?.capturedAtElapsedRealtimeMs
            val live = if (trackedGeometry != null && tracked != null && liveAt != null) {
                boundRecognitionOutput(outputs, tracked.targetKey.frameId, tracked.timestampMs, index, trackedGeometry)
                    ?.takeIf {
                        it.depthAvailability == DepthAvailability.MEASURED && it.confidence.hardGate > 0f &&
                            it.confidence.freshnessQuality > 0f &&
                            ProximityDepthDisplay.remainingMs(it, liveAt, nowMs) != null
                    }
            } else null
            if (live != null && liveAt != null) {
                currentItems += GuidanceRecognitionDisplay.item(live.className, live.detectionConfidence,
                    mapped(live.bboxNorm, trackedWidth, trackedHeight), liveAt, live, validUntilMs = validUntilMs)
                if (currentItems.size == GuidanceRecognitionDisplay.MAX_BOXES) break
                continue
            }
            val historical = if (historicalItems.size < GuidanceRecognitionDisplay.MAX_BOXES) {
                boundRecognitionOutput(captureOutputs, evidence.frameId, evidence.frameTimestampMs, index, original)?.let { output ->
                    GuidanceRecognitionDisplay.captureDistanceUntil(output, capturedAtMs, nowMs)?.let { deadline ->
                        mapped(output.bboxNorm, detection.imageWidth, detection.imageHeight)?.let { rect ->
                            GuidanceRecognitionDisplay.captureItem(output, rect, capturedAtMs, deadline)
                        }
                    }
                }
            } else null
            if (historical != null) {
                historicalItems += historical
                continue
            }
            if (unmeasuredItems.size == GuidanceRecognitionDisplay.MAX_BOXES) continue
            val chosen = trackedGeometry ?: original
            val rect = if (trackedGeometry == null) mapped(chosen.bboxNorm, detection.imageWidth, detection.imageHeight)
                else mapped(chosen.bboxNorm, trackedWidth, trackedHeight)
            unmeasuredItems += GuidanceRecognitionDisplay.item(chosen.className, chosen.detectionConfidence,
                rect, capturedAtMs)
        }
        val items = (currentItems + historicalItems + unmeasuredItems).take(GuidanceRecognitionDisplay.MAX_BOXES)
        val note = when {
            trackedCandidates.isEmpty() -> "최근 감지 프레임 · 현재 위치 추적 아님"
            items.any { it.distanceDisclaimer.isNotEmpty() } ->
                "현재 추적 영역 또는 최근 촬영 영역 · 촬영 당시 거리는 현재 경고 판단 아님"
            else -> "현재 추적 영역 · 숫자는 위험 판단에 사용된 거리"
        }
        return GuidanceRecognitionDisplay.Frame(capturedAtMs, detection.detections.size, items, note)
    }

    /** Source-frame boxes with optional display-only surface ranges, never tracked objects. */
    fun appendAdvisory(primary: GuidanceRecognitionDisplay.Frame, frame: Frame, result: AdvisoryResult): GuidanceRecognitionDisplay.Frame {
        val capture = result.capture
        val w = capture.sensorWidth
        val h = capture.sensorHeight
        val turns = capture.owner.turns
        val items = result.boxes.asSequence().mapNotNull { box ->
            val rect = box.sensorRect(if (turns % 2 == 0) w else h, if (turns % 2 == 0) h else w, turns)
            rect.mapViewRect(frame, w, h) { l, t, r, b ->
                if (r > l && b > t) DonorAdvisory.displayItem(box, RectNorm(l, t, r - l, b - t),
                    capture.capturedAt, result.surfaceRanges[box]) else null
            }
        }.take(GuidanceRecognitionDisplay.MAX_BOXES).toList()
        return primary.withAdvisory(items)
    }

    private companion object { const val MAX_OVERLAY_DETECTION_BOXES = 5 }
}



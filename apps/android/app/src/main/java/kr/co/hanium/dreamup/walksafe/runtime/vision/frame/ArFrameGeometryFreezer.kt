package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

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
import kr.co.hanium.dreamup.walksafe.navigation.TactileSnapshotFrameResult
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot

internal class ArFrameGeometryFreezer(private val elapsedRealtimeMs: () -> Long,
    private val viewportSize: () -> ImageSize,
    private val percent: (Float) -> String,
    private val geometryVersion: () -> Long = { 0L },
) {
    private val screenMapping = ScreenCenterWarningGate()

    fun screenCenterAllows(output: TrackedObjectDepth): Boolean {
        val viewport = viewportSize()
        return screenMapping.allows(output.frameId, output.bboxNorm, viewport.width, viewport.height,
            geometryVersion(), elapsedRealtimeMs())
    }

    fun normalizedCapturedViewportRect(frameId: Long, box: RectNorm): RectNorm? {
        val viewport = viewportSize()
        val rect = screenMapping.mappedRect(frameId, box, viewport.width, viewport.height,
            geometryVersion(), elapsedRealtimeMs()) ?: return null
        return RectNorm(rect.x / viewport.width, rect.y / viewport.height,
            rect.width / viewport.width, rect.height / viewport.height)
    }

    /** Called once for the qualified CPU image while its native frame is still owned. */
    fun captureScreenMapping(frame: Frame, frameId: Long, capturedAtMs: Long, geometry: Long) {
        val viewport = viewportSize()
        if (frameId != frame.timestamp || geometryVersion() != geometry ||
            viewport.width <= 0 || viewport.height <= 0) return
        val viewBasis = FloatArray(6)
        try {
            frame.transformCoordinates2d(Coordinates2d.IMAGE_NORMALIZED,
                floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), Coordinates2d.VIEW, viewBasis)
            if (geometryVersion() == geometry && viewportSize() == viewport) {
                screenMapping.capture(frameId, viewBasis, viewport.width, viewport.height, geometry, capturedAtMs)
            }
        } catch (_: RuntimeException) {
            // Missing capture geometry cannot qualify warning speech or a warning overlay.
        }
    }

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

    private fun RectNorm.toViewRect(frame: Frame, imageWidth: Int, imageHeight: Int): RectF? {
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
            RectF(mappedLeft, mappedTop, mappedRight, mappedBottom)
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
        displayOnly: List<DetectionCandidate> = emptyList(),
    ): List<DebugBboxOverlayView.DebugOverlayBox> {
        if (imageWidth == null || imageHeight == null) {
            return emptyList()
        }
        val mappedDetectionBoxes = availableDisplayRows(detections, displayOnly, MAX_OVERLAY_DETECTION_BOXES)
            .mapNotNull { detection ->
                val rect = detection.bboxNorm.toViewRect(frame, imageWidth, imageHeight) ?: return@mapNotNull null
                DebugBboxOverlayView.DebugOverlayBox(
                    rectPx = rect,
                    label = "${detection.className} ${percent(detection.detectionConfidence)}",
                    best = false,
                    className = detection.className,
                )
            }
        val bestBox = bestOutput?.let { output ->
            output.bboxNorm.toViewRect(frame, imageWidth, imageHeight)?.let { rect ->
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
    fun recognitionFrame(frame: Frame, detections: List<DetectionCandidate>, outputs: List<TrackedObjectDepth>,
        imageWidth: Int?, imageHeight: Int?, capturedAtMs: Long, depthCapturedAtMs: Long,
        completed: Boolean, note: String, displayOnly: List<DetectionCandidate> = emptyList(),
        detection: DetectionSnapshot? = null, frozen: TactileSnapshotFrameResult? = null,
        estimatedSource: DetectionSnapshot? = null, estimates: Map<Int, Float> = emptyMap(),
        original: DetectionSnapshot? = null, originalOutputs: List<TrackedObjectDepth> = emptyList(),
    ): GuidanceRecognitionDisplay.Frame {
        val items = mutableListOf<GuidanceRecognitionDisplay.Item>()
        val now = elapsedRealtimeMs()
        val estimatedAt = estimatedSource?.capturedAtElapsedRealtimeMs?.takeIf {
            now - it in 0L..GuidanceRecognitionDisplay.DISTANCE_MAX_AGE_MS
        }
        val usedEstimates = if (estimates.isEmpty()) null else mutableSetOf<Int>()
        fun mapped(rect: RectNorm): RectNorm? {
            val width = imageWidth ?: return null
            val height = imageHeight ?: return null
            val view = rect.toViewRect(frame, width, height) ?: return null
            return RectNorm(view.left, view.top, view.width(), view.height())
        }
        // Every distance uses its own output geometry. Never attach a distance by class name alone.
        val current = outputs.filter { it.frameId == frame.timestamp }.take(GuidanceRecognitionDisplay.MAX_BOXES)
        current.forEach { output ->
            val item = GuidanceRecognitionDisplay.item(output.className, output.detectionConfidence,
                mapped(output.bboxNorm), depthCapturedAtMs, output,
                validUntilMs = minOf(capturedAtMs, depthCapturedAtMs) + GuidanceRecognitionDisplay.MAX_AGE_MS)
            val measured = GuidanceRecognitionDisplay.withCapturedDistance(item, output, depthCapturedAtMs)
            val index = output.sourceDetectionIndex
            val estimate = if (estimatedSource === detection && index != null) estimates[index] else null
            if (index != null && estimate != null) usedEstimates?.add(index)
            items += if (estimate != null && estimatedAt != null && !measured.hasDistance(now))
                GuidanceRecognitionDisplay.withDisplayDistance(measured, estimate, estimatedAt) else measured
        }
        val evidence = detection?.frameEvidence
        if (detection != null && !detection.partial && evidence != null && evidence.frameId == detection.captureFrameId &&
            evidence.frameTimestampMs == detection.frameTimestampMs && evidence.depthMapper?.frameId == evidence.frameId &&
            evidence.depthSnapshot.frameTimestampNs == evidence.frameId && capturedAtMs == detection.capturedAtElapsedRealtimeMs &&
            frozen?.matchedEvidence === evidence && frozen.depthProcessingAttempted &&
            frozen.depthDetections === detection.detections
        ) {
            for (output in frozen.guidance.outputs) {
                if (items.size >= GuidanceRecognitionDisplay.MAX_BOXES && current.none {
                        it.sourceDetectionIndex == output.sourceDetectionIndex }) continue
                val index = output.sourceDetectionIndex ?: continue
                if (detection.detections.getOrNull(index) == null) continue
                if (output.frameId != evidence.frameId || output.timestampMs != evidence.frameTimestampMs) continue
                val currentIndex = current.indexOfFirst { it.sourceDetectionIndex == index }
                if (currentIndex >= 0 && items[currentIndex].distanceCapturedAtMs != null) continue
                // Coordinates belong to the original image; do not draw them on a later image.
                val rect = if (evidence.frameId == frame.timestamp) mapped(output.bboxNorm) else null
                val row = GuidanceRecognitionDisplay.item(output.className, output.detectionConfidence,
                    rect, capturedAtMs, output = output)
                val measured = GuidanceRecognitionDisplay.withCapturedDistance(row, output, capturedAtMs)
                if (measured.distanceCapturedAtMs != null && measured.hasDistance(now)) {
                    if (estimatedSource === detection) usedEstimates?.add(index)
                    if (currentIndex >= 0) {
                        val live = items[currentIndex]
                        items[currentIndex] = GuidanceRecognitionDisplay.withDisplayDistance(live,
                            requireNotNull(measured.distanceM), requireNotNull(measured.distanceCapturedAtMs),
                            measured.distanceKind)
                    } else items += measured
                } else if (currentIndex < 0) {
                    val until = GuidanceRecognitionDisplay.captureDistanceUntil(output, capturedAtMs, now) ?: continue
                    if (estimatedSource === detection) usedEstimates?.add(index)
                    items += GuidanceRecognitionDisplay.captureItem(output, rect, capturedAtMs, until)
                }
            }
        }
        val originalAt = original?.capturedAtElapsedRealtimeMs
        val originalEvidence = original?.frameEvidence
        if (original != null && !original.partial && originalAt != null &&
            now - originalAt in 0L..GuidanceRecognitionDisplay.DISTANCE_MAX_AGE_MS &&
            originalEvidence != null && originalEvidence.frameId == original.captureFrameId &&
            originalEvidence.geometryVersion == geometryVersion()
        ) for (output in originalOutputs) {
            val index = output.sourceDetectionIndex ?: continue
            if (original.detections.getOrNull(index) == null || output.frameId != originalEvidence.frameId ||
                output.timestampMs != originalEvidence.frameTimestampMs) continue
            val currentIndex = if (original === detection) current.indexOfFirst { it.sourceDetectionIndex == index } else -1
            if ((currentIndex >= 0 && items[currentIndex].distanceCapturedAtMs != null) ||
                (currentIndex < 0 && items.size >= GuidanceRecognitionDisplay.MAX_BOXES) ||
                (estimatedSource === original && usedEstimates?.contains(index) == true)) continue
            if (original === detection && frozen?.guidance?.outputs?.any { it.sourceDetectionIndex == index } == true &&
                currentIndex < 0) continue
            val item = if (currentIndex >= 0) items[currentIndex] else GuidanceRecognitionDisplay.item(
                output.className, output.detectionConfidence, null, originalAt, output)
            val measured = GuidanceRecognitionDisplay.withCapturedDistance(item, output, originalAt)
            if (measured.distanceCapturedAtMs == null || !measured.hasDistance(now)) continue
            if (estimatedSource === original) usedEstimates?.add(index)
            if (currentIndex >= 0) items[currentIndex] = measured else items += measured
        }
        if (estimatedAt != null && estimatedSource != null) for ((index, meters) in estimates) {
            if (items.size >= GuidanceRecognitionDisplay.MAX_BOXES) break
            if (usedEstimates?.contains(index) == true) continue
            val candidate = estimatedSource.detections.getOrNull(index) ?: continue
            val rect = if (estimatedSource.captureFrameId == frame.timestamp) mapped(candidate.bboxNorm) else null
            val row = GuidanceRecognitionDisplay.item(candidate.className, candidate.detectionConfidence, rect, estimatedAt)
            items += GuidanceRecognitionDisplay.withDisplayDistance(row, meters, estimatedAt)
        }
        availableDisplayRows(detections, displayOnly, GuidanceRecognitionDisplay.MAX_BOXES - items.size, current)
            .forEach { detection ->
                items += GuidanceRecognitionDisplay.item(detection.className, detection.detectionConfidence,
                    mapped(detection.bboxNorm), capturedAtMs)
            }
        return GuidanceRecognitionDisplay.Frame(capturedAtMs, if (completed) detections.size + displayOnly.size else null,
            items.toList(), note)
    }

    private companion object { const val MAX_OVERLAY_DETECTION_BOXES = 5 }
}



package kr.co.hanium.dreamup.walksafe.depth

import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import kotlin.math.abs
import kr.co.hanium.dreamup.walksafe.inference.ObstacleLabels
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.ArFrameGeometryFreezer
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import org.json.JSONArray
import org.json.JSONObject

/** Same-size recorded image and viewport. Native ARCore transforms are outside this replay. */
private class ImageSizedViewFrame(private val capture: Long) : Frame() {
    override fun getTimestamp() = capture
    override fun transformCoordinates2d(inputCoordinates: Coordinates2d, input: FloatArray,
        outputCoordinates: Coordinates2d, output: FloatArray) {
        require(inputCoordinates == Coordinates2d.IMAGE_PIXELS && outputCoordinates == Coordinates2d.VIEW)
        input.copyInto(output)
    }
}

internal fun recordedRecognitionRows(
    frameId: Long, nowMs: Long, width: Int, height: Int,
    detections: List<DetectionCandidate>, outputs: List<TrackedObjectDepth>,
): JSONArray {
    val geometry = ArFrameGeometryFreezer({ nowMs }, { ImageSize(width, height) }, Float::toString)
    val frame = geometry.recognitionFrame(ImageSizedViewFrame(frameId), detections, outputs,
        width, height, nowMs, nowMs, true, "녹화 재생")
    val current = outputs.filter { it.frameId == frameId }.take(GuidanceRecognitionDisplay.MAX_BOXES)
    return JSONArray(frame.items.mapIndexed { index, item ->
        val output = current.getOrNull(index)
        val sourceIndex = if (output != null) {
            check(item.name == ObstacleLabels.labelFor(output.className) && item.score == output.detectionConfidence)
            output.sourceDetectionIndex
        } else {
            // Untracked detection fallback. Its geometry also comes from this captured image.
            val rect = requireNotNull(item.rect)
            detections.indexOfFirst { detection ->
                val box = detection.bboxNorm
                item.name == ObstacleLabels.labelFor(detection.className) && item.score == detection.detectionConfidence &&
                    abs(rect.x - box.x * width) < .01f && abs(rect.y - box.y * height) < .01f &&
                    abs(rect.width - box.width * width) < .01f && abs(rect.height - box.height * height) < .01f
            }.takeIf { it >= 0 }
        }
        JSONObject().apply {
            put("sourceIndex", sourceIndex)
            put("name", item.name)
            put("score", item.score)
            put("distanceM", item.distanceM)
            put("distanceKind", item.distanceKind)
            put("validForMs", item.validUntilMs - nowMs)
            put("distanceValidForMs", item.distanceUntilMs?.minus(nowMs))
            put("label", item.label(nowMs))
        }
    })
}

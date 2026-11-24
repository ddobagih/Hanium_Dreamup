package kr.co.hanium.dreamup.walksafe.runtime.vision

import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.bboxIoU
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask

/** Diagnostic-only association. No ID, count or geometry is fed back into warnings or UI. */
internal class ObstacleRecognitionLog(private val sink: (String) -> Unit, private val camera: String) {
    private data class Detection(val box: RectNorm, val label: String?, val classId: Int?, val score: Float)
    private data class Track(val detection: Detection, val id: Long, val count: Int, val firstAtMs: Long)

    private var previousScope: Any? = null
    private var previousFrame = 0L
    private var previousAtMs = 0L
    private var previous = emptyList<Track>()
    private var nextId = 0L

    fun yolo(scope: Any, frameId: Long, atMs: Long, detections: List<DetectionCandidate>) =
        record(scope, frameId, atMs, "YOLO", detections) {
            Detection(it.bboxNorm, it.className, it.rawYoloClassId, it.detectionConfidence)
        }

    fun fastSam(scope: Any, token: FastSamFrameToken, masks: List<InstanceMask>) {
        record(scope, token.frameId, token.capturedElapsedNs / 1_000_000L, "FASTSAM", masks) {
            val x = it.maskLeft().toFloat() / token.width
            val y = it.maskTop().toFloat() / token.height
            val width = (it.maskRightExclusive() - it.maskLeft()).toFloat() / token.width
            val height = (it.maskBottomExclusive() - it.maskTop()).toFloat() / token.height
            Detection(RectNorm(x, y, width, height), null, null, it.score())
        }
    }

    @Synchronized
    private fun <T> record(scope: Any, frameId: Long, atMs: Long, model: String, detections: List<T>,
        read: (T) -> Detection) {
        if (frameId <= 0 || atMs < 0 || (scope == previousScope &&
                (frameId <= previousFrame || atMs < previousAtMs))) return
        val old = if (scope == previousScope && atMs - previousAtMs <= MAX_GAP_MS) previous else emptyList()
        val current = detections.map(read)
        val matches = IntArray(current.size) { -1 }
        val claims = IntArray(old.size)
        for (i in current.indices) {
            val detection = current[i]
            for (j in old.indices) {
                val prior = old[j].detection
                if (detection.label != prior.label || detection.classId != prior.classId ||
                    !(bboxIoU(detection.box, prior.box) >= MIN_IOU)) continue
                claims[j]++
                matches[i] = if (matches[i] == -1) j else -2
            }
        }
        previousScope = scope
        previousFrame = frameId
        previousAtMs = atMs
        previous = current.mapIndexed { index, detection ->
            val match = matches[index]
            val prior = if (match >= 0 && claims[match] == 1) old[match] else null
            val track = Track(detection, prior?.id ?: ++nextId, (prior?.count ?: 0) + 1, prior?.firstAtMs ?: atMs)
            val objectKey = if (detection.label == null) "mask_index=$index" else
                "index=$index class=${detection.label} class_id=${detection.classId ?: "-"}"
            sink("model=$model stage=detection camera=$camera frame=$frameId $objectKey " +
                "streak_id=${track.id} consecutive_frames=${track.count} consecutive_ms=${atMs - track.firstAtMs} " +
                "model_score=${detection.score}" + if (camera == "CAMERAX") " depth_confidence=-" else "")
            track
        }
    }

    private companion object {
        const val MIN_IOU = .50f
        const val MAX_GAP_MS = 5_000L
    }
}

/** The warning's computed object score, not a model probability or a raw pixel score. */
internal fun TrackedObjectDepth?.loggedDistanceConfidence(): Float? = this?.takeIf {
    it.source.metric && it.depthAvailability == DepthAvailability.MEASURED &&
        it.riskDistanceM?.let { distance -> distance.isFinite() && distance > 0f } == true
}?.confidence?.finalScore?.takeIf(Float::isFinite)

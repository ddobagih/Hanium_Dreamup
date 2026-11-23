package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.sameAssociationClass

/** Call with outputs from this current frame only; a class label alone never binds a distance. */
internal fun hasRepresentedDetection(detection: DetectionCandidate, current: List<TrackedObjectDepth>): Boolean =
    current.any { output -> output.bboxNorm == detection.bboxNorm &&
        sameAssociationClass(output.className, detection.className) }

/** Fill from ordinary recognition rows first, then use any remaining screen slots for RGB-only boxes. */
internal fun availableDisplayRows(detections: List<DetectionCandidate>, displayOnly: List<DetectionCandidate>,
    remaining: Int, current: List<TrackedObjectDepth> = emptyList()): List<DetectionCandidate> {
    fun preferred(rows: List<DetectionCandidate>, limit: Int) = rows.asSequence()
        .filterNot { hasRepresentedDetection(it, current) }
        .sortedByDescending { it.detectionConfidence }.take(limit).toList()
    val normal = preferred(detections, remaining)
    return if (normal.size == remaining || displayOnly.isEmpty()) normal
    else normal + preferred(displayOnly, remaining - normal.size)
}

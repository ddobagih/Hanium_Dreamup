package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.sameAssociationClass

/** The index must be unique within its producing frame. Never infer it from a box or class. */
internal fun boundRecognitionOutput(
    outputs: List<TrackedObjectDepth>,
    frameId: Long,
    timestampMs: Long,
    sourceIndex: Int,
    candidate: DetectionCandidate,
): TrackedObjectDepth? = outputs.singleOrNull {
    it.frameId == frameId && it.timestampMs == timestampMs && it.sourceDetectionIndex == sourceIndex
}?.takeIf { sameAssociationClass(it.className, candidate.className) }

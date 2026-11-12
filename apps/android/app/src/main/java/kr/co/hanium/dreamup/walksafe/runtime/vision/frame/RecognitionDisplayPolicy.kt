package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.sameAssociationClass

/** Call with outputs from this current frame only; a class label alone never binds a distance. */
internal fun hasRepresentedDetection(detection: DetectionCandidate, current: List<TrackedObjectDepth>): Boolean =
    current.any { output -> output.bboxNorm == detection.bboxNorm &&
        sameAssociationClass(output.className, detection.className) }

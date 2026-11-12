package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.depth.*
import org.junit.Assert.*
import org.junit.Test

class RecognitionDisplayPolicyTest {
    private val detection = DetectionCandidate("car", .9f, RectNorm(.2f, .2f, .3f, .4f))
    private fun output(): TrackedObjectDepth {
        val geometry = MaskPolygonExtractor().extract(detection)
        val tracker = ObjectTracker()
        return ObjectDepthEstimator(tracker = tracker).estimateUnavailable(ObjectDepthInput(1L, 1L,
            geometry, tracker.update(listOf(geometry), 1L).single(),
            LetterboxCoordinateMapper(ModelInputTransform(100, 100, 100, 100, 1f, 0f, 0f), ImageSize(100, 100))))
    }
    @Test fun compatibleVehicleNameChangeAtTheSameBoxDoesNotAddASecondObject() {
        assertTrue(hasRepresentedDetection(detection.copy(className = "bus"), listOf(output())))
        assertTrue(hasRepresentedDetection(detection.copy(className = "passenger_car"), listOf(output())))
    }
    @Test fun adjacentVehicleAndUnrelatedClassAreNotCollapsedByNameOrPositionAlone() {
        assertFalse(hasRepresentedDetection(detection.copy(bboxNorm = RectNorm(.6f, .2f, .3f, .4f)), listOf(output())))
        assertFalse(hasRepresentedDetection(detection.copy(className = "person"), listOf(output())))
    }
}

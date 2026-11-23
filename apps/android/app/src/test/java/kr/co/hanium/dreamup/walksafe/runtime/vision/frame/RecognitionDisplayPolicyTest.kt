package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.depth.*
import org.junit.Assert.*
import org.junit.Test

class RecognitionDisplayPolicyTest {
    @Test fun ordinaryRowsAndTheirDistanceKeepTheirFiveScreenSlots() {
        val regular = (0 until 5).map { index -> DetectionCandidate("truck", .3f + .04f * index,
            RectNorm(.05f * index, .2f, .08f, .2f)) }
        val edge = DetectionCandidate("passenger_car", .99f, RectNorm(.92f,.2f,.08f,.2f))
        assertEquals(regular.reversed(), availableDisplayRows(regular, listOf(edge), 5))
        assertEquals(regular.take(3).reversed() + edge, availableDisplayRows(regular.take(3), listOf(edge), 4))
        assertEquals(emptyList<DetectionCandidate>(), availableDisplayRows(regular,listOf(edge),0))
        val current = listOf(output())
        assertEquals(listOf(edge), availableDisplayRows(listOf(detection),listOf(edge,detection),2,current))
    }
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

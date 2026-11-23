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
    @Test fun sameClassAndEvenSameBoxDoNotBindWithoutTheExactSourceIndex() {
        val first = output().copy(sourceDetectionIndex = 0)
        val second = first.copy(sourceDetectionIndex = 1, trackId = "second")
        assertSame(second, boundRecognitionOutput(listOf(first, second), 1L, 1L, 1, detection))
        assertNull(boundRecognitionOutput(listOf(first), 1L, 1L, 1, detection))
        assertNull(boundRecognitionOutput(listOf(first.copy(sourceDetectionIndex = null)), 1L, 1L, 0, detection))
    }
    @Test fun frameTimestampClassAndUniqueOwnerAreRequired() {
        val first = output().copy(sourceDetectionIndex = 0)
        assertSame(first, boundRecognitionOutput(listOf(first), 1L, 1L, 0, detection.copy(className = "bus")))
        assertNull(boundRecognitionOutput(listOf(first), 2L, 1L, 0, detection))
        assertNull(boundRecognitionOutput(listOf(first), 1L, 2L, 0, detection))
        assertNull(boundRecognitionOutput(listOf(first), 1L, 1L, 0, detection.copy(className = "person")))
        assertNull(boundRecognitionOutput(listOf(first, first.copy(trackId = "other")), 1L, 1L, 0, detection))
    }
}

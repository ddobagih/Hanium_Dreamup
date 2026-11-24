package kr.co.hanium.dreamup.walksafe.runtime.vision

import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthConfidenceBreakdown
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.feedback.delivery.deliveryRiskOutput
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.FastSamDecoder
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ObstacleRecognitionLogTest {
    private val lines = mutableListOf<String>()
    private val yolo = ObstacleRecognitionLog({ lines.add(it) }, "AR")
    private val chair = DetectionCandidate("chair", .9f, RectNorm(.1f, .2f, .2f, .2f), rawYoloClassId = 8)
    private val otherChair = chair.copy(bboxNorm = chair.bboxNorm.copy(x = .6f))

    @Test fun streakFollowsTheObjectNotItsIndexAndRestartsAfterAMiss() {
        yolo.yolo(1, 10, 100, listOf(chair, otherChair))
        yolo.yolo(1, 20, 325, listOf(otherChair, chair))
        yolo.yolo(1, 20, 325, listOf(otherChair, chair))
        yolo.yolo(1, 15, 200, emptyList())
        assertEquals(4, lines.size)
        assertEquals(field(0, "streak_id"), field(3, "streak_id"))
        assertEquals(field(1, "streak_id"), field(2, "streak_id"))
        assertNotEquals(field(2, "streak_id"), field(3, "streak_id"))
        assertEquals("1", field(3, "index"))
        assertEquals("chair", field(3, "class"))
        assertEquals("8", field(3, "class_id"))
        assertEquals("2", field(3, "consecutive_frames"))
        assertEquals("225", field(3, "consecutive_ms"))
        yolo.yolo(1, 30, 600, listOf(otherChair))
        yolo.yolo(1, 40, 900, listOf(chair, otherChair))
        assertEquals("1", field(5, "consecutive_frames"))
        assertNotEquals(field(3, "streak_id"), field(5, "streak_id"))
        assertEquals("4", field(6, "consecutive_frames"))
    }

    @Test fun ambiguityClassChangeAndCameraRetirementCannotExtendAStreak() {
        yolo.yolo(1, 1, 100, listOf(chair))
        yolo.yolo(1, 2, 200, listOf(chair, chair.copy(bboxNorm = chair.bboxNorm.copy(x = .12f))))
        yolo.yolo(1, 3, 300, listOf(chair))
        yolo.yolo(1, 4, 400, listOf(chair.copy(rawYoloClassId = 18)))
        yolo.yolo(2, 1, 500, listOf(chair.copy(rawYoloClassId = 18)))
        yolo.yolo(2, 2, 6_000, listOf(chair.copy(rawYoloClassId = 18)))
        assertEquals(List(7) { "1" }, lines.indices.map { field(it, "consecutive_frames") })
        assertEquals(7, lines.indices.map { field(it, "streak_id") }.toSet().size)
    }

    @Test fun fastSamCountsMaskCapturesEvenWithoutDepthAndDoesNotInventClass() {
        val logger = ObstacleRecognitionLog({ lines.add(it) }, "CAMERAX")
        val masks = listOf(decodedMask())
        logger.fastSam(1, token(10, 100), masks)
        logger.fastSam(1, token(20, 1_500), masks)
        logger.fastSam(1, token(30, 2_800), emptyList())
        logger.fastSam(1, token(40, 4_100), masks)
        assertEquals("FASTSAM", field(1, "model"))
        assertEquals("0", field(1, "mask_index"))
        assertEquals("2", field(1, "consecutive_frames"))
        assertEquals("1400", field(1, "consecutive_ms"))
        assertEquals("-", field(1, "depth_confidence"))
        assertNull(field(1, "class"))
        assertEquals("1", field(2, "consecutive_frames"))
    }

    @Test fun measuredScoreRetainsBelowThresholdAndZeroButNotPredictedOrMissingDepth() {
        val output = deliveryRiskOutput()
        for (score in listOf(0f, .42f, .50f)) {
            val measured = output.copy(confidence = DepthConfidenceBreakdown(score, 1f, 1f, 1f, 1f, 1f, 1f, 1f))
            assertEquals(score, measured.loggedDistanceConfidence()!!, .00001f)
            assertNull(measured.copy(riskDistanceM = null).loggedDistanceConfidence())
            assertNull(measured.copy(depthAvailability = DepthAvailability.PREDICTED).loggedDistanceConfidence())
        }
        assertNull(deliveryRiskOutput(qualitativeMode = true).loggedDistanceConfidence())
    }

    private fun field(index: Int, name: String) = lines[index].split(' ')
        .firstOrNull { it.startsWith("$name=") }?.substringAfter('=')

    private fun token(frame: Long, atMs: Long) = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA,
        1, frame, frame, frame, atMs * 1_000_000, "camera", 64, 64)

    private fun decodedMask(): InstanceMask {
        val n = FastSamDecoder.ANCHORS
        val detections = FloatArray(n * FastSamDecoder.CHANNELS)
        detections[0] = .5f; detections[n] = .5f; detections[2 * n] = .3f; detections[3 * n] = .3f
        detections[4 * n] = .9f; detections[5 * n] = 1f
        val proto = FastSamDecoder.PROTO_SIZE
        val prototypes = FloatArray(proto * proto * FastSamDecoder.MASK_CHANNELS) { 1f }
        return FastSamDecoder().decode(detections, prototypes, 64, 64).instances().single()
    }
}

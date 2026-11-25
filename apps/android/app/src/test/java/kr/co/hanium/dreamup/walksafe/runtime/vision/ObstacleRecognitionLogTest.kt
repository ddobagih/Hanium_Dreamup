package kr.co.hanium.dreamup.walksafe.runtime.vision

import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthConfidenceBreakdown
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.feedback.delivery.deliveryRiskOutput
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.FastSamDecoder
import kr.co.hanium.dreamup.walksafe.runtime.vision.unknown.walkingObstacleMasks
import org.junit.Assert.*
import org.junit.Test

class ObstacleRecognitionLogTest {
    @Test fun yoloStreaksFollowObjectsAcrossIndexSwapsButNotMissesAmbiguityOrCameraChanges() {
        val lines = mutableListOf<String>()
        val log = ObstacleRecognitionLog({ lines += it }, "AR")
        val chair = DetectionCandidate("chair", .9f, RectNorm(.1f, .2f, .2f, .2f), rawYoloClassId = 8)
        val other = chair.copy(bboxNorm = chair.bboxNorm.copy(x = .6f))
        log.yolo(1, 10, 100, listOf(chair, other))
        log.yolo(1, 20, 325, listOf(other, chair))
        log.yolo(1, 20, 325, emptyList()) // duplicated frame cannot reset both streaks
        log.yolo(1, 15, 230, emptyList())
        assertEquals(4, lines.size)
        assertEquals(lines[0].field("streak_id"), lines[3].field("streak_id"))
        assertEquals(lines[1].field("streak_id"), lines[2].field("streak_id"))
        assertEquals("8", lines[3].field("class_id"))
        assertEquals("2", lines[3].field("consecutive_frames"))
        assertEquals("225", lines[3].field("consecutive_ms"))
        log.yolo(1, 30, 600, listOf(other))
        log.yolo(1, 40, 900, listOf(chair, other))
        assertEquals("1", lines[5].field("consecutive_frames"))
        assertEquals("4", lines[6].field("consecutive_frames"))
        val ambiguous = chair.copy(bboxNorm = chair.bboxNorm.copy(x = .12f))
        log.yolo(1, 50, 1_000, listOf(chair, ambiguous))
        log.yolo(2, 1, 1_100, listOf(chair))
        log.yolo(2, 2, 6_101, listOf(chair))
        assertEquals(List(4) { "1" }, lines.drop(7).map { it.field("consecutive_frames") })
        assertEquals(4, lines.drop(7).map { it.field("streak_id") }.toSet().size)
    }

    @Test fun fastSamKeepsLowScoresForDecodingAndDiagnosticsButNotWalkingObstacles() {
        val channels = FastSamDecoder.ANCHORS
        val detections = FloatArray(channels * FastSamDecoder.CHANNELS)
        listOf(.25f, .26f, .40f, .41f).forEachIndexed { anchor, score ->
            detections[anchor] = .2f + .2f * anchor
            detections[channels + anchor] = .5f
            detections[2 * channels + anchor] = .12f
            detections[3 * channels + anchor] = .25f
            detections[4 * channels + anchor] = score
            detections[5 * channels + anchor] = 1f
        }
        val proto = FastSamDecoder.PROTO_SIZE
        val masks = FastSamDecoder().decode(detections,
            FloatArray(proto * proto * FastSamDecoder.MASK_CHANNELS) { 1f }, 64, 64).instances()
        assertEquals(setOf(.26f, .40f, .41f), masks.map { it.score() }.toSet())
        val walking = walkingObstacleMasks(masks)
        assertEquals(.41f, walking.single().score(), .00001f)
        assertSame(walking, walkingObstacleMasks(walking))
        val lines = mutableListOf<String>()
        val log = ObstacleRecognitionLog({ lines += it }, "AR")
        val token = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, 1, 10, 10, 10, 100_000_000,
            "camera", 64, 64)
        log.fastSam(1, token, masks)
        assertEquals(3, lines.size)
        assertEquals(setOf("0", "1", "2"), lines.map { it.field("mask_index") }.toSet())
        assertTrue(lines.all { it.field("class") == null && it.field("model") == "FASTSAM" })
    }

    @Test fun measuredConfidenceDistinguishesZeroFromMissingOrPredictedRanges() {
        val output = deliveryRiskOutput()
        for (score in listOf(0f, .42f, .50f)) {
            val measured = output.copy(confidence = DepthConfidenceBreakdown(score, 1f, 1f, 1f, 1f, 1f, 1f, 1f))
            assertEquals(score, measured.loggedDistanceConfidence()!!, .00001f)
            assertNull(measured.copy(riskDistanceM = null).loggedDistanceConfidence())
            assertNull(measured.copy(depthAvailability = DepthAvailability.PREDICTED).loggedDistanceConfidence())
        }
        assertNull(deliveryRiskOutput(qualitativeMode = true).loggedDistanceConfidence())
    }

    private fun String.field(name: String) = split(' ').firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
}

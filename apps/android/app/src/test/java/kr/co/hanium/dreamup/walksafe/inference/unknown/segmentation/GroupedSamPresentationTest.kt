package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation

import java.util.BitSet
import java.util.concurrent.Executor
import kr.co.hanium.dreamup.walksafe.depth.CameraImageProjection
import kr.co.hanium.dreamup.walksafe.depth.CameraPoseEvidence
import kr.co.hanium.dreamup.walksafe.depth.ConfidenceImage8
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.DepthImage16
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.RecognitionStageReason
import org.junit.Assert.*
import org.junit.Test

class GroupedSamPresentationTest {
    @Test fun groupedGeometryDoesNotNeedYoloOrDepthAndSurfaceNeedsExactRawConfidence() {
        val f = Fixture()
        fun display(capture: FrozenUnknownDepthCapture) = requireNotNull(
            GroupedSamAdapter.display(GroupedSamInput(capture, f.masks, emptyList())) { true })
        val missing = display(f.capture())
        val measured = display(f.capture(rawAt = f.cpuNs, confidenceAt = f.cpuNs))
        assertEquals(1, missing.count)
        assertEquals(f.token.frameId, missing.frameId)
        assertEquals(1, missing.rows.single().memberCount)
        assertFalse(missing.rows.single().overlapsNamed)
        assertNull(missing.rows.single().surfaceRangeM)
        assertEquals(missing.rows.single().sensorBox, measured.rows.single().sensorBox)
        assertEquals(1f, requireNotNull(measured.rows.single().surfaceRangeM), .01f)
        assertNull(display(f.capture(rawAt = f.cpuNs - 1, confidenceAt = f.cpuNs - 1)).rows.single().surfaceRangeM)
        assertNull(display(f.capture(rawAt = f.cpuNs, confidenceAt = f.cpuNs + 1)).rows.single().surfaceRangeM)
        assertNull(display(f.capture(rawAt = f.cpuNs, confidenceAt = f.cpuNs, confidence = 140)).rows.single().surfaceRangeM)
    }

    @Test fun foreignOrDuplicateMasksCannotCompleteTheGroupingJoin() {
        val f = Fixture()
        val join = GroupedSamJoin(null, f.token, 0, 4)
        val capture = f.capture()
        assertNull(join.takeMasks(capture, f.token("foreign"), f.masks))
        assertNotNull(join.takeMasks(capture, f.token, f.masks))
        assertNull(join.takeMasks(capture, f.token, f.masks))
    }

    @Test fun noGroupingBacklogAndPublicationNeedsCurrentPanelCameraAndOriginalAge() {
        val f = Fixture()
        val input = GroupedSamInput(f.capture(), f.masks, emptyList())
        var now = f.token.capturedElapsedNs
        var current = true
        val pending = ArrayDeque<Runnable>()
        val notes = mutableListOf<RecognitionStageReason>()
        val lane = GroupedSamLane({ now }, Executor { pending.add(it) })
        fun offer() = lane.offer(7, input, { current }) { notes.add(it) }
        offer(); offer()
        assertEquals(1, pending.size)
        lane.clear(); pending.removeFirst().run()
        assertNull(lane.display(7, f.arNs))
        assertTrue(notes.contains(RecognitionStageReason.SAM_GROUP_BUSY))
        assertTrue(notes.contains(RecognitionStageReason.SAM_GROUP_RETIRED))
        offer(); pending.removeFirst().run()
        assertNull(lane.display(8, f.arNs))
        assertNull(lane.display(7, f.arNs - 1))
        current = false
        assertNull(lane.display(7, f.arNs))
        current = true
        now += 2_000_000_000L
        assertNotNull(lane.display(7, f.arNs))
        assertNotNull(lane.display(7, f.arNs))
        assertEquals(1, notes.count { it == RecognitionStageReason.SAM_GROUP_DISPLAYED })
        now++
        assertNull(lane.display(7, f.arNs))
    }

    private class Fixture {
        val arNs = 2_000_000_000L
        val cpuNs = arNs + 3
        fun token(geometry: String) = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, 1,
            arNs, arNs, cpuNs, 3_000_000_000L, geometry, 128, 96)
        val token = token("geometry")
        val masks = listOf(BitSet().let { bits ->
            for (y in 20 until 80) {
                val radius = 3 + (y - 20) / 4
                bits.set(y * 128 + 60 - radius, y * 128 + 61 + radius)
            }
            InstanceMask(128, 96, 0, 0, 128, 96, bits.cardinality(), 7, 42f, 20f, 79f, 80f, .92f, bits)
        })
        fun capture(rawAt: Long? = null, confidenceAt: Long? = null, confidence: Int = 255): FrozenUnknownDepthCapture {
            val depth = if (rawAt == null) null else DepthImage16(16, 12, IntArray(192) { 1000 })
            val quality = if (confidenceAt == null) null else ConfidenceImage8(16, 12, ByteArray(192) { confidence.toByte() })
            val image = CameraImageProjection(128, 96, 320f, 320f, 64f, 48f, 1f, 0f, 0f, 0f, 1f, 0f)
            val snapshot = DepthFrameSnapshot(arNs, depth, quality, null, rawDepthTimestampNs = rawAt,
                cameraImageTimestampNs = cpuNs, rawConfidenceTimestampNs = confidenceAt,
                cameraPoseEvidence = CameraPoseEvidence(1, 2000, 0f, 0f, 0f, 0f, 0f, 1f, image))
            return requireNotNull(FrozenUnknownDepthCapture.freeze(token, snapshot,
                doubleArrayOf(1.0 / 128, 0.0, 0.0, 0.0, 1.0 / 96, 0.0, 0.0, 0.0, 1.0), arNs))
        }
    }
}

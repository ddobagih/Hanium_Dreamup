package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import com.google.ar.core.Frame
import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.GroupedSamFixtureMask
import kr.co.hanium.dreamup.walksafe.navigation.AndroidDetectionSnapshotFrameIdentity
import kr.co.hanium.dreamup.walksafe.navigation.TactileProjectionContext
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import org.junit.Assert.*
import org.junit.Test

class GroupedSamIntegrationTest {
    @Test fun processedRowsProduceBoundedOrangeBoxesWithoutDepthAndRetireAtOriginalDeadline() {
        val f = Fixture()
        val display = requireNotNull(GroupedSamAdapter.display(GroupedSamInput(f.frozen, f.masks, emptyList())) { true })
        val source = requireNotNull(display.source)
        assertEquals(f.token.frameId, source.frameId)
        val boxes = ProcessedSamOverlay.boxes(display, source.capturedAtMs) { id, rect ->
            assertEquals(source.frameId, id); rect
        }
        assertEquals(1, boxes.size)
        assertTrue(boxes.single().rect.width > 0f)
        assertTrue(boxes.single().label.contains("경고 아님"))
        assertNull(display.rows.single().surfaceRangeM)
        assertEquals(0xffff9800.toInt(), ProcessedSamOverlay.ORANGE_ARGB)
        assertTrue(ProcessedSamOverlay.isSam(ProcessedSamOverlay.CLASS_NAME))
        assertEquals(1, ProcessedSamOverlay.boxes(display, source.capturedAtMs + 2_000) { _, rect -> rect }.size)
        assertTrue(ProcessedSamOverlay.boxes(display, source.capturedAtMs + 2_001) { _, rect -> rect }.isEmpty())
        assertTrue(ProcessedSamOverlay.boxes(display, source.capturedAtMs) { _,_ -> null }.isEmpty())
        assertTrue(ProcessedSamOverlay.boxes(display.copy(source=null), source.capturedAtMs) { _,rect -> rect }.isEmpty())
        val upright = GroupedSamDisplay(1, listOf(GroupedSamRow(SamBox(20,10,40,30), listOf(0),emptyList(),null)),
            GroupedSamSource(1,1000,100,80,1))
        val inverse = ProcessedSamOverlay.boxes(upright,1000) { _,rect -> rect }.single().rect
        assertEquals(.1f,inverse.x,.0001f); assertEquals(.5f,inverse.y,.0001f)
        assertEquals(.2f,inverse.width,.0001f); assertEquals(.25f,inverse.height,.0001f)
    }

    @Test fun exactReceiptAndTokenJoinInEitherOrderAndOnlyOnce() {
        val f = Fixture()
        for (namedFirst in listOf(true, false)) {
            val join = GroupedSamJoin(f.receipt, f.token, 0, 4)
            assertNull(join.recordNamed(f.newReceipt(), f.snapshot, f.named))
            assertNull(join.recordNamed(f.receipt, f.snapshot, AndroidDetectionResult.failed()))
            assertNull(join.recordNamed(f.receipt, f.snapshot.copy(partial = true), f.named))
            assertNull(join.recordNamed(f.receipt, f.snapshot.copy(frameEvidence = f.evidence.copy(geometryVersion = 5)), f.named))
            assertNull(join.recordMasks(f.frozen, f.foreign, f.masks))
            val complete = if (namedFirst) {
                assertNull(join.recordNamed(f.receipt, f.snapshot, f.named))
                join.recordMasks(f.frozen, f.token, f.masks)
            } else {
                assertNull(join.recordMasks(f.frozen, f.token, f.masks))
                join.recordNamed(f.receipt, f.snapshot, f.named)
            }
            assertNotNull(complete)
            assertEquals(emptyList<EvidenceSamFusion.Known>(), complete!!.named)
            assertNull(join.recordMasks(f.frozen, f.token, f.masks))
        }
    }

    @Test fun originalMaskGroupingSurvivesNoDepthAndRawRangeIgnoresStaleOrLowConfidence() {
        val f = Fixture()
        fun display(capture: FrozenUnknownDepthCapture) = requireNotNull(
            GroupedSamAdapter.display(GroupedSamInput(capture, f.masks, emptyList())) { true })
        val missing = display(f.frozen)
        val measured = display(f.withDepth())
        assertEquals(1, missing.count)
        assertEquals(listOf(0), missing.rows.single().members)
        assertNull(missing.rows.single().surfaceRangeM)
        assertEquals(missing.rows.single().box, measured.rows.single().box)
        assertEquals(1f, requireNotNull(measured.rows.single().surfaceRangeM), .01f)
        assertNull(display(f.withDepth(stale = true)).rows.single().surfaceRangeM)
        assertNull(display(f.withDepth(confidence = 140)).rows.single().surfaceRangeM)
    }

    @Test fun laneDropsWhileBusyAndDoesNotPublishAfterClearOrDeadline() {
        val f = Fixture()
        val input = GroupedSamInput(f.frozen, f.masks, emptyList())
        var now = f.token.capturedElapsedNs
        var current = true
        val pending = ArrayDeque<Runnable>()
        val lane = GroupedSamLane({ now }) { pending.add(it) }
        fun offer() = lane.offer(7, input) { current }
        offer(); offer(); assertEquals(1, pending.size)
        lane.clear(); pending.removeFirst().run()
        assertNull(lane.display(7, f.token.cameraTimestampNs))
        offer(); pending.removeFirst().run()
        assertNotNull(lane.display(7, f.token.cameraTimestampNs))
        assertNull(lane.display(7, f.token.cameraTimestampNs - 1))
        assertNull(lane.display(8, f.token.cameraTimestampNs))
        current = false; assertNull(lane.display(7, f.token.cameraTimestampNs))
        current = true; now += 1_400_000_000L
        offer(); pending.removeFirst().run()
        now = f.token.capturedElapsedNs + 2_000_000_000L
        assertNotNull(lane.display(7, f.token.cameraTimestampNs))
        now++
        assertNull(lane.display(7, f.token.cameraTimestampNs))
        offer(); assertTrue(pending.isEmpty())
    }

    @Test fun diagnosesZeroOutsideSparseAndMeasuredWithoutChangingGroupedResult() {
        val f = Fixture()
        fun checkCase(capture: FrozenUnknownDepthCapture, expected: IntArray, reason: End) {
            val cut = DistanceCut(capture.token)
            val join = GroupedSamJoin(f.receipt, f.token, 0, 4)
            assertNull(join.recordNamed(f.newReceipt(), f.snapshot, f.named))
            assertNull(join.recordMasks(capture, f.foreign, f.masks, cut))
            assertEquals(-1, cut.grouped.reliable)
            assertNull(join.recordNamed(f.receipt, f.snapshot, f.named))
            val input = requireNotNull(join.recordMasks(capture, f.token, f.masks, cut))
            var plainChecks = 0; var observedChecks = 0
            val unchanged = GroupedSamAdapter.display(GroupedSamInput(capture, f.masks, emptyList())) { plainChecks++; true }
            val observed = GroupedSamAdapter.display(input) { observedChecks++; true }
            assertEquals(plainChecks, observedChecks)
            assertEquals(unchanged, observed)
            assertArrayEquals(expected, intArrayOf(cut.grouped.reliable, cut.grouped.projected, cut.grouped.rows[0]))
            assertEquals(reason, cut.grouped.rowEnd[0])
            assertEquals(-1, cut.grouped.rows[1])
            assertNull(cut.advisory.end)
        }
        checkCase(f.withDepth(confidence = 140), intArrayOf(0,0,0), End.NO_CLIQUE)
        checkCase(f.withDepth(z = { if (it == 0) 1000 else 0 }), intArrayOf(1,1,0), End.NO_CLIQUE)
        checkCase(f.withDepth(z = { if (it == 6 + 16 * 6) 1000 else 0 }), intArrayOf(1,1,1), End.NO_CLIQUE)
        checkCase(f.withDepth(), intArrayOf(192,192,20), End.MEASURED)
    }

    @Test fun oneCaptureFeedsBothLanesAndDoesNotConflateTheirClockGates() {
        val f = Fixture()
        val frozen = f.withDepth() // Strict CPU/raw agreement; AR differs by 3 ns.
        val probe = DisplayDistanceProbe()
        val epoch = kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch("display-test", 0L)
        probe.observe(1L, epoch, 0L)
        val window = probe.bind(1L, epoch)
        val cut = requireNotNull(probe.begin(window, frozen.token))
        val owner = AdvisoryOwner(1, kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch("fixture", 1), 1L, 4, 1, 0)
        val key = AdvisoryDepthKey(AdvisoryCapture(owner, f.arNs, 3000, 128, 96), f.receipt)
        val slot = AdvisoryRawDepthSlot(key, f.token)
        val join = GroupedSamJoin(f.receipt, f.token, 0, 4)
        val f2 = Fixture() // Same clock values and token fields, different capture object and receipt.
        val foreignCut = DistanceCut(f2.token)
        slot.complete(frozen, f.token, f.masks, foreignCut)
        assertNull(foreignCut.slot)
        slot.complete(frozen, f.token, f.masks, cut)
        assertNull(join.recordMasks(frozen, f.token, f.masks, cut))
        assertNull(join.recordNamed(f2.receipt, f.snapshot, f.named))
        val input = requireNotNull(join.recordNamed(f.receipt, f.snapshot, f.named))
        assertNotNull(GroupedSamAdapter.display(input) { true }!!.rows.single().surfaceRangeM)
        assertEquals(End.MEASURED, cut.grouped.rowEnd[0])
        assertEquals(End.AR_CLOCK, cut.slot)
        val row = probe.snapshot().single()
        assertEquals(End.AR_CLOCK.ordinal, row[0])
        assertEquals(20, row[4])
        assertEquals(End.MEASURED.ordinal, row[7])
        assertEquals(-1, row[11])
        assertNull(slot.read(key))
        assertEquals(-1, cut.advisory.reliable)
    }

    @Test fun freshnessAndRetirementLeaveCountsUnobserved() {
        val f = Fixture()
        val stale = f.withDepth(stale = true)
        val cut = DistanceCut(stale.token)
        val join = GroupedSamJoin(f.receipt, f.token, 0, 4)
        assertNull(join.recordNamed(f.receipt, f.snapshot, f.named))
        val input = requireNotNull(join.recordMasks(stale, f.token, f.masks, cut))
        assertNull(GroupedSamAdapter.display(input) { true }!!.rows.single().surfaceRangeM)
        assertEquals(End.RAW_NOT_FRESH, cut.grouped.end)
        assertEquals(-1, cut.grouped.reliable)
        assertEquals(-1, cut.grouped.rows[0])
        val retiredCut = DistanceCut(stale.token)
        val retired = GroupedSamJoin(f.receipt, f.token, 0, 4)
        retired.retire()
        assertNull(retired.recordMasks(stale, f.token, f.masks, retiredCut))
        assertNull(retiredCut.grouped.end)
        assertEquals(-1, retiredCut.grouped.reliable)
    }

    private class Fixture {
        val arNs = 2_000_000_000L; val cpuNs = arNs + 3
        val token = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, 1, arNs, arNs, cpuNs,
            3_000_000_000L, "g", 128, 96)
        val foreign = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, 1, arNs, arNs, cpuNs,
            3_000_000_000L, "foreign-g", 128, 96)
        fun newReceipt() = CameraImageTimestampEvidence(Any(), 1, object : Frame() {}, arNs, cpuNs)
        val receipt = newReceipt()
        val depth = DepthFrameSnapshot(arNs, null, null, null, cameraImageTimestampNs = cpuNs)
        val evidence = DetectionFrameEvidence(arNs, 2000L, depth, null,
            TactileProjectionContext(arNs, null, null, null, null, null, null, null, 3000L),
            MotionContext(), false, false, imageQuarterTurns = 0, geometryVersion = 4)
        val named = AndroidDetectionResult.empty()
        val snapshot = DetectionSnapshot(emptyList(), AndroidDetectionSnapshotFrameIdentity(arNs, 2000),
            1L, 1L, 1L, 128, 96, 1L, named.timing, partial = false, frameEvidence = evidence,
            capturedAtElapsedRealtimeMs = 3000L)
        val frozen = requireNotNull(FrozenUnknownDepthCapture.freeze(token, depth, null, arNs))
        val masks = listOf(GroupedSamFixtureMask.taper(128, 96))
        fun withDepth(stale: Boolean = false, confidence: Int = 255, z: (Int) -> Int = { 1000 }): FrozenUnknownDepthCapture {
            val image = CameraImageProjection(128, 96, 320f, 320f, 64f, 48f, 1f, 0f, 0f, 0f, 1f, 0f)
            val timestamp = cpuNs - if (stale) 10 else 0
            val current = depth.copy(rawDepth = DepthImage16(16, 12, IntArray(192, z)),
                rawConfidence = ConfidenceImage8(16, 12, ByteArray(192) { confidence.toByte() }),
                rawDepthTimestampNs = timestamp, rawConfidenceTimestampNs = timestamp,
                cameraPoseEvidence = CameraPoseEvidence(1, 2000, 0f, 0f, 0f, 0f, 0f, 1f, image))
            return requireNotNull(FrozenUnknownDepthCapture.freeze(token, current,
                doubleArrayOf(1.0/128, 0.0, 0.0, 0.0, 1.0/96, 0.0, 0.0, 0.0, 1.0), arNs))
        }
    }
}

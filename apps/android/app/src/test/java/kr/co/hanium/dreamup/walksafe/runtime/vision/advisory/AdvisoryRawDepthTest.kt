package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import com.google.ar.core.Frame
import com.google.ar.core.Coordinates2d
import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.AdvisoryDepthFixtureMask
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.ArFrameGeometryFreezer
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import org.junit.Assert.*
import org.junit.Test

class AdvisoryRawDepthTest {
    @Test fun thinBollardUsesForegroundInsteadOfWallAtEveryRotation() {
        for (q in 0..3) {
            val f = Fixture(q)
            val result = f.measure(z = { x, _ -> if (x == 6) 1000 else 4000 })
            assertEquals("quarter-turn $q", 1f, requireNotNull(result), .02f)
        }
    }

    @Test fun confidentWallFillingTheMaskIsNotForegroundAtAnyRotation() {
        for (q in 0..3) {
            val f = Fixture(q)
            assertNull("quarter-turn $q: wall through mask", f.measure(z = { _, _ -> 4000 }))
        }
    }

    @Test fun wallAloneMixedSurfacesAndHolesStayUnknown() {
        val f = Fixture()
        assertNull(f.measure(z = { x, _ -> if (x == 6) 0 else 4000 }))
        assertNull(f.measure(z = { x, y -> if (x == 6 && y >= 7) 1000 else 4000 }))
        assertNull(f.measure(masks = listOf(f.stripe(47, 57, perforated = true))))
        assertNull(f.measure(masks = listOf(f.mask, f.stripe(46, 56))))
        assertNull(f.measure(masks = emptyList()))
        assertNull(f.measure(z = { x, y -> if (x == 6 && y in 5..6) 1000 else 0 }))
    }

    @Test fun staleUncalibratedMismatchedAndLowConfidenceSourcesStayUnknown() {
        val f = Fixture()
        assertNull(f.measure(rawNs = f.ns - 1, confidenceNs = f.ns - 1))
        assertNull(f.measure(confidenceNs = f.ns + 1))
        assertNull(f.measure(cpuNs = f.ns + 1, rawNs = f.ns + 1, confidenceNs = f.ns + 1))
        val otherClock = f.frozen(cpuNs = f.ns + 1, rawNs = f.ns + 1, confidenceNs = f.ns + 1)
        val otherKey = AdvisoryDepthKey(f.capture, f.receipt(f.ns + 1))
        val slot = AdvisoryRawDepthSlot(otherKey, otherClock.token)
        slot.complete(otherClock, otherClock.token, listOf(f.mask))
        assertNull(slot.read(otherKey)) // Raw matches the CPU receipt, but not the ARCore frame clock.
        assertNull(f.measure(confidence = 140))
        assertNull(f.measure(h = null))
        assertNull(f.measure(h = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0)))
    }

    @Test fun productionWiresExactSlotRecheckAtPublication() {
        val prefix = if (java.io.File("app/src/main").isDirectory) "app/" else ""
        val root = java.io.File("${prefix}src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision")
        val coordinator = root.resolve("unknown/UnknownCaptureCoordinator.kt").readText()
        assertTrue("Reader must retain an exact current-slot accessor",
            coordinator.contains("currentSlot = { unknownProcessingContext?.grouped?.advisoryDepth }"))
        assertTrue("Advisory lane must commit ranges through the same reader",
            root.resolve("advisory/AdvisoryLane.kt").readText().contains("rawDepth?.publishIfCurrent"))
    }

    @Test fun exactReceiptTokenAndOwnerBindTheDepthSlot() {
        val f = Fixture()
        val slot = AdvisoryRawDepthSlot(f.key, f.token)
        assertNull(slot.read(f.key))
        assertFalse(slot.matches(f.key, f.makeToken(geometry = "different")))
        slot.complete(f.frozen(), f.makeToken(geometry = "different"), listOf(f.mask))
        assertNull(slot.read(f.key))
        slot.complete(f.frozen(rawPresent = false), f.token, listOf(f.mask))
        assertNull(slot.read(f.key))
        slot.complete(f.frozen(), f.token, listOf(f.mask))
        assertNotNull(slot.read(f.key))
        assertNull(slot.read(f.key.copy(receipt = f.receipt())))
        assertNull(slot.read(f.key.copy(capture = f.capture.copy(frameId = f.ns + 1))))
        assertNull(slot.read(f.key.copy(capture = f.capture.copy(capturedAt = 3001))))
        assertNull(slot.read(f.key.copy(capture = f.capture.copy(sensorWidth = 127))))
        for (foreign in listOf(f.owner.copy(frameGeneration = 3), f.owner.copy(lease = 99L),
            f.owner.copy(geometry = 99), f.owner.copy(turns = 1), f.owner.copy(panel = 99),
            f.owner.copy(epoch = f.owner.epoch.copy(recoveryGeneration = 7)))) {
            assertNull(slot.read(f.key.copy(capture = f.capture.copy(owner = foreign))))
        }
    }

    @Test fun unsupportedOrAmbiguousSurroundStaysUnknown() {
        val f = Fixture()
        assertNull(f.measure(z = { x, _ -> if (x == 6) 1000 else 0 }))
        assertNull(f.measure(z = { x, _ -> when { x < 6 -> 4000; x == 6 -> 1000; else -> 0 } }))
        assertNull(f.measure(z = { x, _ -> when { x < 6 -> 4000; x == 6 -> 1000; else -> 4500 } }))
        assertNull(f.measure(z = { x, _ -> if (x == 6) 4000 else 1000 }))
        assertNull(f.measure(z = { x, _ -> if (x == 6) 3900 else 4000 }))
    }

    @Test fun readerRejectsReplacementAtBothReadAndCommitEvenWithTheSameKey() {
        val f = Fixture()
        val old = AdvisoryRawDepthSlot(f.key, f.token)
        val new = AdvisoryRawDepthSlot(f.key, f.token)
        listOf(old, new).forEach { it.complete(f.frozen(), f.token, listOf(f.mask)) }
        val fence = Any()
        var selected = old
        var replaceAtAuthorityRead = false
        val reader = AdvisoryRawDepthReader(old, f.key, fence, { selected }) {
            if (replaceAtAuthorityRead) synchronized(fence) { selected = new }
            true // Other owner predicates remain valid.
        }
        val range = requireNotNull(reader.read()?.surfaceRange(f.box, reader::isSelected))
        var writes = 0
        assertTrue(reader.publishIfCurrent { assertTrue(Thread.holdsLock(fence)); writes++ })
        replaceAtAuthorityRead = true
        assertFalse(reader.publishIfCurrent { writes++ })
        synchronized(fence) { selected = old }
        assertNull(reader.read())
        assertFalse(reader.isSelected())
        assertNotNull(old.read(f.key)) // Identity, not missing evidence, prevents the read/commit.
        val successor = AdvisoryRawDepthReader(new, f.key, fence, { selected }) { true }
        assertNotNull(successor.read())
        assertTrue(successor.publishIfCurrent { writes++ })
        assertEquals(2, writes)
        assertEquals(1f, range.meters, .02f)
    }

    @Test fun retirementDuringMeasurementCancelsAndCannotBeRevivedByLateCompletion() {
        val f = Fixture()
        val slot = AdvisoryRawDepthSlot(f.key, f.token)
        slot.complete(f.frozen(), f.token, listOf(f.mask))
        val fence = Any()
        val reader = AdvisoryRawDepthReader(slot, f.key, fence, { slot }) { true }
        val evidence = requireNotNull(reader.read())
        var checks = 0
        assertNull(evidence.surfaceRange(f.box) {
            if (++checks == 3) synchronized(fence) { slot.retire() }
            reader.isSelected()
        })
        assertEquals(3, checks)
        slot.complete(f.frozen(), f.token, listOf(f.mask))
        assertNull(reader.read())
        assertFalse(reader.publishIfCurrent { fail("Retired slot published") })
    }

    @Test fun displayLabelsOnlyFreshAdvisorySurfaceNotJudgmentDistance() {
        val f = Fixture()
        val slot = AdvisoryRawDepthSlot(f.key, f.token)
        slot.complete(f.frozen(), f.token, listOf(f.mask))
        val evidence = requireNotNull(slot.read(f.key))
        assertNull(evidence.surfaceRange(f.box) { false })
        val range = requireNotNull(evidence.surfaceRange(f.box) { true })
        val primary = GuidanceRecognitionDisplay.item("person", .9f, RectNorm(1f, 2f, 3f, 4f), 3000L)
        val frame = GuidanceRecognitionDisplay.Frame(3000L, 1, listOf(primary), "primary")
        val freezer = ArFrameGeometryFreezer({ 3050L }, { ImageSize(128, 96) }, { "$it" })
        val ar = object : Frame() {
            override fun transformCoordinates2d(input: Coordinates2d, vertices: FloatArray, output: Coordinates2d, result: FloatArray) {
                assertEquals(Coordinates2d.IMAGE_PIXELS, input)
                assertEquals(Coordinates2d.VIEW, output)
                vertices.copyInto(result)
            }
        }
        val result = AdvisoryResult(f.capture, listOf(f.box), mapOf(f.box to range))
        val overlay = freezer.appendAdvisory(frame, ar, result)
        assertEquals(1, overlay.count)
        assertEquals(frame.note, overlay.note)
        assertEquals(primary, overlay.items[0])
        val item = overlay.items[1]
        assertTrue(item.label(3050).contains("표면 거리(Raw)"))
        assertFalse(item.label(3050).contains("판단 거리"))
        assertTrue(item.label(4201).contains("거리 미확인"))
        val unknown = freezer.appendAdvisory(frame, ar, result.copy(surfaceRanges = emptyMap())).items[1]
        assertTrue(unknown.label(3050).contains("거리 미확인"))
        assertEquals(item.rect, unknown.rect)
    }

    @Test fun advisoryRecordsOriginalArClockGuardAndLeavesScanUnobserved() {
        val f = Fixture()
        val frozen = f.frozen(cpuNs = f.ns + 1, rawNs = f.ns + 1, confidenceNs = f.ns + 1)
        val cut = DistanceCut(frozen.token)
        val key = AdvisoryDepthKey(f.capture, f.receipt(f.ns + 1))
        val slot = AdvisoryRawDepthSlot(key, frozen.token)
        slot.complete(frozen, frozen.token, listOf(f.mask), cut)
        assertNull(slot.read(key))
        assertEquals(End.AR_CLOCK, cut.slot)
        assertEquals(-1, cut.advisory.reliable)
    }

    @Test fun advisoryCountsExistingScanAndDoesNotTreatCancelledPrefixAsZero() {
        val f = Fixture()
        fun checkCase(z: (Int, Int) -> Int, want: IntArray, reason: End) {
            val capture = f.frozen(z)
            val slot = AdvisoryRawDepthSlot(f.key, f.token)
            val cut = DistanceCut(capture.token)
            slot.complete(capture, f.token, listOf(f.mask), cut)
            val range = requireNotNull(slot.read(f.key)).surfaceRange(f.box) { true }?.meters
            assertEquals(f.measure(z), range)
            assertArrayEquals(want, intArrayOf(cut.advisory.reliable, cut.advisory.inside, cut.advisory.support))
            assertEquals(reason, cut.advisory.end)
            assertNull(cut.grouped.end)
        }
        checkCase({ _, _ -> 0 }, intArrayOf(0,0,0), End.TOO_FEW_SUPPORT)
        checkCase({ x, _ -> if (x == 0) 4000 else 0 }, intArrayOf(12,0,0), End.TOO_FEW_SUPPORT)
        // Seven cells pass the existing conservative projected-cell raster check for this stripe.
        checkCase({ x, _ -> if (x == 6) 1000 else 0 }, intArrayOf(12,7,0), End.TOO_FEW_SUPPORT)
        checkCase({ x, _ -> if (x == 6) 1000 else 4000 }, intArrayOf(192,7,7), End.MEASURED)
        val frozen = f.frozen()
        val slot = AdvisoryRawDepthSlot(f.key, f.token)
        val cut = DistanceCut(frozen.token)
        slot.complete(frozen, f.makeToken(geometry = "foreign"), listOf(f.mask), cut)
        assertNull(slot.read(f.key))
        assertNull(cut.slot)
        fun rangeFor(cut: DistanceCut?, cancelAt: Int): Pair<Float?, Int> {
            val candidate = AdvisoryRawDepthSlot(f.key, f.token)
            if (cut == null) candidate.complete(frozen, f.token, listOf(f.mask))
            else candidate.complete(frozen, f.token, listOf(f.mask), cut)
            var checks = 0
            val result = requireNotNull(candidate.read(f.key)).surfaceRange(f.box) {
                if (++checks == cancelAt) candidate.retire()
                !candidate.isRetired
            }
            if (cancelAt != Int.MAX_VALUE) assertNull(candidate.read(f.key))
            return result?.meters to checks
        }
        assertEquals(rangeFor(null, Int.MAX_VALUE), rangeFor(DistanceCut(frozen.token), Int.MAX_VALUE))
        // After 64 mask-row checks plus initial guards, cancel during the raw grid traversal.
        val cancelAt = 75
        assertEquals(null to cancelAt, rangeFor(null, cancelAt))
        assertEquals(null to cancelAt, rangeFor(cut, cancelAt))
        assertEquals(End.RETIRED, cut.advisory.end)
        assertEquals(-1, cut.advisory.reliable)
    }

    private class Fixture(val q: Int = 0) {
        val ns = 2_000_000_000L
        fun makeToken(cpuNs: Long = ns, geometry: String = "g") = FastSamFrameToken(
            FastSamFrameToken.Source.LIVE_CAMERA, 9, ns, ns, cpuNs, 3_000_000_000L, geometry, 128, 96)
        val token = makeToken()
        val owner = AdvisoryOwner(2, WalkRuntimeEpoch("walk", 4), 9L, 5, 6, q)
        val capture = AdvisoryCapture(owner, ns, 3000, 128, 96)
        fun receipt(cpuNs: Long = ns) = CameraImageTimestampEvidence(Any(), 1, object : Frame() {}, ns, cpuNs)
        val key = AdvisoryDepthKey(capture, receipt())
        fun stripe(l: Int, r: Int, perforated: Boolean = false) = AdvisoryDepthFixtureMask.stripe(128, 96, l, r, perforated)
        val mask = stripe(47, 57)
        val h = doubleArrayOf(1.0/128, 0.0, 0.0, 0.0, 1.0/96, 0.0, 0.0, 0.0, 1.0)
        private val boxBounds = rotateSamBox(SamBox(42, 14, 62, 82), 128, 96, q)
        val box = AdvisoryBox(boxBounds.l.toFloat(), boxBounds.t.toFloat(), boxBounds.r.toFloat(), boxBounds.b.toFloat(), .9f, 16)

        fun frozen(z: (Int, Int) -> Int = { x, _ -> if (x == 6) 1000 else 4000 }, rawNs: Long = ns,
            cpuNs: Long = ns, confidenceNs: Long = ns, confidence: Int = 255,
            h: DoubleArray? = this.h, rawPresent: Boolean = true): FrozenUnknownDepthCapture {
            val projection = CameraImageProjection(128, 96, 320f, 320f, 64f, 48f, 1f, 0f, 0f, 0f, 1f, 0f)
            val raw = if (rawPresent) DepthImage16(16, 12, IntArray(192) { z(it % 16, it / 16) }) else null
            val confidenceImage = if (rawPresent) ConfidenceImage8(16, 12, ByteArray(192) { confidence.toByte() }) else null
            val snapshot = DepthFrameSnapshot(ns, raw, confidenceImage, DepthImage16(16, 12, IntArray(192) { 2000 }), rawNs,
                CameraPoseEvidence(1, 2000, 0f, 0f, 0f, 0f, 0f, 1f, projection),
                fullDepthTimestampNs = cpuNs, cameraImageTimestampNs = cpuNs, rawConfidenceTimestampNs = confidenceNs)
            return requireNotNull(FrozenUnknownDepthCapture.freeze(makeToken(cpuNs), snapshot, h, ns,
                imageQuarterTurns = q))
        }

        fun measure(z: (Int, Int) -> Int = { x, _ -> if (x == 6) 1000 else 4000 }, masks: List<InstanceMask> = listOf(mask),
            rawNs: Long = ns, cpuNs: Long = ns, confidenceNs: Long = ns, confidence: Int = 255,
            h: DoubleArray? = this.h): Float? {
            val frozen = frozen(z, rawNs, cpuNs, confidenceNs, confidence, h)
            val slot = AdvisoryRawDepthSlot(key, frozen.token)
            slot.complete(frozen, frozen.token, masks)
            return slot.read(key)?.surfaceRange(box) { true }?.meters
        }
    }
}

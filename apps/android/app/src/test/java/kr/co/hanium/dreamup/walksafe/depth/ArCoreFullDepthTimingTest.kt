package android.media

import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.Trackable
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import kr.co.hanium.dreamup.walksafe.depth.ArCoreFrameProvider
import kr.co.hanium.dreamup.walksafe.depth.CameraImageTimestampEvidence
import kr.co.hanium.dreamup.walksafe.depth.DepthAcquisitionFailureReason
import kr.co.hanium.dreamup.walksafe.depth.DepthAcquisitionStage
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.FullDepthRequestPurpose
import kr.co.hanium.dreamup.walksafe.depth.FullDepthTiming
import kr.co.hanium.dreamup.walksafe.depth.toSnapshotAndClose
import kr.co.hanium.dreamup.walksafe.captureCameraTestFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** SDK Image/Plane constructors need this package. These are fake-clock unit costs, not native timings. */
class ArCoreFullDepthTimingTest {
    @Test fun firstTimestampRejectSurvivesLongStartupAndSealsWithoutChangingProviderOutcomes() {
        fun replay(enabled: Boolean, stop: Int = 171): List<String> {
            val f = Fixture()
            f.provider.javaClass.declaredMethods.single {
                it.parameterCount == 0 && it.name.substringBefore('$') == "enableRawPairDiagnostics"
            }.invoke(f.provider)
            if (enabled) f.provider.javaClass.declaredMethods.single {
                it.name.substringBefore('$') == "enableRawPairClockSequence"
            }.invoke(f.provider)
            val outcomes = mutableListOf<String>()
            var sealed: List<Long>? = null
            for (i in 1..stop) {
                val t = CPU_NS + i * 33_000_000L
                f.frame.frameNs = FRAME_NS + i * 33_000_000L
                f.frame.cameraImage.stamp = t
                f.frame.full.stamp = t
                f.frame.raw.stamp = if (i == 133) t - 33_000_000L else t
                f.frame.confidence.stamp = if (i == 132 || i == 166) t + 1_500_000_000L else t
                f.frame.raw.widthValue = if (i == 128) 0 else 2 // shape-only: not the trigger
                f.frame.rawUnavailable = i == 130
                f.frame.confidenceUnavailable = i == 134
                f.frame.raw.closeCalls = 0; f.frame.confidence.closeCalls = 0
                val receipt = capture(f.provider, f.frame)
                val snapshot = sequenceSnapshot(f, receipt)
                val expectedRaw = i !in setOf(128, 130, 132, 133, 134, 166)
                assertEquals("metric Raw at $i", expectedRaw, snapshot.hasMetricRawDepth)
                if (i !in setOf(130, 134)) assertEquals("fresh Full at $i", !expectedRaw, snapshot.hasFreshFullDepth)
                val failure = f.provider.consumeRuntimeAcquisitionFailure()
                if (i in setOf(128, 132, 133, 166)) assertEquals(DepthAcquisitionFailureReason.PAIR_MISMATCH, failure)
                outcomes += listOf(snapshot.hasMetricRawDepth, snapshot.hasFreshFullDepth, failure,
                    f.frame.cameraAcquisitions, f.frame.rawAcquisitions, f.frame.confidenceAcquisitions, f.frame.fullAcquisitions,
                    f.frame.raw.closeCalls, f.frame.confidence.closeCalls, f.frame.full.closeCalls,
                    pairRows(f.provider).get(1)).joinToString()
                if (i == 156 && enabled) sealed = sequenceWords(f.provider)
            }
            if (stop == 171) assertEquals(3L, pairRows(f.provider).get(1) ushr 35) // includes reject after seal
            if (enabled) {
                val words = sequenceWords(f.provider)
                if (stop == 131) {
                    assertEquals(0L, words[10]); assertEquals(122L, words[11]); assertEquals(8L, words[12]); assertEquals(8L, words[8])
                } else {
                    assertEquals("first timestamp rejection after the startup prefix", 132L, words.getOrElse(10) { 0L })
                    assertEquals(listOf(2L, 312L, 156L, 151L, 3L, 1L, 1L, 0L, 32L, 1L, 132L, 122L, 8L), words.take(13))
                    assertEquals(13 + 32 * 7, words.size)
                    val trigger = 13 + 8 * 7
                    assertEquals(listOf(132L, 1_500_000_000L, 33_000_000L, 1_533_000_000L, 33_000_000L, 33_000_000L), words.drop(trigger).take(6))
                    assertEquals(133L, words[trigger+7]); assertEquals(33_000_000L, words[trigger+8]); assertEquals(0L, words[trigger+9]); assertEquals(-1_467_000_000L, words[trigger+10]); assertEquals(135L, words[trigger+14]); assertEquals(156L, words[13+31*7]); assertEquals(sealed, words)
                }
            }
            return outcomes
        }
        assertEquals(replay(false), replay(true))
        replay(true, 131)
    }

    @Test fun triggerAtFirstComparisonIsProviderLocalAndDoesNotReuseAnotherProvidersHistory() {
        repeat(2) {
            val f = Fixture()
            assertNull(sequenceExport(f.provider))
            f.provider.javaClass.declaredMethods.single { it.name.substringBefore('$') == "enableRawPairClockSequence" }.invoke(f.provider)
            val receipt = capture(f.provider, f.frame)
            f.frame.raw.stamp = 0L
            assertFalse(sequenceSnapshot(f, receipt).hasMetricRawDepth)
            f.frame.raw.closeCalls = 0; f.frame.confidence.closeCalls = 0
            sequenceSnapshot(f, receipt)
            val words = sequenceWords(f.provider)
            assertEquals(listOf(2L, 4L, 1L, 0L, 1L, 0L, 0L, 1L, 1L, 0L, 1L, 0L, 0L), words.take(13))
            val trigger = 13 + 8 * 7
            assertEquals(listOf(1L, Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE), words.drop(trigger).take(6))
        }
    }
    private fun sequenceSnapshot(f: Fixture, receipt: CameraImageTimestampEvidence?): DepthFrameSnapshot {
        val m = f.provider.javaClass.methods.single { it.name == "acquireDepthSnapshot" && it.parameterCount == 5 }
        return m.invoke(f.provider, f.frame, receipt, false, null, f.frame.frameNs) as DepthFrameSnapshot
    }

    private fun sequenceExport(provider: ArCoreFrameProvider): java.util.concurrent.atomic.AtomicLongArray? {
        val field = provider.javaClass.getDeclaredField("rawPairClockSequence").apply { isAccessible = true }
        val sequence = field.get(provider) ?: return null
        return sequence.javaClass.getDeclaredField("words").apply { isAccessible = true }
            .get(sequence) as java.util.concurrent.atomic.AtomicLongArray
    }

    private fun sequenceWords(provider: ArCoreFrameProvider): List<Long> {
        val export = requireNotNull(sequenceExport(provider))
        return (0 until export.length()).map(export::get)
    }

    @Test fun rawPairFirstFailedPredicateAndSignedBoundedDeltaAreRetained() {
        val cases = listOf(
            PairProbe(0, CPU_NS, 2, 2, 2, 2, 0, 2_000_000_001L, 15),
            PairProbe(CPU_NS, 0, 2, 2, 2, 2, 1, 2_000_000_001L, 15),
            PairProbe(CPU_NS, CPU_NS + 1, 0, 2, 2, 2, 1, 1_000_000_001L, 10),
            PairProbe(Long.MAX_VALUE, 1, 2, 2, 2, 2, 1, 2_000_000_002L, 15),
            PairProbe(1, Long.MAX_VALUE, 2, 2, 2, 2, 1, 2_000_000_003L, 15),
            PairProbe(CPU_NS, CPU_NS - 1, 2, 2, 2, 2, 1, 999_999_999L, 15),
            PairProbe(CPU_NS, CPU_NS, 0, 0, 2, 2, 2, 1_000_000_000L, 0),
            PairProbe(CPU_NS, CPU_NS, 2, 0, 1, 2, 3, 1_000_000_000L, 1),
            PairProbe(CPU_NS, CPU_NS, 2, 2, 1, 1, 4, 1_000_000_000L, 3),
            PairProbe(CPU_NS, CPU_NS, 2, 2, 2, 1, 5, 1_000_000_000L, 7),
        )
        for (p in cases) {
            val f = Fixture()
            val receipt = capture(f.provider, f.frame)
            f.frame.raw.stamp = p.raw; f.frame.confidence.stamp = p.conf
            f.frame.raw.widthValue = p.rw; f.frame.raw.heightValue = p.rh
            f.frame.confidence.widthValue = p.cw; f.frame.confidence.heightValue = p.ch
            // The predecessor executes the same provider/fallback assertions before reporting missing telemetry.
            val enable = f.provider.javaClass.declaredMethods.singleOrNull { it.parameterCount == 0 && it.name.substringBefore('$') == "enableRawPairDiagnostics" }
            enable?.invoke(f.provider)
            val snapshot = f.provider.acquireDepthSnapshot(f.frame, receipt, includeFullDepthWhenRawAvailable = false)
            assertFalse(snapshot.hasMetricRawDepth)
            assertTrue(snapshot.hasFreshFullDepth)
            assertEquals(DepthAcquisitionFailureReason.PAIR_MISMATCH, f.provider.consumeRuntimeAcquisitionFailure())
            assertEquals(1, f.frame.raw.closeCalls)
            assertEquals(1, f.frame.confidence.closeCalls)
            assertEquals(1, f.frame.full.closeCalls)
            assertEquals(1, f.frame.cameraAcquisitions)
            assertEquals("original rejection must expose the first failed predicate", true, enable != null)
            val rows = pairRows(f.provider)
            val word = rows.get(p.reason)
            assertEquals(1L, word ushr 35)
            assertEquals(p.flags, (word ushr 31).toInt() and 15)
            assertEquals(p.deltaCode, word and 0x7fff_ffffL)
            assertEquals(1, (0 until rows.length()).count { rows.get(it) != 0L })
        }
    }

    @Test fun rawPairTelemetryIsOptInAndCommonFailuresCannotEvictRareCause() {
        val off = Fixture()
        off.frame.confidence.stamp = CPU_NS - 1
        assertFalse(off.provider.acquireDepthSnapshot(off.frame, includeFullDepthWhenRawAvailable = false).hasMetricRawDepth)
        val export = off.provider.javaClass.declaredFields.singleOrNull { it.name == "rawPairDiagnosticsExport" }
        org.junit.Assert.assertNotNull("must expose a provider-local opt-in diagnostic field", export)
        export!!.isAccessible = true
        assertNull(export.get(off.provider))
        val f = Fixture()
        f.provider.javaClass.declaredMethods.single { it.parameterCount == 0 && it.name.substringBefore('$') == "enableRawPairDiagnostics" }.invoke(f.provider)
        val receipt = capture(f.provider, f.frame)
        f.frame.confidence.widthValue = 1
        f.provider.acquireDepthSnapshot(f.frame, receipt, includeFullDepthWhenRawAvailable = false)
        val rows = pairRows(f.provider)
        val rare = rows.get(4)
        assertEquals(1L, rare ushr 35)
        f.frame.confidence.widthValue = 2
        f.frame.confidence.stamp -= 2
        repeat(4_200) {
            // Reused host objects stand for new SDK images, with count reset for the Full-order fixture.
            f.frame.raw.closeCalls = 0; f.frame.confidence.closeCalls = 0
            f.provider.acquireDepthSnapshot(f.frame, receipt, includeFullDepthWhenRawAvailable = false)
        }
        assertEquals(4_200L, rows.get(1) ushr 35)
        assertEquals(rare, rows.get(4))
        // Force the representational limit without requiring hundreds of millions of acquisitions.
        rows.set(1, ((1L shl 28) - 1) shl 35)
        f.frame.raw.closeCalls = 0; f.frame.confidence.closeCalls = 0
        f.provider.acquireDepthSnapshot(f.frame, receipt, includeFullDepthWhenRawAvailable = false)
        assertEquals((1L shl 28) - 1, rows.get(1) ushr 35)
        assertEquals(999_999_998L, rows.get(1) and 0x7fff_ffffL)
        val absent = Fixture()
        f.provider.javaClass.declaredMethods.single { it.parameterCount == 0 && it.name.substringBefore('$') == "enableRawPairDiagnostics" }.invoke(absent.provider)
        absent.frame.confidenceUnavailable = true
        absent.provider.acquireDepthSnapshot(absent.frame, includeFullDepthWhenRawAvailable = false)
        val skipped = pairRows(absent.provider)
        assertTrue((0 until skipped.length()).all { skipped.get(it) == 0L })
        absent.frame.confidenceUnavailable = false
        absent.frame.raw.closeCalls = 0
        assertTrue(absent.provider.acquireDepthSnapshot(absent.frame, includeFullDepthWhenRawAvailable = false).hasMetricRawDepth)
        assertTrue((0 until skipped.length()).all { skipped.get(it) == 0L })
    }

    private fun pairRows(provider: ArCoreFrameProvider): java.util.concurrent.atomic.AtomicLongArray {
        val f = provider.javaClass.getDeclaredField("rawPairDiagnosticsExport").apply { isAccessible = true }
        return f.get(provider) as java.util.concurrent.atomic.AtomicLongArray
    }

    private data class PairProbe(val raw: Long, val conf: Long, val rw: Int, val rh: Int, val cw: Int, val ch: Int,
        val reason: Int, val deltaCode: Long, val flags: Int)

    @Test
    fun rawPairFullSupplementMeasuresOnlyFullWorkAndClosesAllImages() {
        val fixture = Fixture()
        val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame,
            fullDepthTimingObserver = fixture.events::add)

        assertSnapshotIdentity(snapshot)
        assertTrue(snapshot.hasFreshMetricRawDepth)
        assertTrue(snapshot.hasFreshFullDepth)
        assertEquals(1, fixture.frame.fullAcquisitions)
        assertEquals(1, fixture.frame.raw.closeCalls)
        assertEquals(1, fixture.frame.confidence.closeCalls)
        assertEquals(1, fixture.frame.full.closeCalls)
        assertEquals(1, fixture.frame.full.conversionCalls)
        assertTiming(fixture.events.single(), FullDepthRequestPurpose.RAW_AVAILABLE_SUPPLEMENT)
    }

    @Test
    fun missingRawOrConfidenceUsesFullFallbackAndMeasuresRealSnapshotConversion() {
        for (missingRaw in listOf(true, false)) {
            val fixture = Fixture()
            fixture.frame.rawUnavailable = missingRaw
            fixture.frame.confidenceUnavailable = !missingRaw
            val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame,
                fullDepthTimingObserver = fixture.events::add)

            assertSnapshotIdentity(snapshot)
            assertNull(snapshot.rawDepth)
            assertNull(snapshot.rawConfidence)
            assertTrue(snapshot.hasFreshFullDepth)
            assertEquals(if (missingRaw) 0 else 1, fixture.frame.raw.closeCalls)
            assertEquals(0, fixture.frame.confidence.closeCalls)
            assertEquals(1, fixture.frame.full.closeCalls)
            assertEquals(1, fixture.frame.full.conversionCalls)
            assertTiming(fixture.events.single(), FullDepthRequestPurpose.RAW_UNAVAILABLE_FALLBACK)
        }
    }

    @Test
    fun rawPairWithFullDisabledSkipsFullAcquisitionAndTiming() {
        val fixture = Fixture()
        val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame,
            includeFullDepthWhenRawAvailable = false, fullDepthTimingObserver = fixture.events::add)

        assertSnapshotIdentity(snapshot)
        assertTrue(snapshot.hasFreshMetricRawDepth)
        assertNull(snapshot.fullDepth)
        assertEquals(0, fixture.frame.fullAcquisitions)
        assertEquals(0, fixture.frame.full.closeCalls)
        assertEquals(1, fixture.frame.raw.closeCalls)
        assertEquals(1, fixture.frame.confidence.closeCalls)
        assertTrue(fixture.events.isEmpty())
    }

    @Test
    fun preflightFullPrimaryMeasuresExistingSnapshotExtensionAndSkipsRaw() {
        val fixture = Fixture()
        val bundle = fixture.provider.acquirePreflightDepthBundle(fixture.frame,
            fullDepthTimingObserver = fixture.events::add)
        assertTrue("Successful Full timing finishes at actual close", fixture.events.isEmpty())
        val snapshot = bundle.toSnapshotAndClose()

        assertSnapshotIdentity(snapshot)
        assertTrue(snapshot.hasFreshFullDepth)
        assertNull(snapshot.rawDepth)
        assertEquals(0, fixture.frame.rawAcquisitions)
        assertEquals(0, fixture.frame.confidenceAcquisitions)
        assertEquals(1, fixture.frame.full.conversionCalls)
        assertEquals(1, fixture.frame.full.closeCalls)
        assertTiming(fixture.events.single(), FullDepthRequestPurpose.PREFLIGHT_PRIMARY)
    }

    @Test
    fun preflightBundleClosedWithoutConversionLeavesConversionUnobserved() {
        val fixture = Fixture()
        fixture.provider.acquirePreflightDepthBundle(fixture.frame,
            fullDepthTimingObserver = fixture.events::add).close()
        val timing = fixture.events.single()

        assertEquals(FullDepthRequestPurpose.PREFLIGHT_PRIMARY, timing.purpose)
        assertEquals(7L, timing.acquisitionDurationNs)
        assertTrue(timing.acquisitionSucceeded)
        assertNull(timing.conversionDurationNs)
        assertNull(timing.conversionSucceeded)
        assertEquals(13L, timing.closeDurationNs)
        assertEquals(true, timing.closeSucceeded)
        assertNull(timing.conversionAndCloseDurationNs)
        assertEquals(0, fixture.frame.full.conversionCalls)
        assertEquals(1, fixture.frame.full.closeCalls)
    }

    @Test
    fun fullAcquisitionFailureRetainsDepthFailureReasonAndNoConversionOrClose() {
        val fixture = Fixture()
        fixture.frame.fullUnavailable = true
        val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame,
            fullDepthTimingObserver = fixture.events::add)
        val timing = fixture.events.single()

        assertSnapshotIdentity(snapshot)
        assertTrue(snapshot.hasFreshMetricRawDepth)
        assertNull(snapshot.fullDepth)
        assertEquals(FullDepthRequestPurpose.RAW_AVAILABLE_SUPPLEMENT, timing.purpose)
        assertEquals(7L, timing.acquisitionDurationNs)
        assertFalse(timing.acquisitionSucceeded)
        assertNull(timing.conversionDurationNs)
        assertNull(timing.conversionSucceeded)
        assertNull(timing.closeDurationNs)
        assertNull(timing.closeSucceeded)
        assertNull(timing.conversionAndCloseDurationNs)
        assertEquals(1, fixture.provider.runtimeAcquisitionFailureCount(
            DepthAcquisitionStage.FULL_DEPTH, DepthAcquisitionFailureReason.NOT_YET_AVAILABLE))
        assertEquals(0, fixture.frame.full.closeCalls)
        assertEquals(1, fixture.frame.raw.closeCalls)
        assertEquals(1, fixture.frame.confidence.closeCalls)
    }

    @Test
    fun invalidReceiptsKeepUnqualifiedDepthWithoutReacquiringCpuImage() {
        for (kind in listOf("missing", "foreign", "expired")) {
            val fixture = Fixture()
            val evidence: CameraImageTimestampEvidence? = when (kind) {
                "missing" -> null
                "foreign" -> capture(ArCoreFrameProvider(fakeSession()), fixture.frame)
                else -> capture(fixture.provider, fixture.frame).also {
                    fixture.provider.invalidateRecognitionCameraImageTimestamps()
                }
            }
            val cpuAttemptsBefore = fixture.frame.cameraAcquisitions
            val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame, evidence,
                fullDepthTimingObserver = fixture.events::add)

            assertEquals(cpuAttemptsBefore, fixture.frame.cameraAcquisitions)
            assertEquals(FRAME_NS, snapshot.frameTimestampNs)
            assertNull(snapshot.cameraImageTimestampNs)
            assertTrue(snapshot.hasMetricRawDepth)
            assertFalse(snapshot.hasFreshMetricRawDepth)
            assertFalse(snapshot.hasFreshFullDepth)
            assertEquals(1, fixture.frame.rawAcquisitions)
            assertEquals(1, fixture.frame.fullAcquisitions)
            assertEquals(1, fixture.frame.raw.closeCalls)
            assertEquals(1, fixture.frame.confidence.closeCalls)
            assertEquals(1, fixture.frame.full.closeCalls)
            assertTiming(fixture.events.single(), FullDepthRequestPurpose.RAW_AVAILABLE_SUPPLEMENT)
        }
    }

    @Test
    fun closedSnapshotNeverReadsFrameOrAcquiresNativeImagesAndEmitsNoTiming() {
        val fixture = Fixture()
        fixture.provider.close()
        fixture.frame.forbidFrameAccess = true
        val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame,
            fullDepthTimingObserver = fixture.events::add)
        fixture.provider.acquireDepthBundle(fixture.frame, cameraImageTimestampEvidence = null,
            fullDepthTimingObserver = fixture.events::add).use { assertEquals(0L, it.frameTimestampNs) }

        assertEquals(0L, snapshot.frameTimestampNs)
        assertNull(snapshot.rawDepth)
        assertNull(snapshot.fullDepth)
        assertEquals(0, fixture.frame.cameraAcquisitions)
        assertEquals(0, fixture.frame.rawAcquisitions)
        assertEquals(0, fixture.frame.confidenceAcquisitions)
        assertEquals(0, fixture.frame.fullAcquisitions)
        assertEquals(0, fixture.clock.readCalls)
        assertTrue(fixture.events.isEmpty())
    }

    @Test
    fun fullConversionThrowClosesEveryAcquiredImageOnceAndReportsFailedConversion() {
        val fixture = Fixture()
        fixture.frame.full.failConversion = true
        try {
            fixture.provider.acquireDepthSnapshot(fixture.frame, fullDepthTimingObserver = fixture.events::add)
            fail("Actual Full conversion must propagate its original exception")
        } catch (error: IllegalStateException) {
            assertEquals("synthetic Full plane unavailable", error.message)
        }
        val timing = fixture.events.single()
        assertEquals(FullDepthRequestPurpose.RAW_AVAILABLE_SUPPLEMENT, timing.purpose)
        assertEquals(7L, timing.acquisitionDurationNs)
        assertTrue(timing.acquisitionSucceeded)
        assertEquals(11L, timing.conversionDurationNs)
        assertEquals(false, timing.conversionSucceeded)
        assertEquals(13L, timing.closeDurationNs)
        assertEquals(true, timing.closeSucceeded)
        assertEquals(24L, timing.conversionAndCloseDurationNs)
        assertEquals(1, fixture.frame.full.conversionCalls)
        assertEquals(1, fixture.frame.raw.closeCalls)
        assertEquals(1, fixture.frame.confidence.closeCalls)
        assertEquals(1, fixture.frame.full.closeCalls)
        assertEquals(1, fixture.frame.cameraImage.closeCalls)
    }

    @Test
    fun observerThrowDoesNotChangeSnapshotFailureSemanticsOrImageOwnership() {
        val fixture = Fixture()
        var observerCalls = 0
        val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame, fullDepthTimingObserver = {
            observerCalls++
            throw IllegalStateException("diagnostic observer failed")
        })

        assertSnapshotIdentity(snapshot)
        assertTrue(snapshot.hasFreshMetricRawDepth)
        assertTrue(snapshot.hasFreshFullDepth)
        assertEquals(1, observerCalls)
        assertNull(fixture.provider.consumeRuntimeAcquisitionFailure())
        assertEquals(1, fixture.frame.raw.closeCalls)
        assertEquals(1, fixture.frame.confidence.closeCalls)
        assertEquals(1, fixture.frame.full.closeCalls)
        assertEquals(1, fixture.frame.cameraImage.closeCalls)
    }

    @Test
    fun defaultObserverOffNeverReadsInjectedTimingClock() {
        val fixture = Fixture()
        val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame)

        assertSnapshotIdentity(snapshot)
        assertTrue(snapshot.hasFreshMetricRawDepth)
        assertTrue(snapshot.hasFreshFullDepth)
        assertEquals(0, fixture.clock.readCalls)
        assertEquals(1, fixture.frame.full.closeCalls)
        assertEquals(1, fixture.frame.raw.closeCalls)
        assertEquals(1, fixture.frame.confidence.closeCalls)
    }

    @Test
    fun conversionAndCloseFailuresKeepOriginalExceptionWithCloseSuppressed() {
        val fixture = Fixture()
        fixture.frame.full.failConversion = true
        fixture.frame.full.failClose = true
        val failure = runCatching {
            fixture.provider.acquireDepthSnapshot(fixture.frame, fullDepthTimingObserver = fixture.events::add)
        }.exceptionOrNull()

        assertEquals("synthetic Full plane unavailable", failure?.message)
        assertEquals(listOf("synthetic Full close failed"), failure?.suppressed?.map { it.message })
        val timing = fixture.events.single()
        assertEquals(false, timing.conversionSucceeded)
        assertEquals(false, timing.closeSucceeded)
        assertEquals(11L, timing.conversionDurationNs)
        assertEquals(13L, timing.closeDurationNs)
        assertEquals(24L, timing.conversionAndCloseDurationNs)
        assertEquals(1, fixture.frame.raw.closeCalls)
        assertEquals(1, fixture.frame.confidence.closeCalls)
        assertEquals(1, fixture.frame.full.closeCalls)
    }

    @Test
    fun throwingOrBackwardClockOnlyInvalidatesDurationsAndKeepsSemanticSuccess() {
        for (throwing in listOf(true, false)) {
            val fixture = Fixture()
            fixture.clock.throwReads = throwing
            fixture.clock.backward = !throwing
            val snapshot = fixture.provider.acquireDepthSnapshot(fixture.frame,
                fullDepthTimingObserver = fixture.events::add)
            val timing = fixture.events.single()

            assertSnapshotIdentity(snapshot)
            assertTrue(snapshot.hasFreshMetricRawDepth)
            assertTrue(snapshot.hasFreshFullDepth)
            assertTrue(timing.acquisitionSucceeded)
            assertEquals(true, timing.conversionSucceeded)
            assertEquals(true, timing.closeSucceeded)
            assertNull(timing.acquisitionDurationNs)
            assertNull(timing.conversionDurationNs)
            assertNull(timing.closeDurationNs)
            assertNull(timing.conversionAndCloseDurationNs)
            assertEquals(1, fixture.frame.full.closeCalls)
            assertNull(fixture.provider.consumeRuntimeAcquisitionFailure())
        }
    }

    @Test
    fun cameraCaptureKeepsEachCallTimingIncludingDepthErrorAndDoesNotReuseItForUntrackedFrame() {
        val fixture = Fixture()
        val success = requireNotNull(captureCameraTestFrame(fixture.provider, fixture.frame, profileFullDepth = true))
        assertSnapshotIdentity(success.snapshot)
        assertNull(success.depthError)
        assertTiming(requireNotNull(success.fullDepthTiming), FullDepthRequestPurpose.RAW_AVAILABLE_SUPPLEMENT)
        assertEquals(0, fixture.frame.cameraImage.closeCalls)
        success.image.close()
        assertEquals(1, fixture.frame.cameraImage.closeCalls)

        val profileOffFrame = FakeFrame(fixture.clock).apply { frameNs = 1_500_000_000L }
        val clockReadsBeforeOffCapture = fixture.clock.readCalls
        val profileOff = requireNotNull(captureCameraTestFrame(fixture.provider, profileOffFrame))
        assertEquals(profileOffFrame.frameNs, profileOff.snapshot.frameTimestampNs)
        assertTrue(profileOff.snapshot.hasFreshFullDepth)
        assertNull(profileOff.fullDepthTiming)
        assertEquals(clockReadsBeforeOffCapture, fixture.clock.readCalls)
        assertEquals(1, profileOffFrame.full.closeCalls)
        assertEquals(0, profileOffFrame.cameraImage.closeCalls)
        profileOff.image.close()
        assertEquals(1, profileOffFrame.cameraImage.closeCalls)

        val failedFrame = FakeFrame(fixture.clock).apply {
            frameNs = 2_000_000_000L
            full.failConversion = true
        }
        val failed = requireNotNull(captureCameraTestFrame(fixture.provider, failedFrame, profileFullDepth = true))
        assertEquals(failedFrame.frameNs, failed.snapshot.frameTimestampNs)
        assertNull(failed.snapshot.rawDepth)
        assertNull(failed.snapshot.fullDepth)
        assertEquals("synthetic Full plane unavailable", failed.depthError?.message)
        val failureTiming = requireNotNull(failed.fullDepthTiming)
        assertEquals(false, failureTiming.conversionSucceeded)
        assertEquals(true, failureTiming.closeSucceeded)
        assertEquals(1, failedFrame.full.closeCalls)
        assertEquals(0, failedFrame.cameraImage.closeCalls)
        failed.image.close()
        assertEquals(1, failedFrame.cameraImage.closeCalls)

        val untrackedFrame = FakeFrame(fixture.clock).apply {
            frameNs = 3_000_000_000L
            trackingState = TrackingState.PAUSED
        }
        val untracked = requireNotNull(captureCameraTestFrame(fixture.provider, untrackedFrame, profileFullDepth = true))
        assertEquals(untrackedFrame.frameNs, untracked.snapshot.frameTimestampNs)
        assertNull(untracked.snapshot.fullDepth)
        assertNull(untracked.fullDepthTiming)
        assertNull(untracked.depthError)
        assertEquals(0, untrackedFrame.rawAcquisitions)
        assertEquals(0, untrackedFrame.fullAcquisitions)
        assertEquals(0, untrackedFrame.cameraImage.closeCalls)
        untracked.image.close()
        assertEquals(1, untrackedFrame.cameraImage.closeCalls)
    }

    private fun assertSnapshotIdentity(snapshot: DepthFrameSnapshot) {
        assertEquals(FRAME_NS, snapshot.frameTimestampNs)
        assertEquals(CPU_NS, snapshot.cameraImageTimestampNs)
        snapshot.rawDepth?.let { assertEquals(CPU_NS, snapshot.rawDepthTimestampNs) }
        snapshot.fullDepth?.let {
            assertEquals(CPU_NS, snapshot.fullDepthTimestampNs)
            assertEquals(listOf(1_000, 1_000, 1_000, 1_000), it.millimeters.toList())
        }
    }

    private fun assertTiming(timing: FullDepthTiming, purpose: FullDepthRequestPurpose) {
        assertEquals(purpose, timing.purpose)
        assertEquals(7L, timing.acquisitionDurationNs)
        assertTrue(timing.acquisitionSucceeded)
        assertEquals(11L, timing.conversionDurationNs)
        assertEquals(true, timing.conversionSucceeded)
        assertEquals(13L, timing.closeDurationNs)
        assertEquals(true, timing.closeSucceeded)
        assertEquals(24L, timing.conversionAndCloseDurationNs)
    }

    private class Fixture {
        val clock = FakeClock()
        val frame = FakeFrame(clock)
        val events = mutableListOf<FullDepthTiming>()
        val provider = ArCoreFrameProvider(fakeSession(), timingClockNs = clock::read)
    }

    private class FakeClock {
        var now = 10_000L
        var readCalls = 0
        var throwReads = false
        var backward = false
        fun read(): Long {
            readCalls++
            check(!throwReads) { "diagnostic clock failed" }
            return if (backward) -now else now
        }
        fun advance(nanoseconds: Long) { now += nanoseconds }
    }

    private class FakeImage(private val clock: FakeClock, private val pixelStride: Int,
                            private val copyNs: Long, private val closeNs: Long) : Image() {
        var conversionCalls = 0
        var closeCalls = 0
        var failConversion = false
        var failClose = false
        var widthValue = 2
        override fun getWidth() = widthValue
        var heightValue = 2
        override fun getHeight() = heightValue
        override fun getFormat() = if (pixelStride == 2) 1144402265 else 35
        var stamp = CPU_NS
        override fun getTimestamp() = stamp
        override fun close() {
            closeCalls++
            clock.advance(closeNs)
            check(!failClose) { "synthetic Full close failed" }
        }
        override fun getPlanes(): Array<Plane> {
            conversionCalls++
            clock.advance(copyNs)
            check(!failConversion) { "synthetic Full plane unavailable" }
            return arrayOf(object : Plane() {
                override fun getPixelStride() = this@FakeImage.pixelStride
                override fun getRowStride() = 2 * pixelStride
                override fun getBuffer(): ByteBuffer = ByteBuffer.allocate(4 * pixelStride)
                    .order(ByteOrder.LITTLE_ENDIAN).apply {
                        repeat(4) { if (pixelStride == 2) putShort(1_000.toShort()) else put(255.toByte()) }
                        rewind()
                    }
            })
        }
    }

    private class FakeFrame(private val clock: FakeClock) : Frame() {
        val cameraImage = FakeImage(clock, 1, 0L, 0L)
        // Large distinct Raw/confidence costs prove they are excluded from Full-specific durations.
        val raw = FakeImage(clock, 2, 101L, 103L)
        val confidence = FakeImage(clock, 1, 107L, 109L)
        val full = FakeImage(clock, 2, 11L, 13L)
        var rawUnavailable = false
        var confidenceUnavailable = false
        var fullUnavailable = false
        var forbidFrameAccess = false
        var frameNs = FRAME_NS
        var trackingState = TrackingState.TRACKING
        var cameraAcquisitions = 0
        var rawAcquisitions = 0
        var confidenceAcquisitions = 0
        var fullAcquisitions = 0
        override fun getTimestamp(): Long { check(!forbidFrameAccess); return frameNs }
        override fun getCamera(): Camera { check(!forbidFrameAccess); return fakeCamera(trackingState) }
        override fun acquireCameraImage(): Image { cameraAcquisitions++; return cameraImage }
        override fun acquireRawDepthImage16Bits(): Image {
            rawAcquisitions++
            clock.advance(2L)
            if (rawUnavailable) throw NotYetAvailableException()
            return raw
        }
        override fun acquireRawDepthConfidenceImage(): Image {
            confidenceAcquisitions++
            clock.advance(3L)
            if (confidenceUnavailable) throw NotYetAvailableException()
            return confidence
        }
        override fun acquireDepthImage16Bits(): Image {
            check(rawAcquisitions == 0 || rawUnavailable || raw.closeCalls == 1) { "Raw must close before Full" }
            check(confidenceAcquisitions == 0 || confidenceUnavailable || confidence.closeCalls == 1)
            fullAcquisitions++
            clock.advance(7L)
            if (fullUnavailable) throw NotYetAvailableException()
            return full
        }
    }

    private companion object {
        const val FRAME_NS = 1_000_000_000L
        const val CPU_NS = 900_000_000L
        fun capture(provider: ArCoreFrameProvider, frame: Frame): CameraImageTimestampEvidence =
            requireNotNull(provider.acquireRecognitionCameraImageOrNull(frame)).let {
                it.image.close()
                it.timestampEvidence
            }
        fun fakeCamera(state: TrackingState): Camera = object : Camera() {
            override fun getTrackingState() = state
            override fun getPose() = Pose.IDENTITY
            override fun getImageIntrinsics(): CameraIntrinsics = object : CameraIntrinsics() {
                override fun getFocalLength() = floatArrayOf(500f, 500f)
                override fun getPrincipalPoint() = floatArrayOf(1f, 1f)
                override fun getImageDimensions() = intArrayOf(2, 2)
            }
        }
        fun fakeSession(): Session = object : Session() {
            override fun createAnchor(pose: Pose): Anchor = object : Anchor() {
                override fun getPose() = pose
                override fun getTrackingState() = TrackingState.TRACKING
                override fun detach() = Unit
            }
            override fun <T : Trackable> getAllTrackables(type: Class<T>): Collection<T> = emptyList()
        }
    }
}

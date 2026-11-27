package kr.co.hanium.dreamup.walksafe.report

import java.nio.ByteBuffer
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.OwnedYuvFrame
import kr.co.hanium.dreamup.walksafe.navigation.TrustedLocation
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.ReportFrameCaptureFacts
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class StationaryReportCaptureTest {
    @Test fun verifiedDamageProducesTheSameFrozenPhotoAndLocationWithoutAnyDepth() {
        val f = Fixture()
        val result = f.capture.evaluate(f.freeze(), MODEL, { true }) { image, timestamp, turns ->
            assertSame(f.image, image)
            assertEquals(FRAME_ID / 1_000_000L, timestamp)
            assertEquals(QUARTER_TURNS, turns)
            AndroidDetectionResult(listOf(f.damage))
        } as StationaryReportCapture.Result.Ready
        assertEquals(FRAME_ID, result.frameId)
        assertSame(f.damage, result.detection)
        assertSame(f.jpeg, result.jpeg)
        assertSame(f.facts, result.facts)
        assertEquals(1, f.encodes)
    }

    @Test fun missingDamageIsSeparateFromUnverifiedAndConflictingDetection() {
        val f = Fixture()
        assertEquals(StationaryReportCapture.Result.NoDamage, f.evaluate(f.freeze(), AndroidDetectionResult.empty()))
        assertEquals(StationaryReportCapture.Result.Unavailable, f.evaluate(f.freeze(), AndroidDetectionResult.unavailable()))
        assertEquals(StationaryReportCapture.Result.Unavailable, f.evaluate(f.freeze(),
            AndroidDetectionResult(listOf(f.damage), partial = true)))
        assertEquals(StationaryReportCapture.Result.Unavailable, f.evaluate(f.freeze(),
            AndroidDetectionResult(listOf(f.damage.copy(rawYoloClassId = 0)))))
        val conflictingState = f.damage.copy(className = "normal_tactile_block", rawYoloClassId = 0)
        assertEquals(StationaryReportCapture.Result.Unavailable, f.evaluate(f.freeze(),
            AndroidDetectionResult(listOf(f.damage, conflictingState))))
        assertEquals(0, f.encodes)
    }

    @Test fun ownershipAndFreshnessAreCheckedBeforeAndAfterInference() {
        val f = Fixture()
        val still = f.freeze()
        assertEquals(StationaryReportCapture.Result.Unavailable,
            f.capture.evaluate(still, MODEL, { false }) { _, _, _ -> error("invalid owner reached inference") })
        f.now = CAPTURE_ELAPSED + AndroidReportCandidatePolicy.REPORT_MAX_DETECTION_AGE_MS + 1
        assertEquals(StationaryReportCapture.Result.Unavailable,
            f.capture.evaluate(still, MODEL, { true }) { _, _, _ -> error("stale frame reached inference") })
        f.now = CAPTURE_ELAPSED
        var current = true
        assertEquals(StationaryReportCapture.Result.Unavailable,
            f.capture.evaluate(still, MODEL, { current }) { _, _, _ ->
                current = false
                AndroidDetectionResult(listOf(f.damage))
            })
        assertEquals(0, f.encodes)
    }

    private class Fixture {
        private val epoch = WalkRuntimeEpoch("stationary-report", 1L)
        val facts = ReportFrameCaptureFacts(CAPTURE_ELAPSED, TrustedLocation(37.0, 127.0, 8f, CAPTURE_ELAPSED),
            "actor", 2L, epoch)
        val image = OwnedYuvFrame.copyOf(100, 100, ByteBuffer.allocate(10_000), ByteBuffer.allocate(2_500),
            ByteBuffer.allocate(2_500), 100, 1, 50, 1)
        val damage = DetectionCandidate("damaged_tactile_block", .9f, RectNorm(.2f, .3f, .4f, .2f), rawYoloClassId = 1)
        val jpeg = byteArrayOf(-1, -40, -1, -39)
        var now = CAPTURE_ELAPSED + 50
        var encodes = 0
        val capture = StationaryReportCapture(
            elapsedRealtimeMs = { now },
            encodeJpeg = { frame -> assertSame(image, frame); encodes++; jpeg },
        )

        fun freeze() = StationaryReportCapture.Frozen(FRAME_ID, image, QUARTER_TURNS, CAPTURE_UTC, facts)

        fun evaluate(still: StationaryReportCapture.Frozen, result: AndroidDetectionResult = AndroidDetectionResult(listOf(damage))) =
            capture.evaluate(still, MODEL, { true }) { _, _, _ -> result }
    }

    private companion object {
        const val MODEL = "custom_tactile"
        const val FRAME_ID = 1_050_000_000L
        const val CAPTURE_ELAPSED = 1_050L
        const val CAPTURE_UTC = 51_050L
        const val QUARTER_TURNS = 1
    }
}

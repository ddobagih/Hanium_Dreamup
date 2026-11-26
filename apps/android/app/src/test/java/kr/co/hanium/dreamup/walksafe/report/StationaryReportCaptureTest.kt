package kr.co.hanium.dreamup.walksafe.report

import java.nio.ByteBuffer
import kr.co.hanium.dreamup.walksafe.depth.ConfidenceImage8
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.DepthImage16
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.FrozenImageToTextureCoordinateMapper
import kr.co.hanium.dreamup.walksafe.depth.ImageSize
import kr.co.hanium.dreamup.walksafe.depth.MotionContext
import kr.co.hanium.dreamup.walksafe.depth.Point2
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.OwnedYuvFrame
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualFrameKey
import kr.co.hanium.dreamup.walksafe.navigation.FrozenImageToDepthTransform
import kr.co.hanium.dreamup.walksafe.navigation.TactileProjectionContext
import kr.co.hanium.dreamup.walksafe.navigation.TrustedLocation
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.ArFrameGeometryFreezer
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.ReportFrameCaptureFacts
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class StationaryReportCaptureTest {
    @Test fun freshExactStillPassesTheRealCoordinateGateWithoutAnyRouteOrWalkingHistory() {
        val f = Fixture()
        val result = f.capture.evaluate(f.freeze(), MODEL, { true }) { image, timestamp, turns ->
            assertSame(f.image, image)
            assertEquals(FRAME_ID / 1_000_000L, timestamp)
            assertEquals(QUARTER_TURNS, turns)
            AndroidDetectionResult(listOf(f.damage))
        } as StationaryReportCapture.Result.Ready
        val (snapshot, frame) = result.capture
        assertEquals(DepthSource.ARCORE_RAW_DEPTH, result.depth.source)
        assertFalse(AndroidReportCandidatePolicy.isStableAutomaticDetection(result.depth))
        assertSame(snapshot.frameEvidence, frame.matchedEvidence)
        assertSame(f.damage, frame.depthDetections.single())
        assertSame(f.jpeg, snapshot.reportImage)
        assertSame(f.facts, snapshot.reportCaptureFacts)
        assertNull(frame.guidance.observation)
        assertNull(frame.guidance.decision.instruction)
        assertEquals("pass", AndroidReportCandidatePolicy.frozenFrameCoordinateGateStatus(
            result.depth, CAPTURE_UTC, f.jpeg, result.capture, currentGeometryVersion = { GEOMETRY },
        ))
        assertNull(AndroidReportCandidatePolicy.frozenFrameCoordinateGateStatus(
            result.depth, CAPTURE_UTC, f.jpeg.copyOf(), result.capture, currentGeometryVersion = { GEOMETRY },
        ))
        assertNull(AndroidReportCandidatePolicy.frozenFrameCoordinateGateStatus(
            result.depth, CAPTURE_UTC, f.jpeg, result.capture, currentGeometryVersion = { GEOMETRY + 1 },
        ))
        assertEquals(1, f.encodes)
    }

    @Test fun missingReprojectedAndMismatchedDepthCannotReachJpeg() {
        val f = Fixture()
        val noRawDepth = f.depth.copy(rawDepthTimestampNs = CAMERA_ID - 1, rawConfidenceTimestampNs = CAMERA_ID - 1)
        val noForeignCpuDepth = f.depth.copy(cameraImageTimestampNs = CAMERA_ID + 1)
        val noForeignFrameDepth = f.depth.copy(frameTimestampNs = FRAME_ID + 1)
        for (depth in listOf(null, noRawDepth, noForeignCpuDepth, noForeignFrameDepth)) {
            assertEquals(StationaryReportCapture.Result.DepthUnavailable, f.evaluate(f.freeze(depth)))
        }
        assertEquals(0, f.encodes)
    }

    @Test fun missingDamageIsSeparateFromUnverifiedAndConflictingDetection() {
        val f = Fixture()
        assertEquals(StationaryReportCapture.Result.NoDamage, f.evaluate(f.freeze(null), AndroidDetectionResult.empty()))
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
        private val key = VisualFrameKey(epoch.recoveryGeneration, FRAME_ID, CAMERA_ID, CAPTURE_ELAPSED, GEOMETRY)
        val facts = ReportFrameCaptureFacts(CAPTURE_ELAPSED, TrustedLocation(37.0, 127.0, 8f, CAPTURE_ELAPSED),
            "actor", 2L, epoch)
        val image = OwnedYuvFrame.copyOf(100, 100, ByteBuffer.allocate(10_000), ByteBuffer.allocate(2_500),
            ByteBuffer.allocate(2_500), 100, 1, 50, 1)
        val depth = DepthFrameSnapshot(FRAME_ID, DepthImage16(100, 100, IntArray(10_000) { 2_000 }),
            ConfidenceImage8(100, 100, ByteArray(10_000) { 255.toByte() }), null,
            rawDepthTimestampNs = CAMERA_ID, cameraImageTimestampNs = CAMERA_ID, rawConfidenceTimestampNs = CAMERA_ID)
        val damage = DetectionCandidate("damaged_tactile_block", .9f, RectNorm(.2f, .3f, .4f, .2f), rawYoloClassId = 1)
        val jpeg = byteArrayOf(-1, -40, -1, -39)
        var now = CAPTURE_ELAPSED + 50
        var encodes = 0
        val capture = StationaryReportCapture(
            geometry = ArFrameGeometryFreezer({ now }, { ImageSize(100, 100) }, { it.toString() }),
            elapsedRealtimeMs = { now },
            encodeJpeg = { frame -> assertSame(image, frame); encodes++; jpeg },
        )

        fun freeze(depth: DepthFrameSnapshot? = this.depth): StationaryReportCapture.Frozen {
            val evidence = depth?.let {
                val transform = requireNotNull(FrozenImageToDepthTransform.create(FRAME_ID,
                    listOf(Point2(0f, 0f), Point2(1f, 0f), Point2(0f, 1f), Point2(1f, 1f)), Point2(.5f, .5f)))
                DetectionFrameEvidence(FRAME_ID, FRAME_ID / 1_000_000L, it,
                    FrozenImageToTextureCoordinateMapper(FRAME_ID, transform, ImageSize(100, 100)),
                    TactileProjectionContext(FRAME_ID, null, null, null, null, null, null, null, CAPTURE_ELAPSED),
                    MotionContext(), navigationActive = false, tmapOnRoute = false,
                    visualFrameKey = key, imageQuarterTurns = QUARTER_TURNS, geometryVersion = GEOMETRY)
            }
            return StationaryReportCapture.Frozen(5, epoch, key, image, evidence, QUARTER_TURNS, CAPTURE_UTC, facts)
        }

        fun evaluate(still: StationaryReportCapture.Frozen, result: AndroidDetectionResult = AndroidDetectionResult(listOf(damage))) =
            capture.evaluate(still, MODEL, { true }) { _, _, _ -> result }
    }

    private companion object {
        const val MODEL = "custom_tactile"
        const val FRAME_ID = 1_050_000_000L
        const val CAMERA_ID = 1_050_400_000L
        const val CAPTURE_ELAPSED = 1_050L
        const val CAPTURE_UTC = 51_050L
        const val GEOMETRY = 2L
        const val QUARTER_TURNS = 1
    }
}

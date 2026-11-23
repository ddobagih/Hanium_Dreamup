package kr.co.hanium.dreamup.walksafe.inference.unknown

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackAction
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.FastSamDecoder
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.UnknownRuntimeAttachment
import kr.co.hanium.dreamup.walksafe.runtime.camera.ControlledModelDistanceComposition
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class ControlledModelDistanceLatencyTest {
    @Before fun requiresControlledDebugClone() {
        assumeTrue(kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK &&
            kr.co.hanium.dreamup.walksafe.BuildConfig.DEBUG)
    }

    @Test fun delayedMatchingPairProducesOneExplicitlyUnmeasuredStop() {
        val f = Trial(now = 3_900L)
        f.primary(atMs = 1_000L)
        assertNull(f.action)
        f.sam(atMs = 1_100L)
        val output = requireNotNull(f.action)
        assertEquals(MessageLevel.STOP, output.level)
        assertTrue(output.message.startsWith("시험 입력입니다. 실제 측정 거리가 아닙니다."))
        assertTrue(requireNotNull(f.canStart).invoke())
        f.owner = false
        assertFalse(requireNotNull(f.canStart).invoke())
    }

    @Test fun eitherExpiredCaptureOrWrongSamEpochCannotTriggerSpeech() {
        val f = Trial(now = 6_001L)
        f.primary(atMs = 1_000L)
        f.sam(atMs = 3_000L)
        assertNull(f.action)

        val g = Trial(now = 6_001L)
        g.primary(atMs = 3_000L)
        g.sam(atMs = 1_000L)
        assertNull(g.action)
        g.sam(atMs = 4_000L, epoch = 2L)
        assertNull(g.action)
    }

    @Test fun aSampleGapCannotStartLateOrTruncateAnAlreadyStartedTestUtterance() {
        val f = Trial(now = 3_900L)
        f.primary(atMs = 1_000L)
        f.sam(atMs = 1_100L)
        val nativeStartGate = requireNotNull(f.canStart)
        assertTrue(nativeStartGate())

        f.now = 7_200L
        f.primary(atMs = 7_100L)
        assertFalse(nativeStartGate())
        assertEquals(0, f.cancels)
        requireNotNull(f.nativeDone).invoke()
        assertEquals(1L, f.observedCompletions)
    }

    @Test fun losingTheTestOwnerStillCancelsTheIssuedUtterance() {
        val f = Trial(now = 3_900L)
        f.primary(atMs = 1_000L)
        f.sam(atMs = 1_100L)
        assertTrue(requireNotNull(f.canStart).invoke())

        f.owner = false
        f.primary(atMs = 3_900L)
        assertEquals(1, f.cancels)
        requireNotNull(f.nativeDone).invoke()
        assertEquals(0L, f.observedCompletions)
    }

    private class Trial(var now: Long) {
        var owner = true
        var action: FeedbackAction? = null
        var canStart: (() -> Boolean)? = null
        var nativeDone: (() -> Unit)? = null
        var cancels = 0
        val observedCompletions get() = composition.nativeDone
        private val region = RectNorm(.46f, .46f, .08f, .08f)
        private val composition = ControlledModelDistanceComposition(
            "person", region, 1.19f, 1L, 1L, 120_000L, { now }, { owner },
            request = { output, valid, done, _, _ ->
                check(action == null)
                action = output
                canStart = valid
                nativeDone = done
            },
            cancel = { cancels++ },
        )

        fun primary(atMs: Long) = composition.primary(
            AndroidDetectionResult(listOf(DetectionCandidate("person", .95f, region))),
            atMs * 1_000_000L, atMs,
        )

        fun sam(atMs: Long, epoch: Long = 1L) {
            val n = FastSamDecoder.ANCHORS
            val detections = FloatArray(FastSamDecoder.CHANNELS * n)
            detections[0] = .5f
            detections[n] = .5f
            detections[2 * n] = .2f
            detections[3 * n] = .2f
            detections[4 * n] = .95f
            detections[5 * n] = 1f
            val prototypes = FloatArray(FastSamDecoder.PROTO_SIZE * FastSamDecoder.PROTO_SIZE *
                FastSamDecoder.MASK_CHANNELS) { 1f }
            val mask = FastSamDecoder().decode(detections, prototypes, 64, 64)
            val ns = atMs * 1_000_000L
            val token = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, epoch, ns, ns, ns, ns,
                "camerax:$epoch:q0", 64, 64)
            val cpu = FastSamRuntimeOptions.Backend.CPU
            val options = FastSamRuntimeOptions(cpu, 1, false, Long.MAX_VALUE, 800, false)
            val runtime = FastSamRuntimeInfo(options, cpu, "", 1L, 0.0)
            composition.segmentation(FastSamResult(token, object : UnknownRuntimeAttachment {}, mask, runtime,
                now * 1_000_000L, 1L, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, null))
        }
    }
}

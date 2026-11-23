package kr.co.hanium.dreamup.walksafe.runtime.camera

import java.util.concurrent.atomic.AtomicBoolean
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.UnknownRuntimeAttachment

/** Non-metric capture. No AR receipt, tracked point, measured depth or warning authority is created. */
internal class CameraXSamAttachment(
    val token: FastSamFrameToken,
    private val current: () -> Boolean,
    private val clockNs: () -> Long,
    private val dispatch: (() -> Unit) -> Unit,
    private val present: (FastSamResult<UnknownRuntimeAttachment>) -> Unit,
) : UnknownRuntimeAttachment {
    private val consumed = AtomicBoolean(false)
    fun deliver(result: FastSamResult<UnknownRuntimeAttachment>) {
        if (result.token !== token || !consumed.compareAndSet(false, true)) return
        if (!current() || !token.isFreshAt(clockNs(), INFORMATIONAL_RETENTION_MS)) return
        dispatch {
            if (current() && token.isFreshAt(clockNs(), INFORMATIONAL_RETENTION_MS)) present(result)
        }
    }
    companion object {
        const val MAX_AGE_MS = 800L
        // History of a completed source capture, never current geometry or risk authority.
        const val INFORMATIONAL_RETENTION_MS = 5_000L
        fun submit(capture: CameraFallbackFrameCapture,
            service: FastSamRuntimeService<UnknownRuntimeAttachment>, current: () -> Boolean,
            nowNs: () -> Long, dispatch: (() -> Unit) -> Unit,
            fence: FastSamRuntimeService.AdmissionFence,
            present: (FastSamResult<UnknownRuntimeAttachment>) -> Unit): Boolean {
            if (!current() || !service.isReady || capture.imageTimestampNs <= 0L) return false
            val at = nowNs()
            val input = capture.copyOwnedInputAndClose() ?: return false
            // Conversion uses owned plane copies, after the original ImageProxy has closed.
            val rgb = input.cameraFrame.toArgb()
            val token = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, service.sessionEpoch,
                input.imageTimestampNs, input.imageTimestampNs, input.imageTimestampNs, at,
                "camerax:${service.sessionEpoch}:q${input.imageQuarterTurns}", rgb.width, rgb.height)
            if (!current() || !token.isFreshAt(nowNs(), MAX_AGE_MS) || !service.isReady) return false
            val attachment = CameraXSamAttachment(token, current, nowNs, dispatch, present)
            val admission = service.submitOwnedArgb(rgb.width, rgb.height, rgb.pixels, token, attachment, fence)
            return admission == FastSamRuntimeService.Admission.ACCEPTED ||
                admission == FastSamRuntimeService.Admission.REPLACED_PENDING
        }
    }
}

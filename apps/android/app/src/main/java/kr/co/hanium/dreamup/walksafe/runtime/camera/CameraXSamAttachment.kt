package kr.co.hanium.dreamup.walksafe.runtime.camera

import java.util.concurrent.atomic.AtomicBoolean
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.UnknownRuntimeAttachment

/** A non-metric capture; only its age and count cross to the display, never masks or depth. */
internal class CameraXSamAttachment(
    private val token: FastSamFrameToken,
    private val current: () -> Boolean,
    private val clockNs: () -> Long,
    private val dispatch: (() -> Unit) -> Unit,
    private val retired: () -> Unit,
    private val present: (Display) -> Unit,
) : UnknownRuntimeAttachment {
    internal data class Display(val capturedAtMs: Long, val serviceEpoch: Long, val maskCount: Int)

    private val consumed = AtomicBoolean(false)

    fun deliver(result: FastSamResult<UnknownRuntimeAttachment>) {
        if (result.token !== token || !consumed.compareAndSet(false, true)) return
        if (!isCurrent()) { retired(); return }
        val display = Display(token.capturedElapsedNs / NANOS_PER_MS, token.sessionEpoch, result.masks.size)
        try {
            dispatch { if (isCurrent()) present(display) else retired() }
        } catch (_: RuntimeException) {
            // A retiring UI dispatcher does not invalidate the checked native model.
            retired()
        }
    }

    private fun isCurrent() = token.isFreshAt(clockNs(), INFORMATIONAL_RETENTION_MS) &&
        runCatching(current).getOrDefault(false)

    companion object {
        private const val NANOS_PER_MS = 1_000_000L
        const val MAX_INPUT_AGE_MS = 800L
        const val INFORMATIONAL_RETENTION_MS = 5_000L

        fun submit(
            capture: CameraFallbackFrameCapture,
            capturedAtMs: Long,
            service: FastSamRuntimeService<UnknownRuntimeAttachment>,
            current: () -> Boolean,
            clockNs: () -> Long,
            dispatch: (() -> Unit) -> Unit,
            fence: FastSamRuntimeService.AdmissionFence,
            retired: () -> Unit,
            present: (Display) -> Unit,
        ): FastSamRuntimeService.Admission {
            if (!current() || fence.isRetired) return FastSamRuntimeService.Admission.RETIRED
            if (!service.isReady) return FastSamRuntimeService.Admission.NOT_READY
            if (capture.imageTimestampNs <= 0L || clockNs() / NANOS_PER_MS - capturedAtMs !in 0L..MAX_INPUT_AGE_MS)
                return FastSamRuntimeService.Admission.STALE
            val input = capture.copyOwnedInputAndClose() ?: return FastSamRuntimeService.Admission.NOT_READY
            // Conversion uses owned plane copies after the original ImageProxy has closed.
            if (!current()) return FastSamRuntimeService.Admission.RETIRED
            val rgb = input.cameraFrame.toArgb()
            val token = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, service.sessionEpoch,
                input.imageTimestampNs, input.imageTimestampNs, input.imageTimestampNs, capturedAtMs * NANOS_PER_MS,
                "camerax:q${input.imageQuarterTurns}", rgb.width, rgb.height)
            if (!current()) return FastSamRuntimeService.Admission.RETIRED
            if (!token.isFreshAt(clockNs(), MAX_INPUT_AGE_MS)) return FastSamRuntimeService.Admission.STALE
            return service.submitOwnedArgbIfCurrent(rgb.width, rgb.height, rgb.pixels, token,
                CameraXSamAttachment(token, current, clockNs, dispatch, retired, present), fence)
        }
    }
}

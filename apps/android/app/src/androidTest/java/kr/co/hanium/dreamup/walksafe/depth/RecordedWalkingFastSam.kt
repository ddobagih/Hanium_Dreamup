package kr.co.hanium.dreamup.walksafe.depth

import android.content.Context
import android.os.SystemClock
import java.io.Closeable
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeOptions
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionDiagnosticScope
import org.json.JSONObject

/** Keep one native owner for a replay. Submit one capture at a time and validate its callback. */
internal class WalkingFastSamModel(context: Context, ownerContext: Context? = null) : Closeable {
    data class Inference(
        val admission: FastSamRuntimeService.Admission,
        val result: FastSamResult<String>? = null,
        val discardReason: String? = null,
    )

    private data class Completion(
        val result: FastSamResult<String>? = null,
        val discardedToken: FastSamFrameToken? = null,
        val discard: String? = null,
        val failed: Throwable? = null,
    )

    private val queue = LinkedBlockingQueue<Completion>()
    private val listener = object : FastSamRuntimeService.Listener<String> {
        override fun onResult(result: FastSamResult<String>) { queue.add(Completion(result = result)) }
        override fun onError(error: Throwable) { queue.add(Completion(failed = error)) }
        override fun onDiscard(token: FastSamFrameToken, reason: String) {
            queue.add(Completion(discardedToken = token, discard = reason))
        }
    }
    private val options = FastSamRuntimeOptions(FastSamRuntimeOptions.Backend.CPU, 1, false,
        SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(45),
        UnknownObjectFeedbackPolicy.MAX_SOURCE_AGE_MS, false)
    private val service = FastSamRuntimeService(ownerContext ?: VisionDiagnosticScope(context).context("walking-secondary"),
        1L, options, listener)
    val sessionEpoch: Long get() = service.sessionEpoch

    fun start() { service.start().get(25, TimeUnit.SECONDS) }

    fun infer(width: Int, height: Int, pixels: IntArray, token: FastSamFrameToken, id: String): Inference {
        val admission = service.submitArgb(width, height, pixels, token, id)
        if (admission != FastSamRuntimeService.Admission.ACCEPTED) return Inference(admission)
        val completion = checkNotNull(queue.poll(25, TimeUnit.SECONDS)) { "Missing model completion for $id" }
        completion.failed?.let { throw it }
        service.consumerIdleFuture().get(15, TimeUnit.SECONDS)
        val result = completion.result
        if (result != null) {
            check(result.token == token && result.attachment == id) { "Model returned a different capture for $id" }
        } else {
            check(completion.discardedToken == token) { "Model discarded a different capture for $id" }
        }
        return Inference(admission, result, completion.discard)
    }

    override fun close() { service.closeAsync().get(15, TimeUnit.SECONDS) }
}

internal fun walkingFullDepthSnapshot(frame: JSONObject, input: File, token: FastSamFrameToken, cameraMs: Long): DepthFrameSnapshot {
    val surface = readReplayDepth(frame, File(input, frame.getString("id") + ".u16"))
    // This per-frame optical frame calibrates a ray. It supplies no common world anchor,
    // gravity, wearer displacement, traversable plane, or ARCore Raw confidence.
    val pose = CameraPoseEvidence(token.frameId, cameraMs, 0f, 0f, 0f, 0f, 0f, -1f, CameraImageProjection(
        token.width, token.height, frame.getDouble("fx").toFloat(), frame.getDouble("fy").toFloat(),
        frame.getDouble("cx").toFloat(), frame.getDouble("cy").toFloat(), 1f, 0f, 0f, 0f, 1f, 0f))
    return DepthFrameSnapshot(token.frameId, null, null, surface, cameraPoseEvidence = pose,
        fullDepthTimestampNs = token.cpuImageTimestampNs, cameraImageTimestampNs = token.cpuImageTimestampNs)
}

internal fun frozenWalkingFullDepth(frame: JSONObject, input: File, token: FastSamFrameToken, cameraMs: Long): FrozenUnknownDepthCapture {
    val depth = walkingFullDepthSnapshot(frame, input, token, cameraMs)
    return checkNotNull(FrozenUnknownDepthCapture.freeze(token, depth, doubleArrayOf(
        1.0 / token.width, 0.0, 0.0, 0.0, 1.0 / token.height, 0.0, 0.0, 0.0, 1.0), token.frameId))
}

package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import android.content.Context
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kr.co.hanium.dreamup.walksafe.UprightCameraImage
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.inference.OwnedYuvFrame
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch

internal data class AdvisoryOwner(val frameGeneration: Int, val epoch: WalkRuntimeEpoch,
    val lease: Any, val geometry: Long, val panel: Long, val turns: Int)
internal data class AdvisoryCapture(val owner: AdvisoryOwner, val frameId: Long, val capturedAt: Long,
    val sensorWidth: Int, val sensorHeight: Int) {
    fun canDisplay(owner: AdvisoryOwner, currentFrameId: Long, now: Long) =
        this.owner == owner && frameId in 1L..currentFrameId && DonorAdvisory.fresh(now, capturedAt)
}
internal data class AdvisoryResult(val capture: AdvisoryCapture, val boxes: List<AdvisoryBox>,
    val surfaceRanges: Map<AdvisoryBox, AdvisorySurfaceRange> = emptyMap())

/** One claimed frame, never a pending image. Session creation, inference and close serialize here. */
internal class AdvisoryLane(context: Context, private val clock: () -> Long) : AutoCloseable {
    private val app = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "e7-advisory").apply {
        priority = Thread.MIN_PRIORITY
    } }
    private val lock = Any()
    private var closed = false
    private var busy = false
    private var disabled = false
    private var lastStart = -1L
    private var version = 0L
    private var engine: AndroidDonorEngine? = null // worker only
    @Volatile var latest: AdvisoryResult? = null
        private set

    fun offer(capture: AdvisoryCapture, frame: OwnedYuvFrame, primary: List<DetectionCandidate>,
        hot: Boolean, rawDepth: AdvisoryRawDepthReader? = null, current: () -> Boolean) {
        if (hot || !current() || !DonorAdvisory.fresh(clock(), capture.capturedAt) ||
            frame.width != capture.sensorWidth || frame.height != capture.sensorHeight) return
        val turns = capture.owner.turns
        if (turns !in 0..3) return
        val w = if (turns % 2 == 0) frame.width else frame.height
        val h = if (turns % 2 == 0) frame.height else frame.width
        synchronized(lock) {
            if (busy || closed || disabled) return
            val now = clock()
            if (lastStart >= 0 && now - lastStart < 2000L) return
            val base = DonorAdvisory.primaryBoxes(primary, w, h, turns)
            if (!DonorAdvisory.due(now, lastStart, DonorAdvisory.occupied(base, w, h), hot)) return
            busy = true
            lastStart = now
            val ownedVersion = version
            try {
                executor.execute {
                    fun valid() = current() && DonorAdvisory.fresh(clock(), capture.capturedAt) &&
                        synchronized(lock) { !closed && version == ownedVersion }
                    try {
                        if (!valid()) return@execute
                        val active = engine ?: AndroidDonorEngine(app).also { engine = it }
                        val rgb = UprightCameraImage.rotate(frame.toArgb(), turns)
                        if (!valid()) return@execute
                        val boxes = DonorAdvisory.extras(base, active.infer(rgb, ::valid), w, h)
                        val ranges = runCatching {
                            rawDepth?.read()?.let { evidence ->
                                val budgetStart = clock()
                                fun depthLive() = rawDepth.isSelected() && clock().let {
                                    it - budgetStart in 0L..40L && it - capture.capturedAt in 0L..AdvisorySurfaceRange.MAX_AGE_MS
                                }
                                buildMap {
                                    for (box in boxes.take(kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay.MAX_BOXES)) {
                                        if (!depthLive() || !valid()) break
                                        evidence.surfaceRange(box, ::depthLive)?.let { put(box, it) }
                                    }
                                }
                            }
                        }.getOrNull().orEmpty()
                        fun publish(measured: Map<AdvisoryBox, AdvisorySurfaceRange>) {
                            synchronized(lock) {
                                val now = clock()
                                if (!closed && version == ownedVersion && DonorAdvisory.fresh(now, capture.capturedAt)) {
                                    latest = AdvisoryResult(capture, boxes, measured.takeIf {
                                        now - capture.capturedAt in 0L..AdvisorySurfaceRange.MAX_AGE_MS
                                    }.orEmpty())
                                }
                            }
                        }
                        if (!valid()) return@execute
                        // The exact selection and range write are atomic with replacement. Do not
                        // wait or retry the missing depth, and keep publishing the independent boxes.
                        val publishedWithDepth = ranges.isNotEmpty() && runCatching {
                            rawDepth?.publishIfCurrent { publish(ranges) } == true
                        }.getOrDefault(false)
                        if (!publishedWithDepth && valid()) publish(emptyMap())
                    } catch (failure: Exception) {
                        disable(failure)
                    } catch (failure: LinkageError) {
                        disable(failure)
                    } finally { synchronized(lock) { busy = false } }
                }
            } catch (_: RejectedExecutionException) { busy = false }
        }
    }

    private fun disable(error: Throwable) {
        synchronized(lock) { disabled = true; latest = null }
        Log.w("E7Advisory", "Helper disabled: ${error.javaClass.simpleName}")
        closeEngine()
    }

    private fun closeEngine() {
        val old = engine
        engine = null
        try { old?.close() } catch (_: Exception) { /* never affect guidance */ }
    }

    fun retire() = synchronized(lock) {
        version++
        latest = null
        // A future offer is serially behind this cleanup, never behind another image.
        if (!closed) executor.execute { closeEngine() }
    }

    override fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            latest = null
            executor.execute { closeEngine() }
            executor.shutdown()
        }
    }
}

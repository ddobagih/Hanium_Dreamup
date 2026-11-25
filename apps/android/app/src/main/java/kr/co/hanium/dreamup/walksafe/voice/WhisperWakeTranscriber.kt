package kr.co.hanium.dreamup.walksafe.voice

import android.content.Context
import android.util.Log
import java.io.Closeable
import java.text.Normalizer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Single-owner wake-only stream. Audio is held in memory, never saved. */
internal class WhisperWakeTranscriber(
    private val context: Context,
    private val isInputSuppressed: () -> Boolean,
    private val listener: VoskStreamingListener,
    private val inputGeneration: () -> Long?,
) : Closeable {
    private data class Chunk(val pcm: ShortArray, val generation: Long?, val suppressed: Boolean)
    private class Run(val id: Long) {
        val live = AtomicBoolean(true)
        val queue = ArrayBlockingQueue<Chunk>(250) // 5 s at 20 ms; overflow is a reported failure.
        @Volatile var source: AndroidPcmAudioSource? = null
    }
    private val lock = Any()
    private var current: Run? = null
    private var closed = false
    private val nextId = AtomicLong()

    fun start(onRunReserved: (Long) -> Unit = {}): Long? {
        val run = synchronized(lock) {
            if (closed || current != null) return null
            Run(nextId.incrementAndGet()).also { current = it }
        }
        try { onRunReserved(run.id) } catch (e: Throwable) { stop(); return null }
        Thread({ work(run) }, "whisper-wake-experiment").start()
        return run.id
    }
    fun isRunning(): Boolean = synchronized(lock) { current?.live?.get() == true }
    fun stop() {
        val run = synchronized(lock) { current.also { current = null } } ?: return
        run.live.set(false)
        run.source?.stop()
    }
    override fun close() { synchronized(lock) { closed = true }; stop() }

    private fun work(run: Run) {
        var owns = false
        var engine: WhisperWakeNative? = null
        try {
            // Native library keeps one model context, so do not run two decoders at once.
            while (run.live.get() && !owns) owns = nativeOwner.tryAcquire(200, TimeUnit.MILLISECONDS)
            if (!run.live.get()) return
            engine = WhisperWakeNative()
            val dir = WhisperWakeAssets.prepare(context)
            if (!engine.loadModel(dir.resolve("model.bin").path) || !engine.loadVad(dir.resolve("vad.bin").path)) error("model unavailable")
            if (!run.live.get()) return
            val source = AndroidPcmAudioSource(context, { pcm ->
                if (run.live.get()) {
                    val generation = runCatching(inputGeneration).getOrNull()
                    val suppressed = runCatching(isInputSuppressed).getOrDefault(true)
                    if (!run.queue.offer(Chunk(pcm, generation, suppressed))) {
                        if (run.live.compareAndSet(true, false)) listener.onError(run.id, VoskStreamingError.AUDIO_READ_FAILED)
                    }
                }
            }, { code ->
                if (run.live.compareAndSet(true, false)) listener.onError(run.id, voskAudioInputFailure(code))
            })
            val started = synchronized(lock) {
                if (current !== run || !run.live.get()) false else {
                    run.source = source
                    source.start()
                    true
                }
            }
            if (!started || !run.live.get()) return
            listener.onReady(run.id)
            var audio = ShortArray(0)
            var generation: Long? = null
            var lastEnd = 0
            var nextCheck = 3200
            while (run.live.get()) {
                val chunk = run.queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (chunk.suppressed || runCatching(isInputSuppressed).getOrDefault(true) ||
                    chunk.generation != generation) {
                    audio = ShortArray(0); lastEnd = 0; nextCheck = 3200; generation = chunk.generation
                    if (chunk.suppressed || runCatching(isInputSuppressed).getOrDefault(true)) continue
                }
                audio += chunk.pcm
                if (audio.size > 128000) {
                    val drop = audio.size - 128000
                    audio = audio.copyOfRange(drop, audio.size)
                    lastEnd = (lastEnd - drop).coerceAtLeast(0)
                    nextCheck = (nextCheck - drop).coerceAtLeast(0)
                }
                if (audio.size < nextCheck) continue
                nextCheck = audio.size + 3200
                val ranges = engine.segments(audio) ?: error("VAD failed")
                for (i in ranges.indices step 2) {
                    val a = ranges[i].coerceIn(0, audio.size)
                    val b = ranges[i + 1].coerceIn(0, audio.size)
                    if (b <= lastEnd + 512 || b >= audio.size - 512 || b <= a) continue
                    lastEnd = b
                    if (b - a > 76800) { Log.w(TAG, "long wake segment rejected"); continue }
                    val capturedGeneration = generation
                    val started = android.os.SystemClock.elapsedRealtime()
                    val text = engine.transcribe(audio.copyOfRange(a, b))
                    val duration = android.os.SystemClock.elapsedRealtime() - started
                    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
                        .replace(Regex("[\\p{P}]"), " ").trim().replace(Regex("\\s+"), " ")
                    val hit = normalized in setOf("길라잡이", "길라 잡이", "길라자비", "빌라잡이", "빌라자비")
                    // Test diagnostics contain no transcript or recording.
                    Log.i(TAG, "result hit=$hit inferenceMs=$duration")
                    if (hit && run.live.get() && !runCatching(isInputSuppressed).getOrDefault(true) &&
                        capturedGeneration == runCatching(inputGeneration).getOrNull()) {
                        listener.onWakeDetected(run.id, capturedGeneration)
                    }
                }
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "wake experiment failed", failure)
            if (run.live.compareAndSet(true, false)) listener.onError(run.id, VoskStreamingError.INFERENCE_FAILED)
        } finally {
            run.live.set(false)
            runCatching { run.source?.stop() }
            runCatching { engine?.release() }
            if (owns) nativeOwner.release()
            synchronized(lock) { if (current === run) current = null }
        }
    }
    companion object {
        private const val TAG = "WhisperWakeTest"
        // JNI stores process-wide native contexts, shared with the VAD-only command recorder.
        internal val nativeOwner = java.util.concurrent.Semaphore(1)
    }
}

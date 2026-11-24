package kr.co.hanium.dreamup.walksafe.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kr.co.hanium.dreamup.walksafe.voice.input.GatewayVoiceRecorder

/** Records a single server command. The command detector only loads Silero, never the ASR decoder. */
internal class ServerCommandRecorder(
    private val context: Context,
    private val onLimit: () -> Unit,
    private val onFailure: (VoiceInputFailure) -> Unit,
    private val onSpeechEnded: () -> Unit,
) : GatewayVoiceRecorder {
    private val main = Handler(Looper.getMainLooper())
    private val clip = CommandSpeechClip()
    private val failure = AtomicReference<(() -> Unit)?>(null)
    @Volatile private var active = false
    private var used = false
    private var startedAt = 0L
    private val deadline = Runnable { if (active) terminate(onLimit) }
    private val source = AndroidPcmAudioSource(context, { pcm ->
        synchronized(clip) {
            if (active && !clip.append(pcm)) reject(onLimit)
        }
    }, { code ->
        val failure = when (code) {
            PCM_INPUT_ROUTE_CHANGED_CODE -> VoiceInputFailure.ROUTE_CHANGED
            PCM_INPUT_SILENCED_CODE -> VoiceInputFailure.SILENCED
            else -> VoiceInputFailure.CAPTURE_FAILED
        }
        reject { onFailure(failure) }
    })

    private fun reject(action: () -> Unit) {
        synchronized(clip) {
            if (active && failure.compareAndSet(null, action)) main.post { if (active) terminate(action) }
        }
    }

    override val isRecording: Boolean get() = active

    override fun start(): Boolean {
        if (used) return false
        used = true
        active = true
        try {
            source.start()
            startedAt = SystemClock.elapsedRealtime()
            main.postDelayed(deadline, CommandSpeechClip.LIMIT_MS.toLong())
            Thread(::monitor, "walkmate-command-vad").start()
            return true
        } catch (e: Exception) {
            cancel()
            return false
        }
    }

    private fun monitor() {
        val owner = WhisperWakeTranscriber.nativeOwner
        var owns = false
        var native: WhisperWakeNative? = null
        try {
            while (active && failure.get() == null && !owns) owns = owner.tryAcquire(100, TimeUnit.MILLISECONDS)
            if (!active || failure.get() != null) return
            native = WhisperWakeNative()
            check(native.loadVad(WhisperWakeAssets.prepareVad(context).path))
            val detector = CommandSpeechEndDetector()
            var end = CommandSpeechClip.STEP
            while (active && failure.get() == null) {
                val window = clip.window(end)
                if (window == null) {
                    Thread.sleep(40)
                    continue
                }
                val decision = detector.observe(end, checkNotNull(native.segments(window)))
                // Catch up through every buffered window before deciding on a pause.
                if (decision != CommandSpeechEnd.LISTENING && clip.size() - end < CommandSpeechClip.STEP) {
                    val checkedEnd = end
                    main.post {
                        if (active && failure.get() == null && clip.size() - checkedEnd < CommandSpeechClip.STEP) {
                            if (decision == CommandSpeechEnd.FINISHED) onSpeechEnded()
                            else terminate { onFailure(VoiceInputFailure.NO_SPEECH) }
                        }
                    }
                }
                end += CommandSpeechClip.STEP
            }
        } catch (e: Exception) {
            reject { onFailure(VoiceInputFailure.CAPTURE_FAILED) }
        } catch (e: LinkageError) {
            reject { onFailure(VoiceInputFailure.CAPTURE_FAILED) }
        } finally {
            try { native?.release() } finally { if (owns) owner.release() }
        }
    }

    private fun retire() {
        synchronized(clip) { active = false }
        main.removeCallbacks(deadline)
        // The input driver can block in release; keep it off the UI thread.
        Thread({ source.stop() }, "walkmate-command-mic-release").start()
    }

    private fun terminate(action: () -> Unit) {
        cancel()
        action()
    }

    override fun stop(): File? {
        if (!active) return null
        if (SystemClock.elapsedRealtime() - startedAt >= CommandSpeechClip.LIMIT_MS) {
            terminate(onLimit)
            return null
        }
        retire()
        failure.get()?.let {
            clip.clear()
            it()
            return null
        }
        var file: File? = null
        try {
            file = File.createTempFile("walksafe-command-", ".wav", context.cacheDir)
            clip.writeWave(file)
            return file
        } catch (e: Exception) {
            file?.delete()
            return null
        } finally {
            clip.clear()
        }
    }

    override fun cancel() {
        if (active) retire()
        clip.clear()
    }
}

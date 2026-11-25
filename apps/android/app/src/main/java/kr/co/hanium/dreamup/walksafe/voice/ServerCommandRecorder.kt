package kr.co.hanium.dreamup.walksafe.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.concurrent.TimeUnit
import kr.co.hanium.dreamup.walksafe.voice.input.GatewayVoiceRecorder

/** One server command; only the on-device Silero VAD, not the Whisper ASR model, is loaded. */
internal class ServerCommandRecorder(
    private val context: Context,
    private val onLimit: () -> Unit,
    private val onFailure: (VoiceInputFailure) -> Unit,
    private val onSpeechEnded: () -> Unit,
) : GatewayVoiceRecorder {
    private val main = Handler(Looper.getMainLooper())
    private val clip = CommandSpeechClip()
    @Volatile private var active = false
    @Volatile private var rejection: (() -> Unit)? = null
    @Volatile private var sawSpeech = false
    private var used = false
    private var startedAt = 0L
    private val deadline = Runnable { if (active) terminate(rejection ?: onLimit) }
    private val source = AndroidPcmAudioSource(context, { pcm ->
        synchronized(clip) {
            if (active && rejection == null && !clip.append(pcm)) reject(onLimit)
        }
        pcm.fill(0)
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
            if (!active || rejection != null) return
            rejection = action
        }
        main.post { if (active) terminate(action) }
    }

    override val isRecording: Boolean get() = active

    override fun start(): Boolean {
        if (used) return false
        used = true
        startedAt = SystemClock.elapsedRealtime()
        active = true
        try {
            source.start()
            main.postDelayed(deadline, remainingMillis().coerceAtLeast(0L))
            Thread(::monitor, "walksafe-command-vad").start()
            return true
        } catch (_: Exception) {
            cancel()
            return false
        }
    }

    private fun remainingMillis(): Long = CommandSpeechClip.LIMIT_MS - (SystemClock.elapsedRealtime() - startedAt)

    private fun monitor() {
        val owner = WhisperWakeTranscriber.nativeOwner
        var owns = false
        var native: WhisperWakeNative? = null
        var window = ShortArray(CommandSpeechClip.STEP)
        try {
            while (active && rejection == null && !owns) owns = owner.tryAcquire(100, TimeUnit.MILLISECONDS)
            if (!active || rejection != null) return
            val model = WhisperWakeAssets.prepareVad(context)
            if (!active || rejection != null) return
            val engine = WhisperWakeNative().also { native = it }
            check(engine.loadVad(model.path))
            val detector = CommandSpeechEndDetector()
            var end = CommandSpeechClip.STEP
            while (active && rejection == null) {
                val ready = synchronized(clip) { active && clip.copyWindow(end, window) }
                if (!ready) {
                    Thread.sleep(40)
                    continue
                }
                val decision = detector.observe(end, checkNotNull(engine.segments(window)))
                sawSpeech = detector.sawSpeech
                val checkedEnd = end
                // Consider a pause only after every fully buffered window has been analyzed.
                fun caughtUp() = synchronized(clip) { clip.size - checkedEnd < CommandSpeechClip.STEP }
                if (decision != CommandSpeechEnd.LISTENING && caughtUp()) {
                    main.post {
                        if (active && rejection == null && caughtUp()) {
                            when {
                                remainingMillis() <= 0L -> terminate(onLimit)
                                decision == CommandSpeechEnd.FINISHED -> onSpeechEnded()
                                else -> terminate { onFailure(VoiceInputFailure.NO_SPEECH) }
                            }
                        }
                    }
                }
                end += CommandSpeechClip.STEP
                if (window.size < CommandSpeechClip.WINDOW) {
                    window.fill(0)
                    window = ShortArray(end)
                }
            }
        } catch (_: Exception) {
            reject { onFailure(VoiceInputFailure.VAD_UNAVAILABLE) }
        } catch (_: LinkageError) {
            reject { onFailure(VoiceInputFailure.VAD_UNAVAILABLE) }
        } finally {
            window.fill(0)
            try { runCatching { native?.release() } } finally { if (owns) owner.release() }
        }
    }

    private fun retire() {
        synchronized(clip) { active = false }
        main.removeCallbacks(deadline)
        // AndroidPcmAudioSource retains the process microphone lease until physical release.
        Thread({ source.stop() }, "walksafe-command-mic-release").start()
    }

    private fun terminate(action: () -> Unit) {
        cancel()
        action()
    }

    override fun stop(): File? {
        if (!active) return null
        retire()
        val terminal = rejection ?: when {
            remainingMillis() <= 0L -> onLimit
            !sawSpeech -> ({ onFailure(VoiceInputFailure.NO_SPEECH) })
            else -> null
        }
        if (terminal != null) {
            clip.clear()
            terminal()
            return null
        }
        var file: File? = null
        try {
            file = File.createTempFile("walksafe-command-", ".wav", context.cacheDir)
            clip.writeWave(file)
            return file
        } catch (_: Exception) {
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

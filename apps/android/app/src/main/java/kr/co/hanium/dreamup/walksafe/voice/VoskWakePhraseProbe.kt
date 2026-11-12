package kr.co.hanium.dreamup.walksafe.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import java.io.File

internal enum class VoskWakePhraseProbeAvailability {
    AVAILABLE,
    UNAVAILABLE,
}

internal enum class VoskWakePhraseProbeFailure {
    TIMEOUT,
    STREAM_ERROR,
    START_FAILED,
    CANCELLED,
    CLOSED,
}

internal data class VoskWakePhraseProbeResult(
    val availability: VoskWakePhraseProbeAvailability,
    val failure: VoskWakePhraseProbeFailure? = null,
    val streamingError: VoskStreamingError? = null,
    val commandTranscript: VoskTranscript? = null,
) {
    init {
        require(
            (availability == VoskWakePhraseProbeAvailability.AVAILABLE) == (failure == null),
        )
        require(
            (failure == VoskWakePhraseProbeFailure.STREAM_ERROR) == (streamingError != null),
        )
        require(commandTranscript == null || (
            availability == VoskWakePhraseProbeAvailability.AVAILABLE &&
                commandTranscript.isFinal && commandTranscript.isTrustedForCommand() &&
                commandTranscript.text.isNotBlank()
            ))
    }

    companion object {
        fun available(
            commandTranscript: VoskTranscript? = null,
        ): VoskWakePhraseProbeResult = VoskWakePhraseProbeResult(
            availability = VoskWakePhraseProbeAvailability.AVAILABLE,
            commandTranscript = commandTranscript,
        )

        fun unavailable(
            failure: VoskWakePhraseProbeFailure,
            streamingError: VoskStreamingError? = null,
        ): VoskWakePhraseProbeResult = VoskWakePhraseProbeResult(
            availability = VoskWakePhraseProbeAvailability.UNAVAILABLE,
            failure = failure,
            streamingError = streamingError,
        )
    }
}

internal interface VoskWakePhraseStream : Closeable {
    fun start()
    fun stop()
}

internal fun interface VoskWakePhraseStreamFactory {
    fun create(listener: VoskStreamingListener): VoskWakePhraseStream
}

internal fun interface VoskWakePhraseProbeCancellation {
    fun cancel()
}

/** Posts result delivery and owns the active phase timeout. Production uses the main looper. */
internal interface VoskWakePhraseProbeDispatcher {
    fun post(task: () -> Unit)

    fun postDelayed(
        delayMs: Long,
        task: () -> Unit,
    ): VoskWakePhraseProbeCancellation
}

/**
 * Foreground-only wake proof; an explicit HOME owner may keep listening until addressed.
 * Audio and transcript text remain callback-local and are never persisted by this class.
 */
internal class VoskWakePhraseProbe internal constructor(
    private val streamFactory: VoskWakePhraseStreamFactory,
    private val dispatcher: VoskWakePhraseProbeDispatcher,
    private val timeoutMs: Long,
    private val onResult: (VoskWakePhraseProbeResult) -> Unit,
    private val onReady: () -> Unit = {},
    private val onDiagnostic: (VoiceInputDiagnosticEvent, Float?) -> Unit = { _, _ -> },
    private val listenUntilWake: Boolean = false,
    private val isInputSuppressed: () -> Boolean = { false },
    private val inputGeneration: () -> Long? = { null },
    private val elapsedRealtimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : Closeable {
    private enum class State {
        IDLE,
        STARTING,
        LISTENING,
        TERMINAL,
    }

    private val stateLock = Any()
    private var state = State.IDLE
    private var activeRunId: Long? = null
    private var stream: VoskWakePhraseStream? = null
    private var timeoutCancellation: VoskWakePhraseProbeCancellation? = null
    private var timeoutRegistration: PhaseTimeoutRegistration? = null
    private var partialObserved = false
    private var phaseStartedAtMs = 0L

    private class PhaseTimeoutRegistration(val state: State, val runId: Long?, val delayMs: Long) {
        var registering = true
    }

    constructor(
        context: Context,
        modelDirectory: File,
        onResult: (VoskWakePhraseProbeResult) -> Unit,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        isInputSuppressed: () -> Boolean = { false },
        onReady: () -> Unit = {},
        onDiagnostic: (VoiceInputDiagnosticEvent, Float?) -> Unit = { event, confidence ->
            logVoiceInputDiagnostic(event, backend = OfflineSpeechEngine.VOSK, confidence = confidence)
        },
        listenUntilWake: Boolean = false,
        inputGeneration: () -> Long? = { null },
        // Endpoint 지연은 연속 청취 여부와 별도로 선택하며 기존 호출은 같은 설정을 유지한다.
        wakeEndpointing: Boolean = listenUntilWake,
    ) : this(
        streamFactory = VoskWakePhraseStreamFactory { listener ->
            AndroidVoskWakePhraseStream(
                context = context.applicationContext,
                modelDirectory = modelDirectory,
                isInputSuppressed = isInputSuppressed,
                listener = listener,
                onDiagnostic = onDiagnostic,
                homeWakeEndpointing = wakeEndpointing,
                inputGeneration = inputGeneration,
            )
        },
        dispatcher = AndroidVoskWakePhraseProbeDispatcher(),
        timeoutMs = timeoutMs,
        onResult = onResult,
        onReady = onReady,
        onDiagnostic = onDiagnostic,
        listenUntilWake = listenUntilWake,
        isInputSuppressed = isInputSuppressed,
        inputGeneration = inputGeneration,
        elapsedRealtimeMs = SystemClock::elapsedRealtime,
    )

    init {
        require(timeoutMs > 0L) { "Vosk wake-phrase timeout must be positive" }
    }

    private val listener = object : VoskStreamingListener {
        override fun onReady(runId: Long) {
            handleReady(runId)
        }

        override fun onWakeDetected(runId: Long, inputGeneration: Long?) {
            dispatcher.post {
                if (!isInputCurrent(inputGeneration) || expireIfDue(State.LISTENING, runId)) return@post
                finish(VoskWakePhraseProbeResult.available(), expectedState = State.LISTENING,
                    expectedRunId = runId, expectedInputGeneration = inputGeneration)
            }
        }

        override fun onTranscript(runId: Long, transcript: VoskTranscript) {
            val capturedGeneration = runCatching(inputGeneration).getOrElse { return }
            onTranscript(runId, transcript, capturedGeneration)
        }

        override fun onTranscript(runId: Long, transcript: VoskTranscript, inputGeneration: Long?) {
            if (!isInputCurrent(inputGeneration)) return
            if (listenUntilWake && transcript.isFinal) {
                // Capture callbacks must return before HOME cleanup joins the capture worker.
                // Preserve the decoder's input generation while this result waits in the queue.
                dispatcher.post { handleTranscript(runId, transcript, inputGeneration) }
            } else {
                handleTranscript(runId, transcript, inputGeneration)
            }
        }

        override fun onError(runId: Long, error: VoskStreamingError) {
            if (listenUntilWake) {
                dispatcher.post { handleError(runId, error) }
            } else {
                handleError(runId, error)
            }
        }
    }

    /** Starts exactly one attempt. A terminal or already-started probe cannot be reused. */
    fun start(): Boolean {
        synchronized(stateLock) {
            if (state != State.IDLE) return false
            phaseStartedAtMs = elapsedRealtimeMs()
            state = State.STARTING
        }
        diagnose(VoiceInputDiagnosticEvent.WAKE_START_REQUESTED)

        val createdStream = try {
            streamFactory.create(listener)
        } catch (_: Throwable) {
            finishUnavailable(VoskWakePhraseProbeFailure.START_FAILED)
            return false
        }
        val accepted = synchronized(stateLock) {
            if (state == State.STARTING) {
                stream = createdStream
                true
            } else {
                false
            }
        }
        if (!accepted) {
            releaseStream(createdStream)
            return false
        }
        if (!armPhaseTimeout(State.STARTING)) return false
        if (expireIfDue(State.STARTING)) return false
        if (synchronized(stateLock) { state != State.STARTING || stream !== createdStream }) return false

        return try {
            createdStream.start()
            true
        } catch (_: Throwable) {
            finishUnavailable(VoskWakePhraseProbeFailure.START_FAILED)
            false
        }
    }

    fun cancel() {
        finishUnavailable(VoskWakePhraseProbeFailure.CANCELLED)
    }

    override fun close() {
        finishUnavailable(VoskWakePhraseProbeFailure.CLOSED)
    }

    private fun handleReady(runId: Long) {
        if (runId <= 0L) return
        var expired = false
        val preparationTimeout = synchronized(stateLock) {
            if (state != State.STARTING) return
            val nowMs = elapsedRealtimeMs()
            if (deadlineReached(nowMs)) {
                expired = true
                null
            } else {
                activeRunId = runId
                state = State.LISTENING
                phaseStartedAtMs = nowMs
                timeoutRegistration = null
                timeoutCancellation.also { timeoutCancellation = null }
            }
        }
        if (expired) {
            finish(VoskWakePhraseProbeResult.unavailable(VoskWakePhraseProbeFailure.TIMEOUT),
                expectedState = State.STARTING)
            return
        }
        runCatching { preparationTimeout?.cancel() }

        if (!listenUntilWake && !armPhaseTimeout(State.LISTENING, runId)) return
        if (synchronized(stateLock) { state != State.LISTENING || activeRunId != runId }) return

        diagnose(VoiceInputDiagnosticEvent.WAKE_READY)
        runCatching {
            dispatcher.post {
                val current = synchronized(stateLock) { state == State.LISTENING && activeRunId == runId }
                if (current && !expireIfDue(State.LISTENING, runId)) onReady()
            }
        }
    }

    private fun handleTranscript(
        runId: Long,
        transcript: VoskTranscript,
        capturedInputGeneration: Long?,
    ) {
        val current = synchronized(stateLock) {
            state == State.LISTENING && activeRunId == runId
        }
        if (!current || !isInputCurrent(capturedInputGeneration)) return
        if (expireIfDue(State.LISTENING, runId)) return
        if (!transcript.isFinal) {
            val firstPartial = synchronized(stateLock) {
                if (partialObserved) false else {
                    partialObserved = true
                    true
                }
            }
            if (firstPartial) diagnose(VoiceInputDiagnosticEvent.WAKE_PARTIAL_FIRST)
            return
        }
        diagnose(VoiceInputDiagnosticEvent.WAKE_FINAL_RECEIVED, transcript.confidence)
        if (!transcript.isTrustedForCommand()) {
            diagnose(VoiceInputDiagnosticEvent.WAKE_FINAL_UNTRUSTED, transcript.confidence)
            return
        }

        val extraction = WakePhraseCommandExtractor.extractFinalTranscript(
            transcript = transcript.text,
            mode = WakePhraseCommandMode.WAKE_PHRASE_REQUIRED,
        )
        if (extraction is WakePhraseCommandExtraction.Command &&
            !transcript.wakeSpanTrustedBefore(extraction.text)
        ) {
            // S04-19: a clearly heard command does not lift a doubtful wake phrase.
            diagnose(VoiceInputDiagnosticEvent.WAKE_FINAL_UNTRUSTED, transcript.confidence)
            return
        }
        val addressed = when (extraction) {
            WakePhraseCommandExtraction.NotAddressed -> false
            WakePhraseCommandExtraction.AwaitingCommand,
            is WakePhraseCommandExtraction.Command,
            -> true
        }
        diagnose(
            if (addressed) VoiceInputDiagnosticEvent.WAKE_ADDRESSED
            else VoiceInputDiagnosticEvent.WAKE_NOT_ADDRESSED,
            transcript.confidence,
        )
        if (addressed) {
            // Only HOME consumes a command in the wake utterance; capability probes never do.
            val command = if (listenUntilWake && extraction is WakePhraseCommandExtraction.Command) {
                // S04-19/S05-23: a doubtful command part is dropped; the wake still opens the window.
                transcript.commandSpanOrNull(extraction.text)
            } else null
            if (!isInputCurrent(capturedInputGeneration)) return
            finish(
                VoskWakePhraseProbeResult.available(command),
                expectedState = State.LISTENING,
                expectedRunId = runId,
                expectedInputGeneration = capturedInputGeneration,
            )
        }
    }

    private fun handleError(
        runId: Long,
        error: VoskStreamingError,
    ) {
        val current = synchronized(stateLock) {
            state == State.STARTING ||
                (state == State.LISTENING && activeRunId == runId)
        }
        if (!current) return
        finishUnavailable(
            failure = VoskWakePhraseProbeFailure.STREAM_ERROR,
            streamingError = error,
        )
    }

    private fun finishUnavailable(
        failure: VoskWakePhraseProbeFailure,
        streamingError: VoskStreamingError? = null,
    ) {
        finish(VoskWakePhraseProbeResult.unavailable(failure, streamingError))
    }

    /** Current phase/run checks precede the clock so stale callbacks cannot expire a new owner. */
    private fun expireIfDue(expectedState: State, expectedRunId: Long? = null): Boolean {
        val expired = synchronized(stateLock) {
            state == expectedState && (expectedRunId == null || activeRunId == expectedRunId) &&
                deadlineReached(elapsedRealtimeMs())
        }
        if (expired) finish(VoskWakePhraseProbeResult.unavailable(VoskWakePhraseProbeFailure.TIMEOUT),
            expectedState = expectedState, expectedRunId = expectedRunId)
        return expired
    }

    /** HOME has no listening upper bound; a backwards phase clock still fails closed. */
    private fun deadlineReached(nowMs: Long): Boolean = nowMs < phaseStartedAtMs ||
        ((state == State.STARTING || !listenUntilWake) && nowMs - phaseStartedAtMs >= timeoutMs)

    private fun armPhaseTimeout(expectedState: State, expectedRunId: Long? = null): Boolean {
        var previous: VoskWakePhraseProbeCancellation? = null
        val registration = synchronized(stateLock) {
            if (state != expectedState || (expectedRunId != null && activeRunId != expectedRunId)) return false
            val nowMs = elapsedRealtimeMs()
            if (deadlineReached(nowMs)) null else {
                previous = timeoutCancellation.also { timeoutCancellation = null }
                PhaseTimeoutRegistration(expectedState, expectedRunId, timeoutMs - (nowMs - phaseStartedAtMs))
                    .also { timeoutRegistration = it }
            }
        } ?: run {
            finish(VoskWakePhraseProbeResult.unavailable(VoskWakePhraseProbeFailure.TIMEOUT),
                expectedState, expectedRunId)
            return false
        }
        runCatching { previous?.cancel() }
        val scheduled = try {
            dispatcher.postDelayed(registration.delayMs) { onPhaseTimeout(registration) }
        } catch (_: Throwable) {
            finish(VoskWakePhraseProbeResult.unavailable(VoskWakePhraseProbeFailure.START_FAILED),
                expectedState, expectedRunId)
            return false
        }
        val retained = synchronized(stateLock) {
            registration.registering = false
            if (timeoutRegistration === registration && state == expectedState &&
                (expectedRunId == null || activeRunId == expectedRunId)) {
                timeoutCancellation = scheduled
                true
            } else false
        }
        if (!retained) runCatching { scheduled.cancel() }
        return retained
    }

    private fun onPhaseTimeout(registration: PhaseTimeoutRegistration) {
        val (expired, inline) = synchronized(stateLock) {
            if (timeoutRegistration !== registration || state != registration.state ||
                (registration.runId != null && activeRunId != registration.runId)) return
            deadlineReached(elapsedRealtimeMs()) to registration.registering
        }
        when {
            expired -> finish(VoskWakePhraseProbeResult.unavailable(VoskWakePhraseProbeFailure.TIMEOUT),
                registration.state, registration.runId)
            // Broken delayed scheduling fails once instead of recursively creating more timers.
            inline -> finish(VoskWakePhraseProbeResult.unavailable(VoskWakePhraseProbeFailure.START_FAILED),
                registration.state, registration.runId)
            else -> armPhaseTimeout(registration.state, registration.runId)
        }
    }

    private fun finish(
        result: VoskWakePhraseProbeResult,
        expectedState: State? = null,
        expectedRunId: Long? = null,
        expectedInputGeneration: Long? = null,
    ) {
        val resources = synchronized(stateLock) {
            if (state == State.TERMINAL) return
            if (expectedState != null && state != expectedState) return
            if (expectedRunId != null && activeRunId != expectedRunId) return
            val acceptedResult = if (result.availability == VoskWakePhraseProbeAvailability.AVAILABLE &&
                deadlineReached(elapsedRealtimeMs())) {
                VoskWakePhraseProbeResult.unavailable(VoskWakePhraseProbeFailure.TIMEOUT)
            } else result
            state = State.TERMINAL
            timeoutRegistration = null
            activeRunId = null
            TerminalResources(
                timeout = timeoutCancellation.also { timeoutCancellation = null },
                stream = stream.also { stream = null },
                result = acceptedResult,
            )
        }
        val acceptedResult = resources.result
        diagnose(
            when (acceptedResult.failure) {
                null -> VoiceInputDiagnosticEvent.WAKE_AVAILABLE
                VoskWakePhraseProbeFailure.TIMEOUT -> VoiceInputDiagnosticEvent.WAKE_TIMEOUT
                VoskWakePhraseProbeFailure.STREAM_ERROR -> VoiceInputDiagnosticEvent.WAKE_STREAM_ERROR
                VoskWakePhraseProbeFailure.START_FAILED -> VoiceInputDiagnosticEvent.WAKE_START_FAILED
                VoskWakePhraseProbeFailure.CANCELLED -> VoiceInputDiagnosticEvent.WAKE_CANCELLED
                VoskWakePhraseProbeFailure.CLOSED -> VoiceInputDiagnosticEvent.WAKE_CLOSED
            },
        )
        runCatching { resources.timeout?.cancel() }
        resources.stream?.let(::releaseStream)
        runCatching {
            dispatcher.post {
                val delivered = if (
                    acceptedResult.availability == VoskWakePhraseProbeAvailability.AVAILABLE &&
                    !isInputCurrent(expectedInputGeneration)
                ) {
                    // Cleanup has already ended this attempt; notify its owner without a wake handoff.
                    VoskWakePhraseProbeResult.unavailable(VoskWakePhraseProbeFailure.CANCELLED)
                } else acceptedResult
                onResult(delivered)
            }
        }
    }

    private fun isInputCurrent(expectedGeneration: Long?): Boolean = runCatching {
        inputGeneration() == expectedGeneration && !isInputSuppressed() &&
            inputGeneration() == expectedGeneration
    }.getOrDefault(false)

    private fun diagnose(event: VoiceInputDiagnosticEvent, confidence: Float? = null) {
        runCatching { onDiagnostic(event, confidence) }
    }

    private fun releaseStream(stream: VoskWakePhraseStream) {
        runCatching { stream.stop() }
        runCatching { stream.close() }
    }

    private data class TerminalResources(
        val timeout: VoskWakePhraseProbeCancellation?,
        val stream: VoskWakePhraseStream?,
        val result: VoskWakePhraseProbeResult,
    )

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 20_000L
    }
}

private class AndroidVoskWakePhraseStream(
    context: Context,
    modelDirectory: File,
    isInputSuppressed: () -> Boolean,
    listener: VoskStreamingListener,
    onDiagnostic: (VoiceInputDiagnosticEvent, Float?) -> Unit,
    homeWakeEndpointing: Boolean,
    inputGeneration: () -> Long?,
) : VoskWakePhraseStream {
    private var previousSuppression: Boolean? = null
    private val transcriber = WhisperWakeTranscriber(
        context = context,
        isInputSuppressed = {
            val suppressed = isInputSuppressed()
            if (previousSuppression != suppressed) {
                previousSuppression = suppressed
                runCatching {
                    onDiagnostic(
                        if (suppressed) VoiceInputDiagnosticEvent.WAKE_INPUT_SUPPRESSED
                        else VoiceInputDiagnosticEvent.WAKE_INPUT_UNSUPPRESSED,
                        null,
                    )
                }
            }
            suppressed
        },
        listener = listener,
        inputGeneration = inputGeneration,
    )

    override fun start() {
        transcriber.start()
    }

    override fun stop() {
        transcriber.stop()
    }

    override fun close() {
        transcriber.close()
    }
}

private class AndroidVoskWakePhraseProbeDispatcher(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : VoskWakePhraseProbeDispatcher {
    override fun post(task: () -> Unit) {
        check(handler.post(Runnable { task() })) { "Main looper rejected Vosk probe result" }
    }

    override fun postDelayed(
        delayMs: Long,
        task: () -> Unit,
    ): VoskWakePhraseProbeCancellation {
        val runnable = Runnable { task() }
        check(handler.postDelayed(runnable, delayMs)) { "Main looper rejected Vosk probe timeout" }
        return VoskWakePhraseProbeCancellation {
            handler.removeCallbacks(runnable)
        }
    }
}

package kr.co.hanium.dreamup.walksafe.navigation

/** Serializes the installed-route announcement without granting route-position or speech admission. */
internal class InstalledRouteStartSpeechCoordinator {
    class PendingStart internal constructor(
        val message: String,
        val isCurrent: () -> Boolean,
    )

    private class PendingState(val start: PendingStart) {
        var terminal: SpeechTerminal? = null
    }

    /** The original terminal remains responsible for finalizing its submission after retirement. */
    internal class SpeechTerminal(private val finish: (completed: Boolean) -> Unit) : () -> Unit {
        private var retireSpeech: (() -> Unit)? = null
        private var finished = false
        var retiring = false
            private set

        fun bindRetirement(retireSpeech: () -> Unit) {
            if (finished) return
            if (retiring) retireSpeech() else this.retireSpeech = retireSpeech
        }

        fun retire() {
            if (retiring || finished) return
            retiring = true
            val retire = retireSpeech
            retireSpeech = null
            retire?.invoke()
        }

        override fun invoke() = finishOnce(completed = false)

        fun completed() = finishOnce(completed = true)

        private fun finishOnce(completed: Boolean) {
            if (finished) return
            finished = true
            retireSpeech = null
            finish(completed && !retiring)
        }
    }

    private data class WaitingFailure(val owner: PendingStart, val message: String)

    private var state: PendingState? = null
    private var waitingFailure: WaitingFailure? = null
    val pending: PendingStart? get() = state?.takeUnless { it.terminal?.retiring == true }?.start
    val failureOwner: PendingStart? get() = waitingFailure?.owner

    fun install(message: String, current: () -> Boolean): PendingStart {
        val previous = state
        return PendingStart(message, current).also {
            state = PendingState(it)
            previous?.terminal?.retire()
        }
    }

    fun clearPending() {
        val previous = state
        state = null
        previous?.terminal?.retire()
    }

    fun clearFailureOwner() {
        waitingFailure = null
    }

    fun clear() {
        clearPending()
        clearFailureOwner()
    }

    private fun currentState(): PendingState? {
        val current = state ?: return null
        if (current.start.isCurrent()) return current
        clearPending()
        return null
    }

    fun preemptForVerifiedApproach(verifiedTurnApproach: () -> Boolean) {
        val current = currentState() ?: return
        preemptForVerifiedApproach(current, verifiedTurnApproach)
    }

    private fun preemptForVerifiedApproach(
        current: PendingState,
        verifiedTurnApproach: () -> Boolean,
    ): Boolean {
        val submitted = current.terminal
        if (submitted?.retiring == true || !verifiedTurnApproach()) return false
        if (submitted != null) submitted.retire() else state = null
        return true
    }

    fun hold(
        locationReady: () -> Boolean,
        submitSpeech: (String, () -> Boolean, () -> Unit) -> Boolean,
        resumeInstructions: () -> Unit,
        initialJoinPending: Boolean,
        speechBusy: () -> Boolean,
        deferInstructions: () -> Unit,
        routeUpdate: RouteNavigatorUpdate?,
        onStage: (String) -> Unit = {},
        verifiedTurnApproach: () -> Boolean = { false },
    ): Boolean {
        val pendingState = currentState() ?: return false
        if (preemptForVerifiedApproach(pendingState, verifiedTurnApproach) || pendingState.terminal?.retiring == true) return false
        val owner = pendingState.start
        fun canPlay() = state === pendingState && owner.isCurrent() && locationReady()
        if (pendingState.terminal != null) return true
        if (!canPlay()) {
            // This reference makes no accepted-position claim; ordinary reserve/START guards remain.
            val reference = routeUpdate?.let {
                it.directionOnly && it.speechCueToken?.directionOnly == true &&
                    it.instruction != null && !it.arrived && !it.shouldReroute && !it.userDecisionRequired
            } == true
            if (initialJoinPending || reference) return false
            return true
        }
        if (speechBusy()) {
            deferInstructions()
            return true
        }
        lateinit var terminal: SpeechTerminal
        fun ready() = pendingState.terminal === terminal && !terminal.retiring && canPlay()
        terminal = SpeechTerminal {
            if (state === pendingState) {
                val resume = ready()
                state = null
                onStage("ROUTE_START_SPEECH_TERMINAL")
                if (resume) resumeInstructions()
            }
        }
        pendingState.terminal = terminal
        onStage("ROUTE_START_SPEECH_REQUESTED")
        val accepted = submitSpeech(owner.message, ::ready, terminal)
        if (!accepted) terminal()
        return true
    }

    /** Main first verifies the preparation owner and its visible failure; only this start inherits it. */
    fun inheritWaitingFailure(message: String): Boolean {
        val owner = pending ?: return false
        if (!owner.isCurrent()) return false
        waitingFailure = WaitingFailure(owner, message)
        return true
    }

    fun clearWaitingFailureIfCurrent(current: () -> Boolean, visibleFailure: String?): Boolean {
        val failure = waitingFailure ?: return false
        val owner = state?.start
        if ((owner != null && owner !== failure.owner) || !failure.owner.isCurrent() || !current() ||
            visibleFailure != failure.message) return false
        waitingFailure = null
        return true
    }
}

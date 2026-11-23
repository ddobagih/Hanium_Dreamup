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
    internal class SpeechTerminal(private val finish: () -> Unit) : () -> Unit {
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

        override fun invoke() {
            if (finished) return
            finished = true
            retireSpeech = null
            finish()
        }
    }

    private data class WaitingFailure(val owner: PendingStart, val message: String)

    private var state: PendingState? = null
    private var waitingFailure: WaitingFailure? = null
    val pending: PendingStart? get() = state?.start
    val failureOwner: PendingStart? get() = waitingFailure?.owner

    fun install(message: String, current: () -> Boolean): PendingStart =
        PendingStart(message, current).also { state = PendingState(it) }

    fun clearPending() {
        state = null
    }

    fun clearFailureOwner() {
        waitingFailure = null
    }

    fun clear() {
        clearPending()
        clearFailureOwner()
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
        val pendingState = state ?: return false
        val owner = pendingState.start
        if (!owner.isCurrent()) {
            state = null
            return false
        }
        fun ready(): Boolean = owner.isCurrent() && pendingState.terminal?.retiring != true && locationReady()
        val submitted = pendingState.terminal
        if (submitted?.retiring == true) return false
        if (verifiedTurnApproach()) {
            if (submitted == null) state = null else submitted.retire()
            return false
        }
        if (submitted != null) return true
        if (!ready()) {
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
        val terminal = SpeechTerminal {
            if (state === pendingState) {
                state = null
                onStage("ROUTE_START_SPEECH_TERMINAL")
                if (ready()) resumeInstructions()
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
        if ((pending != null && pending !== failure.owner) || !failure.owner.isCurrent() || !current() ||
            visibleFailure != failure.message) return false
        waitingFailure = null
        return true
    }
}

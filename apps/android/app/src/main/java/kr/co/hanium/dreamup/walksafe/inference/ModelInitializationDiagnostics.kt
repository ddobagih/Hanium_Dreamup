package kr.co.hanium.dreamup.walksafe.inference

/** Bounded enum-only startup trace. It is diagnostic, never an admission or physical-release proof. */
internal class ModelInitializationDiagnostics {
    enum class State { IDLE, INITIALIZING, FAILED, READY }
    enum class Stage { LOAD_QUEUED, LOAD_ENTER, NATIVE_ENTRY, NATIVE_RETURN, LOAD_RETURN,
        ADOPTION_QUEUED, ADOPTED, FAILED, RETIRED }
    data class Event(val stage: Stage, val elapsedRealtimeMs: Long)
    @Volatile var state: State = State.IDLE
        private set
    private val events = ArrayDeque<Event>()
    private var emitted = 0
    @Synchronized fun record(stage: Stage) {
        val at = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
        if (events.size == 16) events.removeFirst()
        events.addLast(Event(stage, at))
        state = when (stage) {
            Stage.ADOPTED -> State.READY
            Stage.FAILED, Stage.RETIRED -> State.FAILED
            else -> State.INITIALIZING
        }
        if (kr.co.hanium.dreamup.walksafe.BuildConfig.DEBUG && emitted < 16) {
            emitted++
            runCatching { android.util.Log.d("WalkSafeModelInit", "stage=${stage.name} state=${state.name}") }
        }
    }
    @Synchronized fun history(): List<Event> = events.toList()
}

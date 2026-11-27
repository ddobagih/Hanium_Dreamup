package kr.co.hanium.dreamup.walksafe

import android.media.AudioManager
import android.speech.tts.TextToSpeech
import java.util.Locale
import kr.co.hanium.dreamup.walksafe.feedback.*
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.navigation.session.*
import kr.co.hanium.dreamup.walksafe.navigation.positioning.*
import kr.co.hanium.dreamup.walksafe.voice.output.*
import org.junit.Assert.*

/** Shared ordinary route ACTION fixture with the real Main/Guide and a controlled native runtime. */
internal class NativeRouteActionFixture {
        private val cold = MainActivityColdFirstDirectionFlowIntegrationTest.ColdFixture()
        init {
            for(type in listOf(MainActivity::class.java, RouteNavigator::class.java, RouteGuidanceController::class.java,
                RouteCompassSession::class.java, SpeechOutputController::class.java, AndroidFeedbackActuator::class.java)) {
                val required = "/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar"
                assertTrue("Current production class required: ${type.name} from ${type.protectionDomain.codeSource.location.path}", type.protectionDomain.codeSource.location.path.endsWith(required))
            }
            cold.acquire(freshAccuracyM = 15.0)
            cold.requestAndInstall(approach = false)
        }
        val base: MainActivityContinuousLocationStartBehaviorTest.Fixture = read(cold, "base")
        val main = base.main
        val guide: RouteGuidanceController = read(cold, "guide")
        val positions: PositioningSessionController = read(cold, "positions")
        val fix: TrustedLocation = read(cold, "fix")
        val navigator = read<NavigationRunState>(guide, "navigationRunState").navigator
        val intro: InstalledRouteStartSpeechCoordinator = read(guide, "installedRouteStartSpeechCoordinator")
        val output: SpeechOutputController = read(main, "speechOutputController")
        val trace = mutableListOf<String>()
        val clock = Clock(base)
        lateinit var native: NativeRuntime
        val actor get() = requireNotNull(output.currentActuatorOrNull())
        init {
            val runtime = MainActivityControllerTestFixture.controller(main, "officialEnvironmentRuntimeController")
            put(runtime, "nowMs", { base.now })
            put(runtime, "schedule", { delay: Long, action: () -> Unit -> clock.post(runtime, Runnable(action), delay) })
            val originalReader: SpeechOutputReader = read(output, "reader")
            put(output, "reader", object : SpeechOutputReader by originalReader {
                override fun screenReaderActive() = false // controlled SDK screen-reader observation
            })
            put(output, "scheduler", clock)
            put(output, "input", object : SpeechOutputInputEffects {
                override fun invalidateHomeWakeInput() = Unit
                override fun promptState(token: CommandResponseToken, effect: CommandPromptEffect) = Unit
                override fun cancelDeferredInput() = Unit
                override fun refreshHomeWakeListening() = Unit
                override fun cancelHomeWakeListening() = Unit
                override fun cancelCommandDialogs(token: CommandResponseToken) = Unit
            })
            put(output, "presentation", object : SpeechOutputPresentation {
                override fun showLastResult(message: String) = Unit
                override fun showVoiceStatus(message: String) = Unit
                override fun refreshVoiceControls() = Unit
                override fun navigationStatus(message: String) = Unit
                override fun commandTerminalDiagnostic(completed: Boolean) = Unit
                override fun accessibilityTargetOrNull(): SpeechAccessibilityTarget? = null
                override fun canScheduleInteraction() = true
                override fun postInteraction(task: Runnable, delayMs: Long) = clock.post(this, task, delayMs)
                override fun removeInteraction(task: Runnable) = clock.remove(this, task)
            })
            put(output, "storage", object : kr.co.hanium.dreamup.walksafe.voice.output.SpeechOutputStorageBinding {
                override fun invalidate() = Unit
                override fun refresh(actuator: AndroidFeedbackActuator) = Unit
            })
            put(output, "debugDiagnostic", { value: String -> trace += value })
            put(output, "readyEffects", object : SpeechOutputReadyEffects {
                override fun refreshReadyUi() = Unit
                override fun reevaluateCurrentRisk(actuator: AndroidFeedbackActuator, lifecycleGeneration: Int, nowMs: Long) = Unit
                override fun retryCurrentNavigation(nowMs: Long) = guide.retryCurrentNavigationSpeechAfterReady(nowMs)
                override fun offlineSpeechUnavailable(lifecycleGeneration: Int, actuator: AndroidFeedbackActuator) = error("Unexpected engine unavailability")
                override fun beforeCommandReplacement(previousGeneration: Long) = guide.failInterruptedRouteDecisionSpeech(previousGeneration)
            })
            put(output, "actuatorFactory", SpeechOutputActuatorFactory { unavailable, ready ->
                native = NativeRuntime(clock)
                // Use the real actor/gate/registry. Capability and native focus are admitted fixture leaves.
                AndroidFeedbackActuator(runtime = native, onOfflineKoreanSpeechUnavailable = unavailable,
                    onOfflineKoreanSpeechReady = ready)
            })
            val composition: NavigationSessionComposition = read(main, "navigationSessions")
            val bindings: GuidanceAssemblyBindings = read(composition, "guides")
            val productionSpeech = bindings.speech()
            put(guide, "speech", object : RouteGuidanceController.SpeechPort by productionSpeech {
                // Avoid OS accessibility queries only; registry/native activity and actual input admission remain.
                override fun busy() = productionSpeech.inputActive() || output.hasPendingCommandResponse() ||
                    output.currentActuatorOrNull()?.isAppSpeechActive() == true
                override fun outputBusy() = output.hasPendingCommandResponse() || output.currentActuatorOrNull()?.isAppSpeechActive() == true
            })
            put(guide, "callbacks", object : RouteCallbackScheduler {
                override fun post(task: Runnable) = clock.post(this, task, 0)
                override fun postDelayed(task: Runnable, delayMs: Long) = clock.post(this, task, delayMs)
                override fun remove(task: Runnable) = clock.remove(this, task)
            })
            // These real child owners capture their ports at construction, before this fixture
            // installs the controlled native runtime and scheduler on their parent.
            for (name in listOf("decisionSpeech", "recheckNotices")) {
                val child: Any = read(guide, name)
                put(child, "speech", read<RouteGuidanceController.SpeechPort>(guide, "speech"))
                put(child, "callbacks", read<RouteCallbackScheduler>(guide, "callbacks"))
            }
            put(read<Any>(guide, "recheckNotices"), "elapsedRealtimeMs", { clock.now })
        }
        private lateinit var compassSession:RouteCompassSession
        fun connectCompassEvents() {
            compassSession=MainActivityControllerTestFixture.controller(main,"routeCompassSession") as RouteCompassSession
            // Existing registered, stable location-owner assumption; tracker registration is an SDK leaf.
            put(compassSession,"orientationLocationOwnerActive",true)
            put(compassSession,"elapsedRealtimeMs",{clock.now})
            main.bindCompassObservationOwner()
            check(read<Any?>(compassSession,"compassObservationOwner")!=null)
            val old:RouteGuidanceController.CompassReader=read(guide,"compassInput")
            put(guide,"compassInput",object:RouteGuidanceController.CompassReader by old {
                override val revision get()=compassSession.revision
                override val invalidationPending get()=compassSession.invalidationPending
            })
        }
        fun headingTick(degrees:Double,error:Double=12.0) {
            val observation=RouteFacingObservation((degrees % 360.0 + 360.0) % 360.0,error,clock.now,
                source=RouteFacingSource.ROTATION_VECTOR,sensorQuality=RouteFacingSensorQuality.REPORTED_ANGULAR_ERROR,
                reportedHeadingAccuracyDegrees=error)
            put(cold,"compass",observation)
            val heading=RouteCompassHeadingResult(observation,RouteCompassHeadingReason.VALID)
            val old:RouteFacingGuidanceResult?=read(navigator,"offeredFacing")
            val context:Any?=read(navigator,"latestGuidanceContext")
            if(old!=null&&context!=null) {
                val alignment:RouteAlignmentSelection=read(context,"alignment")
                val fresh=RouteFacingGuidance.evaluate(alignment.bearingDegrees,observation,clock.now,alignment.bearingUncertaintyDegrees)
                if(navigator.hasInvalidatedDirectionClaim(clock.now,observation))
                    println("INVALID: old=${old.clockRange?.hours}/${old.direction}; fresh=${fresh.clockRange?.hours}/${fresh.direction}; degrees=${observation.degreesTrueNorth}; error=${observation.reportedHeadingAccuracyDegrees}; age=${clock.now-observation.observedAtElapsedRealtimeMs}; spread=${alignment.bearingUncertaintyDegrees}")
            }
            val event=RouteCompassObservationEvent(1,RouteCompassStream.ROTATION_VECTOR,clock.now*1_000_000L,clock.now,heading,false)
            main.onRouteCompassObservation(event,trackerCurrent={true},sdkSourceCurrent={true},
                post={clock.post(compassSession,it,0)},
                invalidateClaim={guide.retryCurrentNavigationSpeechForObservation(clock.now,it.receivedAtMs,it.heading,false)},
                schedule={_,badAt->if(badAt==null) guide.retryCurrentNavigationSpeechAfterReady(clock.now)
                    else guide.retryCurrentNavigationSpeechForObservation(clock.now,badAt,heading)})
            clock.advanceBy(0)
            // Actual controller callback used by the normal 300-ms presentation schedule.
            guide.retryCurrentNavigationSpeechAfterReady(clock.now)
        }
        fun face() {
            put(cold, "compass", RouteFacingObservation(0.0, 12.0, clock.now,
                source = RouteFacingSource.ROTATION_VECTOR,
                sensorQuality = RouteFacingSensorQuality.REPORTED_ANGULAR_ERROR,
                reportedHeadingAccuracyDegrees = 12.0))
        }
        fun startRouteAction(): NativeRuntime.Spoken {
            face()
            guide.updateRouteGuidance(fix, requireNotNull(positions.rawRouteLocation))
            var ready=false
            repeat(40) {
                if(this::native.isInitialized && !ready) {ready=true;native.ready()}
                if(!this::native.isInitialized || native.spoken.isEmpty()) {
                    clock.advanceBy(100);face();guide.retryCurrentNavigationSpeechAfterReady(clock.now)
                }
            }
            assertTrue("Route ACTION engine must be requested", this::native.isInitialized)
            assertTrue("Route ACTION must be produced", native.spoken.isNotEmpty())
            assertFalse(navigator.isWaitingForInitialRouteJoin())
            assertNotNull(navigator.currentAcceptedRouteMatchFor(fix.elapsedRealtimeMs))
            return native.spoken.last().also {
                assertTrue(it.message, Regex("(?:[1-9]|1[0-2])시.*[0-9]+(?:미터|m)").containsMatchIn(it.message))
            }
        }

    class Clock(private val base: MainActivityContinuousLocationStartBehaviorTest.Fixture) : SpeechOutputScheduler {
        private data class Task(val owner: Any, val due: Long, val order: Long, val task: Runnable)
        private val tasks = mutableListOf<Task>()
        private var sequence = 0L
        val now get() = base.now
        override fun elapsedRealtimeMs() = now
        override fun isMainThread() = true
        override fun runOnMain(action: () -> Unit) = action()
        override fun postReadiness(task: Runnable, delayMs: Long) = post(this, task, delayMs)
        override fun removeReadiness(task: Runnable) = remove(this, task)
        override fun postRetired(action: () -> Unit) = post(this, Runnable(action), 0)
        fun post(owner: Any, task: Runnable, delayMs: Long) { tasks += Task(owner, now + delayMs, sequence++, task) }
        fun remove(owner: Any, task: Runnable) { tasks.removeAll { it.owner === owner && it.task === task } }
        fun clear(owner: Any) { tasks.removeAll { it.owner === owner } }
        fun contains(task: Runnable?) = task != null && tasks.any { it.task === task }
        fun advanceBy(delta: Long) {
            val target = now + delta
            var steps = 0
            while (true) {
                check(++steps < 1_000) { "Unexpected callback loop" }
                val next = tasks.filter { it.due <= target }.minWithOrNull(compareBy<Task> { it.due }.thenBy { it.order }) ?: break
                tasks.remove(next); base.now = maxOf(now, next.due); next.task.run()
            }
            base.now = target
        }
    }
    class NativeRuntime(private val clock: Clock) : FeedbackSpeechRuntime, FeedbackSpeechScheduler {
        data class Spoken(val message: String, val id: String)
        val spoken = mutableListOf<Spoken>()
        var stops = 0
        var focusAllowed = true
        private var initialized: ((Int) -> Unit)? = null
        private var listener: FeedbackSpeechRuntime.Listener? = null
        override val scheduler: FeedbackSpeechScheduler get() = this
        override val engineInitialized get() = initialized != null
        override fun elapsedRealtime() = clock.now
        override fun initialize(onInitialized: (Int) -> Unit) { initialized = onInitialized }
        override fun setLanguage(language: Locale) = TextToSpeech.LANG_AVAILABLE
        override fun selectOfflineKoreanVoice() = kr.co.hanium.dreamup.walksafe.voice.KoreanOfflineVoiceSelection.SELECTED
        override fun configureAudioAttributes() = Unit
        override fun setListener(listener: FeedbackSpeechRuntime.Listener): Int { this.listener = listener; return TextToSpeech.SUCCESS }
        override fun speak(message: String, queueMode: Int, utteranceId: String): Int { spoken += Spoken(message, utteranceId); return TextToSpeech.SUCCESS }
        override fun stop() { stops++ }
        override fun shutdown() = Unit
        override fun requestAudioFocus(isRisk: Boolean, listener: AudioManager.OnAudioFocusChangeListener) = focusAllowed
        override fun abandonAudioFocus(listener: AudioManager.OnAudioFocusChangeListener) = Unit
        override fun createProgressTone(volumePercent: Int): ProgressToneEffects = error("No tone expected")
        override fun post(task: Runnable): Boolean = postDelayed(task, 0)
        override fun postDelayed(task: Runnable, delayMs: Long): Boolean { clock.post(this, task, delayMs); return true }
        override fun removeCallbacks(task: Runnable) = clock.remove(this, task)
        override fun removeCallbacksAndMessages(token: Any?) = clock.clear(this)
        fun ready() { requireNotNull(initialized)(TextToSpeech.SUCCESS); clock.advanceBy(0) }
        fun start(id: String) { requireNotNull(listener).onStart(id); clock.advanceBy(0) }
        fun stopCallback(id: String) { requireNotNull(listener).onStop(id, true); clock.advanceBy(0) }
        fun error(id: String, code: Int) { requireNotNull(listener).onError(id, code); clock.advanceBy(0) }
        fun done(id: String) { requireNotNull(listener).onDone(id); clock.advanceBy(0) }
    }
    companion object {
        @Suppress("UNCHECKED_CAST") private fun <T> read(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
        private fun put(owner: Any, name: String, value: Any?) { owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value) }
    }
}

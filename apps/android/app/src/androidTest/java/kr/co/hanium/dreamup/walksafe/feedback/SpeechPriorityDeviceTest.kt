package kr.co.hanium.dreamup.walksafe.feedback

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kr.co.hanium.dreamup.walksafe.ForegroundAudioTestHost
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.MessagePolicy
import kr.co.hanium.dreamup.walksafe.depth.MetricDepthDecision
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.RiskDistanceKind
import kr.co.hanium.dreamup.walksafe.depth.Trend
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Native Korean TTS, synthetic speech requests. No camera, walking session, or account mutation.
 * onDone proves engine completion only; human audibility/comprehension is not measured. */
class SpeechPriorityDeviceTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private var foreground: ForegroundAudioTestHost? = null
    private val traces = IdentityHashMap<AndroidFeedbackActuator, MutableList<SpeechOutputEvent>>()

    @Before fun openAudioFocusHost() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("allowSpeechPriorityTest") == "true")
        foreground = ForegroundAudioTestHost.open(instrumentation)
    }

    @After fun closeAudioFocusHost() {
        foreground?.close()
        foreground = null
    }

    private class Terminal {
        val done=AtomicInteger();val failed=AtomicInteger();val cancelled=AtomicInteger()
        fun complete(){done.incrementAndGet()}
        fun fail(){failed.incrementAndGet()}
        fun cancel(){cancelled.incrementAndGet()}
        fun assertCounts(d:Int,f:Int,c:Int){assertEquals(d,done.get());assertEquals(f,failed.get());assertEquals(c,cancelled.get())}
    }
    private fun ready():AndroidFeedbackActuator {
        val latch=CountDownLatch(1);val available=AtomicBoolean(false)
        lateinit var a:AndroidFeedbackActuator
        instrumentation.runOnMainSync {
            a = AndroidFeedbackActuator(instrumentation.targetContext,
                hapticAllowed = { false },
                onOfflineKoreanSpeechReady = { available.set(true); latch.countDown() },
                onOfflineKoreanSpeechUnavailable = { latch.countDown() })
            val events = mutableListOf<SpeechOutputEvent>()
            traces[a] = events
            a.speechOutputListener = { events.add(it) }
        }
        try {assertTrue("TTS init timed out",latch.await(25,TimeUnit.SECONDS));assertTrue("Korean TTS unavailable",available.get())}
        catch(e:Throwable){instrumentation.runOnMainSync{a.close()};throw e}
        return a
    }
    private fun speechEvents(a: AndroidFeedbackActuator): List<SpeechOutputEvent> = traces.getValue(a)

    /** Call on the main looper, where the engine's onStart is delivered. */
    private fun started(a: AndroidFeedbackActuator, kind: SpeechOutputKind): Boolean =
        a.isAppSpeechActive() && speechEvents(a).any { it.kind == kind && it.outcome == SpeechOutputOutcome.STARTED }

    private fun riskAction(trackId: String, text: String, level: MessageLevel) = FeedbackAction(
        trackId, text, level, null, "synthetic-priority-test",
        validUntilMs = SystemClock.elapsedRealtime() + 10_000L,
    )
    private fun <T> main(action:()->T):T {
        val value=AtomicReference<T>();instrumentation.runOnMainSync{value.set(action())};return value.get()
    }
    private fun await(label:String,timeout:Long=8_000,condition:()->Boolean){
        val end=SystemClock.elapsedRealtime()+timeout
        while(SystemClock.elapsedRealtime()<end){if(condition())return;Thread.sleep(30)}
        assertTrue(label,condition())
    }
    private fun interaction(a:AndroidFeedbackActuator,message:String,t:Terminal)=a.speakHomeCommandInteraction(
        message,onFailed=t::fail,onCompleted=t::complete,onCancelled=t::cancel)
    private fun navigation(a:AndroidFeedbackActuator,message:String,t:Terminal)=a.speakNavigation(
        message,onCompleted=t::complete,onFailed=t::fail,onCancelled=t::cancel,requiresExplicitTerminalCallback=true)
    private fun report(s:String)=instrumentation.sendStatus(0,Bundle().apply{putString("stream","SPEECH_PRIORITY $s\n")})

    @Test fun overlappingMeasuredTargetsPaintBothModelColorsAcrossFrameAndViewportChanges() = main {
        val context = instrumentation.targetContext
        val overlay = kr.co.hanium.dreamup.walksafe.DebugBboxOverlayView.recognitionWarnings(context)
        overlay.layout(0, 0, 240, 260)
        val moment = SystemClock.elapsedRealtime()
        val rect = RectNorm(42f / 240f, 70f / 260f, 120f / 240f, 130f / 260f)
        val sam = kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningBox(
            rect, SelectedMeasuredWarning.Model.FASTSAM, "sam", moment)
        val yolo = kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningBox(
            rect, SelectedMeasuredWarning.Model.YOLO, "yolo", moment)
        var sceneCurrent = true
        assertTrue(overlay.showRecognitionWarning(sam) { sceneCurrent })
        assertTrue(overlay.showRecognitionWarning(yolo) { sceneCurrent })
        val bitmap = android.graphics.Bitmap.createBitmap(480, 390, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(bitmap)
            overlay.draw(canvas)
            assertEquals(0xff00e676.toInt(), bitmap.getPixel(42, 128))
            assertEquals(0xffff9800.toInt(), bitmap.getPixel(39, 128))
            overlay.updateMapped(emptyList(), sourceFrameId = 2,
                sourceCapturedAtElapsedRealtimeMs = SystemClock.elapsedRealtime())
            overlay.layout(0, 0, 480, 390)
            bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
            overlay.draw(canvas)
            assertEquals(0xff00e676.toInt(), bitmap.getPixel(84, 192))
            assertEquals(0xffff9800.toInt(), bitmap.getPixel(81, 192))
            sceneCurrent = false
            bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
            overlay.draw(canvas)
            assertEquals(android.graphics.Color.TRANSPARENT, bitmap.getPixel(84, 192))
            assertEquals(android.graphics.Color.TRANSPARENT, bitmap.getPixel(81, 192))
        } finally {
            overlay.clear()
            bitmap.recycle()
        }
    }

    @Test(timeout = 55_000L)
    fun checkedSupplementalWarningsUseSingleNativeSpeechSlot() {
        val actuator = ready()
        val first = Terminal()
        val duplicate = Terminal()
        try {
            val starts = mutableListOf<Long>()
            val policy = WalkSafeFeedbackPolicy(proximityOnly = true)
            main {
                actuator.onValidatedObstacleSpeechStart = { starts.add(it); policy.noteObstacleSpeechStarted(it) }
                val deadline = SystemClock.elapsedRealtime() + 2_000L
                val firstMeasured = FeedbackAction(
                    "simulated-measurement-first", PROXIMITY_WARNING_MESSAGE, MessageLevel.WARNING, null,
                    MEASURED_PROXIMITY_WARNING_REASON, deadline,
                )
                val measured = FeedbackAction(
                    "simulated-measurement", PROXIMITY_WARNING_MESSAGE, MessageLevel.WARNING, null,
                    "fresh_metric_depth_alert", deadline,
                )
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED, actuator.emit(firstMeasured,
                    first::complete, first::fail, { true }, first::cancel).speech)
                assertEquals(NavigationSpeechDispatchResult.SUPPRESSED, actuator.emit(measured,
                    duplicate::complete, duplicate::fail, { true }, duplicate::cancel).speech)
                assertTrue(policy.obstacleSpeechAllowed(SystemClock.elapsedRealtime()))
            }
            await("Original supplemental warning must reach native onDone", 18_000L) { first.done.get() == 1 }
            main {
                first.assertCounts(1, 0, 0)
                duplicate.assertCounts(0, 0, 0)
                assertEquals(1, starts.size)
                val start = starts.single()
                assertFalse(policy.obstacleSpeechAllowed(start + 2_999L))
                assertTrue(policy.obstacleSpeechAllowed(start + 3_000L))
                assertEquals(
                    listOf(SpeechOutputOutcome.REQUESTED, SpeechOutputOutcome.STARTED, SpeechOutputOutcome.DONE),
                    speechEvents(actuator).filter { it.kind == SpeechOutputKind.RISK }.map { it.outcome },
                )
            }
            report("supplemental_pending_duplicate_blocked=true validated_start=1 native_done=1 inputs=SIMULATED")
        } finally {
            main { actuator.close() }
        }
    }

    @Test(timeout=90_000) fun playingRouteThenInteractionArePreemptedAndStaleCancellationCannotStopRisk() {
        val a=ready();val nav=Terminal();val user=Terminal();val risk=Terminal();val suppressed=Terminal();val resumed=Terminal()
        try {
            assertEquals(NavigationSpeechDispatchResult.ACCEPTED,main {navigation(a,
                "시험용 경로 안내를 읽고 있습니다. 실제 이동 지시가 아닙니다. ".repeat(8),nav)})
            await("Native route must actually be speaking"){main{started(a, SpeechOutputKind.NAVIGATION)}}
            main{nav.assertCounts(0,0,0);assertEquals(NavigationSpeechDispatchResult.ACCEPTED,interaction(a,
                "시험용 사용자 응답입니다. 음성 우선순위를 확인하는 중입니다. ".repeat(8),user))}
            await("Route must be cancelled once"){nav.cancelled.get()==1}
            await("Interaction must own native speech"){main{started(a, SpeechOutputKind.INTERACTION)}}
            main {
                user.assertCounts(0,0,0)
                val action=riskAction("synthetic-risk","시험 경고입니다. 이 음성은 실제 장애물 탐지 결과가 아닙니다.",
                    MessageLevel.WARNING)
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(action,risk::complete,risk::fail,{true},risk::cancel).speech)
                assertEquals(NavigationSpeechDispatchResult.SUPPRESSED,interaction(a,"경고 중 사용자 응답 시험",suppressed))
                assertEquals(NavigationSpeechDispatchResult.SUPPRESSED,navigation(a,"경고 중 경로 안내 시험",suppressed))
                // Calls from the retired UI/route owner must not stop its higher-priority replacement.
                assertFalse(a.cancelNavigationSpeech());a.cancelCommandInteraction()
            }
            await("Interaction must be cancelled once"){user.cancelled.get()==1}
            await("Risk must reach actual onDone",20_000){risk.done.get()==1}
            main{nav.assertCounts(0,0,1);user.assertCounts(0,0,1);risk.assertCounts(1,0,0);suppressed.assertCounts(0,0,0)
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,navigation(a,"시험을 마쳤습니다.",resumed))}
            await("Fresh route must complete",15_000){resumed.done.get()==1}
            main{nav.assertCounts(0,0,1);user.assertCounts(0,0,1);risk.assertCounts(1,0,0);suppressed.assertCounts(0,0,0);resumed.assertCounts(1,0,0);assertFalse(a.isAppSpeechActive())}
            report("route_cancel=1 interaction_cancel=1 risk_actual_onDone=1 lower_priority_suppressed=true stale_cancel_safe=true fresh_route_done=1 human_audibility=NOT_TESTED")
        } finally {main{a.close()}}
    }

    @Test(timeout=90_000) fun closeWhileSpeakingCannotCompleteOldOwnerAndNewOwnerCanSpeak() {
        val old=ready();val oldTerminal=Terminal();var next:AndroidFeedbackActuator?=null
        try {
            assertEquals(NavigationSpeechDispatchResult.ACCEPTED,main{interaction(old,
                "시험용 긴 안내입니다. 화면 소유자가 닫힌 뒤에는 완료로 처리되면 안 됩니다. ".repeat(8),oldTerminal)})
            await("Old owner must actually speak"){main{started(old, SpeechOutputKind.INTERACTION)}}
            main{old.close()}
            // Closing retires the native callbacks and separately resolves the pending owner once.
            await("Retired owner must be cancelled once"){oldTerminal.cancelled.get()==1}
            main{oldTerminal.assertCounts(0,0,1)}
            val afterClose=listOf(oldTerminal.done.get(),oldTerminal.failed.get(),oldTerminal.cancelled.get())
            assertEquals(0,afterClose[0]);assertFalse(main{old.isAppSpeechActive()})
            val fresh=ready();next=fresh;val terminal=Terminal()
            main{assertEquals(NavigationSpeechDispatchResult.ACCEPTED,interaction(fresh,"새 음성 안내 시험을 완료했습니다.",terminal))}
            await("New owner must receive actual onDone",15_000){terminal.done.get()==1}
            main{terminal.assertCounts(1,0,0);assertEquals(afterClose,listOf(oldTerminal.done.get(),oldTerminal.failed.get(),oldTerminal.cancelled.get()));assertFalse(fresh.isAppSpeechActive())}
            report("closed_owner_cancelled_once=true old_done=0 fresh_engine_actual_onDone=1 stale_callback_after_new_speech=NONE")
        } finally {main{old.close();next?.close()}}
    }
    @Test(timeout=90_000) fun nativePermanentFocusLossFailsOnceAndExplicitReplayCompletes() =
        verifyNativeFocusLoss(android.media.AudioManager.AUDIOFOCUS_GAIN)

    @Test(timeout=90_000) fun nativeTransientFocusLossFailsOnceAndExplicitReplayCompletes() =
        verifyNativeFocusLoss(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)

    @Test(timeout=90_000) fun nativeDuckingFocusLossFailsOnceAndExplicitReplayCompletes() =
        verifyNativeFocusLoss(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)

    /** Synthetic, explicitly labelled distance: tests native sequencing, never sensor accuracy. */
    @Test(timeout=90_000) fun nativeStopFinishesBeforeFreshDistanceAndCompletesWarningOnlyOnce() {
        val a=ready();val warning=Terminal();val reads=AtomicInteger()
        val events=speechEvents(a);var latest="old fixture"
        var delivered:String?=null
        try {
            main {
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(
                    distanceTestWarning(),warning::complete,warning::fail,{true},warning::cancel,
                    distanceAfterWarning={
                        assertEquals(1,warning.done.get());reads.incrementAndGet();delivered=latest
                        ObstacleDistanceSpeech(latest,SystemClock.elapsedRealtime()+15_000){true}
                    }).speech)
            }
            await("Native STOP must start before distance is read"){main{started(a, SpeechOutputKind.RISK)}}
            main {
                assertEquals(0,reads.get());warning.assertCounts(0,0,0)
                latest="거리 안내 순서 시험입니다. 이 숫자는 측정값이 아닙니다. 약 일 점 이 미터입니다."
            }
            await("Native warning and distance must both finish",45_000){main{events.count{it.kind==SpeechOutputKind.RISK&&it.outcome==SpeechOutputOutcome.DONE}==2}}
            val timing = main {
                warning.assertCounts(1,0,0);assertEquals(1,reads.get());assertEquals(latest,delivered)
                val sequence=events.filter{it.kind==SpeechOutputKind.RISK&&it.outcome in setOf(SpeechOutputOutcome.STARTED,SpeechOutputOutcome.DONE)}
                assertEquals(listOf(SpeechOutputOutcome.STARTED,SpeechOutputOutcome.DONE,SpeechOutputOutcome.STARTED,SpeechOutputOutcome.DONE),sequence.map{it.outcome})
                assertTrue(sequence.zipWithNext().all{(x,y)->x.atElapsedRealtimeMs<=y.atElapsedRealtimeMs})
                assertFalse(a.isAppSpeechActive())
                val request = events.first { it.kind == SpeechOutputKind.RISK && it.outcome == SpeechOutputOutcome.REQUESTED }
                Pair(sequence[0].atElapsedRealtimeMs - request.atElapsedRealtimeMs,
                    sequence[2].atElapsedRealtimeMs - sequence[1].atElapsedRealtimeMs)
            }
            report("native_stop_then_distance=true fresh_provider_after_warning_done=true warning_done_once=true " +
                "warning_request_to_native_start_ms=" + timing.first +
                " warning_done_to_distance_native_start_ms=" + timing.second + " synthetic_range=true")
        } finally {main{a.close()}}
    }

    @Test(timeout=90_000) fun nativeDistanceYieldsToNewStop() = verifyDistancePreemption(MessageLevel.STOP)
    @Test(timeout=90_000) fun nativeDistanceYieldsToNewWarning() = verifyDistancePreemption(MessageLevel.WARNING)

    private fun verifyDistancePreemption(level:MessageLevel) {
        val a=ready();val warning=Terminal();val replacement=Terminal();val suppressed=Terminal()
        val events=speechEvents(a)
        try {
            main {
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(
                    distanceTestWarning(),warning::complete,warning::fail,{true},warning::cancel,
                    distanceAfterWarning={ObstacleDistanceSpeech(
                        "거리 후속 설명 중단 시험입니다. 실제 측정값이 아닙니다. ".repeat(8),
                        SystemClock.elapsedRealtime()+15_000){true}}).speech)
            }
            await("Native distance must be speaking",25_000){main{
                warning.done.get()==1&&a.isAppSpeechActive()&&events.count{it.kind==SpeechOutputKind.RISK&&it.outcome==SpeechOutputOutcome.STARTED}==2
            }}
            main {
                assertEquals(NavigationSpeechDispatchResult.SUPPRESSED,interaction(a,"사용자 응답 시험",suppressed))
                assertEquals(NavigationSpeechDispatchResult.SUPPRESSED,navigation(a,"경로 안내 시험",suppressed))
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(
                    riskAction("replacement","새 경고 우선순위 시험입니다. 실제 이동 지시가 아닙니다.",level),
                    replacement::complete,replacement::fail,{true},replacement::cancel).speech)
                a.cancelCommandInteraction();assertFalse(a.cancelNavigationSpeech())
            }
            await("New risk must complete despite stale lower-priority cancellation",25_000){replacement.done.get()==1}
            main {
                warning.assertCounts(1,0,0);replacement.assertCounts(1,0,0);suppressed.assertCounts(0,0,0)
                assertEquals(3,events.count{it.kind==SpeechOutputKind.RISK&&it.outcome==SpeechOutputOutcome.STARTED})
                assertEquals(2,events.count{it.kind==SpeechOutputKind.RISK&&it.outcome==SpeechOutputOutcome.DONE})
                assertTrue(events.any{it.outcome==SpeechOutputOutcome.CANCELLED_BY_PRIORITY})
                assertFalse(a.isAppSpeechActive())
            }
            report("native_distance_preempted_by=$level lower_priority_suppressed=true stale_cancel_safe=true warning_done_once=true synthetic_evidence=true")
        } finally {main{a.close()}}
    }

    @Test(timeout=90_000) fun nativeExpiredDistanceDoesNotStartAfterStop() = verifyInvalidDistance(true)
    @Test(timeout=90_000) fun nativeRetiredTargetDistanceDoesNotStartAfterStop() = verifyInvalidDistance(false)

    private fun verifyInvalidDistance(expired:Boolean) {
        val a=ready();val warning=Terminal();val events=speechEvents(a);val reads=AtomicInteger()
        try {
            main {
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(
                    distanceTestWarning(),warning::complete,warning::fail,{true},warning::cancel,
                    distanceAfterWarning={reads.incrementAndGet();ObstacleDistanceSpeech("재생되면 안 되는 시험 거리입니다.",
                        SystemClock.elapsedRealtime()+(if(expired)-1 else 15_000)){expired}}).speech)
            }
            await("Actual warning must finish",25_000){warning.done.get()==1}
            Thread.sleep(2_000)
            main {
                warning.assertCounts(1,0,0);assertEquals(1,reads.get())
                assertEquals(1,events.count{it.kind==SpeechOutputKind.RISK&&it.outcome==SpeechOutputOutcome.STARTED})
                assertEquals(1,events.count{it.kind==SpeechOutputKind.RISK&&it.outcome==SpeechOutputOutcome.DONE})
                assertFalse(a.isAppSpeechActive())
            }
            report("native_invalid_distance_expired=$expired retired_target=${!expired} only_warning_started=true observation_after_done_ms=2000 synthetic_validity=true")
        } finally {main{a.close()}}
    }

    @Test(timeout=90_000) fun closingNativeWarningNeverRunsItsDistanceProvider() {
        val a=ready();val warning=Terminal();val reads=AtomicInteger()
        try {
            main { assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(
                distanceTestWarning(),warning::complete,warning::fail,{true},warning::cancel,
                distanceAfterWarning={reads.incrementAndGet();ObstacleDistanceSpeech("금지된 후속 시험",Long.MAX_VALUE){true}}).speech) }
            await("Warning must actually start before owner closes"){main{started(a, SpeechOutputKind.RISK)}}
            main{a.close()};Thread.sleep(2_000)
            main{warning.assertCounts(0,0,1);assertEquals(0,reads.get());assertFalse(a.isAppSpeechActive())}
            report("native_warning_owner_closed=true distance_provider_calls=0 old_completion=0 cancelled=1 observation_ms=2000")
        } finally {main{a.close()}}
    }

    private fun distanceTestWarning()=riskAction("distance-test-stop",
        "멈추세요. 음성 순서를 확인하는 시험입니다. 실제 장애물 감지가 아닙니다.",
        MessageLevel.STOP)

    private data class RiskObservation(
        val className: String,
        val distanceM: Float,
        val approachMs: Long,
        val confidence: Float = .95f,
    )

    /** Synthetic independent tracks enter the product message/policy/claim and native TTS path. */
    private inner class RiskFrames(private val actuator: AndroidFeedbackActuator) {
        private val policy = WalkSafeFeedbackPolicy()
        private val messages = MessagePolicy().forFeedbackQueue()
        private var current = emptyList<FeedbackCandidate>()

        fun observe(vararg observations: RiskObservation): FeedbackAction? {
            val now = SystemClock.elapsedRealtime()
            current = observations.map { sample ->
                val source = DepthSource.ARCORE_RAW_DEPTH
                val userFacing = messages.evaluate(MetricDepthDecision(
                    sample.className, source, sample.distanceM, Trend.APPROACHING, sample.confidence,
                    trackKey = sample.className, timeToCollisionMs = sample.approachMs,
                ), now).userFacing
                FeedbackCandidate(sample.className, requireNotNull(userFacing.message), userFacing.messageLevel,
                    source, sample.confidence, now + 50_000L, 10, 1_000L, false,
                    validUntilMs = now + 800L, timeToCollisionMs = sample.approachMs,
                    riskDistanceM = sample.distanceM, observedAtElapsedRealtimeMs = now, observationMaxAgeMs = 800L,
                    capturedRiskRegion = FeedbackRiskRegion((now + 50_000L) * 1_000_000L,
                        if (sample.className == "person") RectNorm(.48f, .15f, .20f, .7f) else RectNorm(.05f, .2f, .30f, .55f),
                        RiskDistanceKind.CAMERA_Z))
            }
            return policy.evaluateCandidates(current, true, now)
        }

        fun canClaim(action: FeedbackAction): Boolean =
            policy.claimFeedbackDelivery(action, requireNotNull(action.deliveryOwner).evaluatedAtMs, SystemClock.elapsedRealtime())

        fun send(action: FeedbackAction, terminal: Terminal) {
            val evaluatedAtMs = requireNotNull(action.deliveryOwner).evaluatedAtMs
            assertTrue(canClaim(action))
            assertEquals(NavigationSpeechDispatchResult.ACCEPTED, actuator.emit(action,
                onSpeechCompleted = {
                    if (policy.confirmFeedbackDelivery(action, evaluatedAtMs, SystemClock.elapsedRealtime())) {
                        terminal.complete()
                    } else terminal.fail()
                },
                onSpeechFailed = {
                    policy.rejectUndeliveredFeedback(action, evaluatedAtMs)
                    terminal.fail()
                },
                isStillValidAtStart = {
                    val now = SystemClock.elapsedRealtime()
                    policy.hasClaimedFeedbackDelivery(action) &&
                        action.deliveryKey in policy.activeFeedbackDeliveryKeys(current, true, now)
                },
                onSpeechCancelled = {
                    policy.rejectUndeliveredFeedback(action, evaluatedAtMs)
                    terminal.cancel()
                },
            ).speech)
        }
    }

    @Test(timeout=35_000) fun supersededUnclaimedStopCannotSpeakAfterTheTrackDropsToWarning() {
        val actuator = ready()
        val frames = RiskFrames(actuator)
        val delivered = Terminal()
        try {
            main {
                val stop = requireNotNull(frames.observe(RiskObservation("person", .80f, 250L)))
                assertEquals(MessageLevel.STOP, stop.level)
                val warning = requireNotNull(frames.observe(RiskObservation("person", 2.4f, 8_000L, .70f)))
                assertEquals(MessageLevel.WARNING, warning.level)
                assertFalse(frames.canClaim(stop))
                frames.send(warning, delivered)
            }
            await("Only the current WARNING must reach native completion") { delivered.done.get() == 1 }
            main {
                delivered.assertCounts(1, 0, 0)
                assertEquals(listOf(SpeechOutputOutcome.REQUESTED, SpeechOutputOutcome.STARTED, SpeechOutputOutcome.DONE),
                    speechEvents(actuator).filter { it.kind == SpeechOutputKind.RISK }.map { it.outcome })
                report("unclaimed_stop_to_warning synthetic_metric=true old_claim=false native_starts=1 warning_done=1")
            }
        } finally { main { actuator.close() } }
    }

    @Test(timeout=35_000) fun aNewRawEmergencyOwnsTheFirstNativeStopIfTheOldStopWasNeverClaimed() {
        val actuator = ready()
        val frames = RiskFrames(actuator)
        val car = RiskObservation("passenger_car", 1.1f, 2_000L)
        val person = RiskObservation("person", .70f, 250L)
        val delivered = Terminal()
        try {
            val old = main { requireNotNull(frames.observe(car)) }
            Thread.sleep(100L) // The next capture includes both objects before any actuator claim.
            val observed = main {
                val at = SystemClock.elapsedRealtime()
                val next = requireNotNull(frames.observe(car, person)) { "The unclaimed car STOP hid the more urgent person" }
                assertEquals("person", next.trackId)
                assertEquals(MessageLevel.STOP, next.level)
                assertFalse(frames.canClaim(old))
                frames.send(next, delivered)
                at
            }
            await("Selected emergency must finish native TTS") { delivered.done.get() == 1 }
            main {
                delivered.assertCounts(1, 0, 0)
                val events = speechEvents(actuator).filter { it.kind == SpeechOutputKind.RISK }
                assertEquals(listOf(SpeechOutputOutcome.REQUESTED, SpeechOutputOutcome.STARTED, SpeechOutputOutcome.DONE),
                    events.map { it.outcome })
                report("unclaimed_distinct_stop synthetic_metric=true old_claim=false new_done=1 " +
                    "second_observed_to_request_ms=" + (events[0].atElapsedRealtimeMs - observed) +
                    " second_request_to_start_ms=" + (events[1].atElapsedRealtimeMs - events[0].atElapsedRealtimeMs))
            }
        } finally { main { actuator.close() } }
    }

    @Test(timeout=45_000) fun secondObjectsStopWaitsForActiveStopThenSpeaksIfStillObserved() {
        val actuator = ready()
        val frames = RiskFrames(actuator)
        val car = RiskObservation("passenger_car", 1.1f, 2_000L)
        val person = RiskObservation("person", .70f, 250L)
        val first = Terminal()
        val second = Terminal()
        try {
            main { frames.send(requireNotNull(frames.observe(car)).also { assertEquals(MessageLevel.STOP, it.level) }, first) }
            await("First object's native STOP must start") { main { started(actuator, SpeechOutputKind.RISK) } }
            val appearedAt = main {
                first.assertCounts(0, 0, 0)
                assertNull(frames.observe(car, person))
                SystemClock.elapsedRealtime()
            }
            await("Persisting second object must receive its own STOP after the first one completes", 20_000) { main {
                val action = frames.observe(car, person)
                if (action != null) {
                    first.assertCounts(1, 0, 0)
                    assertEquals("person", action.trackId)
                    assertEquals(MessageLevel.STOP, action.level)
                    frames.send(action, second)
                }
                action != null
            } }
            await("Second object's native STOP must complete", 15_000) { second.done.get() == 1 }
            main {
                first.assertCounts(1, 0, 0)
                second.assertCounts(1, 0, 0)
                val outcomes = speechEvents(actuator).filter { it.kind == SpeechOutputKind.RISK }
                assertEquals(listOf(SpeechOutputOutcome.REQUESTED, SpeechOutputOutcome.STARTED, SpeechOutputOutcome.DONE,
                    SpeechOutputOutcome.REQUESTED, SpeechOutputOutcome.STARTED, SpeechOutputOutcome.DONE), outcomes.map { it.outcome })
                report("distinct_stop synthetic_metric=true first_done=1 second_done=1 first_cancelled=0 " +
                    "second_observed_to_request_ms=" + (outcomes[3].atElapsedRealtimeMs - appearedAt) +
                    " second_request_to_start_ms=" + (outcomes[4].atElapsedRealtimeMs - outcomes[3].atElapsedRealtimeMs))
            }
        } finally { main { actuator.close() } }
    }

    @Test(timeout=45_000) fun distinctStopPreemptsStartedWarningAndOneCurrentOwnerCompletes() {
        val actuator = ready()
        val frames = RiskFrames(actuator)
        val car = RiskObservation("passenger_car", 2.4f, 8_000L, .70f)
        val person = RiskObservation("person", .70f, 250L)
        val first = Terminal()
        val second = Terminal()
        try {
            main { frames.send(requireNotNull(frames.observe(car)).also { assertEquals(MessageLevel.WARNING, it.level) }, first) }
            await("First object's native WARNING must start") { main { started(actuator, SpeechOutputKind.RISK) } }
            main {
                val action = requireNotNull(frames.observe(car, person))
                assertEquals("person", action.trackId)
                assertEquals(MessageLevel.STOP, action.level)
                frames.send(action, second)
            }
            await("Preempting STOP must finish", 15_000) { second.done.get() == 1 }
            main {
                first.assertCounts(0, 0, 1)
                second.assertCounts(1, 0, 0)
                assertNull(frames.observe(person))
                val outcomes = speechEvents(actuator).filter { it.kind == SpeechOutputKind.RISK }.map { it.outcome }
                assertEquals(2, outcomes.count { it == SpeechOutputOutcome.STARTED })
                assertEquals(1, outcomes.count { it == SpeechOutputOutcome.CANCELLED_BY_PRIORITY })
                assertEquals(1, outcomes.count { it == SpeechOutputOutcome.DONE })
                report("distinct_warning_to_stop synthetic_metric=true native_starts=2 old_cancelled=1 new_done=1 repeat=0")
            }
        } finally { main { actuator.close() } }
    }

    private fun verifyNativeFocusLoss(gain:Int) {
        val a=ready();val interrupted=Terminal();val replay=Terminal()
        val events = speechEvents(a)
        val manager=instrumentation.targetContext.getSystemService(android.media.AudioManager::class.java)
        val competing=android.media.AudioFocusRequest.Builder(gain)
            .setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener({ },android.os.Handler(android.os.Looper.getMainLooper()))
            .build()
        val message="음성 중단 복구를 확인하는 시험입니다. 실제 이동 안내가 아닙니다."
        try {
            main {
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,interaction(a,message,interrupted))
            }
            await("Actual native TTS must start before focus changes"){main{started(a, SpeechOutputKind.INTERACTION)}}
            assertEquals(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED,main{manager.requestAudioFocus(competing)})
            await("Native focus loss must fail the unfinished utterance"){interrupted.failed.get()==1}
            await("Interrupted native TTS must stop"){main{!a.isAppSpeechActive()}}
            main{interrupted.assertCounts(0,1,0);assertEquals(1,events.count { it.outcome == SpeechOutputOutcome.FOCUS_LOST })}
            main{manager.abandonAudioFocusRequest(competing)}
            Thread.sleep(400)
            main{assertFalse("Focus return must not automatically resume old speech",a.isAppSpeechActive())
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,interaction(a,message,replay))}
            await("Same text explicit replay must finish",20_000){replay.done.get()==1}
            main{interrupted.assertCounts(0,1,0);replay.assertCounts(1,0,0);assertEquals(1,events.count { it.outcome == SpeechOutputOutcome.FOCUS_LOST });assertFalse(a.isAppSpeechActive())}
            report("native_competing_focus_gain=$gain focus_lost=1 failed=1 old_done=0 explicit_same_text_done=1 automatic_resume=false human_audibility=NOT_TESTED other_uid_call_not_tested=true")
        } finally {main{manager.abandonAudioFocusRequest(competing);a.close()}}
    }

}

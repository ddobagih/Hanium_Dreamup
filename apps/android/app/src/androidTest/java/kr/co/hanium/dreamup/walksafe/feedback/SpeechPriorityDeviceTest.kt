package kr.co.hanium.dreamup.walksafe.feedback

import android.annotation.SuppressLint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kr.co.hanium.dreamup.walksafe.depth.DepthAgeBudget
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyCoordinator
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDisposition
import org.junit.Assert.*
import kr.co.hanium.dreamup.walksafe.navigation.RouteFacingObservation
import kr.co.hanium.dreamup.walksafe.navigation.RouteNavigator
import kr.co.hanium.dreamup.walksafe.navigation.RouteNavigatorConfig
import kr.co.hanium.dreamup.walksafe.navigation.RoutePoint
import kr.co.hanium.dreamup.walksafe.navigation.TrustedLocation
import kr.co.hanium.dreamup.walksafe.navigation.WalkingRouteRequest
import kr.co.hanium.dreamup.walksafe.navigation.parseWalkingRoute
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Native Korean TTS, synthetic speech requests. No camera, walking session, or account mutation.
 * onDone proves engine completion only; human audibility/comprehension is not measured. */
class SpeechPriorityDeviceTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private lateinit var runtime: AndroidFeedbackSpeechRuntime
    private lateinit var lastNativeStart: AtomicReference<SpeechOutputKind?>

    private class Terminal {
        val done=AtomicInteger();val failed=AtomicInteger();val cancelled=AtomicInteger()
        fun complete(){done.incrementAndGet()}
        fun fail(){failed.incrementAndGet()}
        fun cancel(){cancelled.incrementAndGet()}
        fun assertCounts(d:Int,f:Int,c:Int){assertEquals(d,done.get());assertEquals(f,failed.get());assertEquals(c,cancelled.get())}
    }
    private fun ready():AndroidFeedbackActuator {
        assumeTrue(InstrumentationRegistry.getArguments().getString("allowSpeechPriorityTest")=="true")
        val latch=CountDownLatch(1);val available=AtomicBoolean(false)
        lateinit var a:AndroidFeedbackActuator
        instrumentation.runOnMainSync {
            runtime = AndroidFeedbackSpeechRuntime(instrumentation.targetContext)
            val starts = AtomicReference<SpeechOutputKind?>(null)
            lastNativeStart = starts
            a = AndroidFeedbackActuator(runtime,
                hapticAllowed={false}, onOfflineKoreanSpeechReady={available.set(true);latch.countDown()},
                onOfflineKoreanSpeechUnavailable={latch.countDown()})
            a.guidanceDiagnosticListener = { event ->
                if (event.outcome == SpeechOutputOutcome.STARTED) starts.set(event.kind)
            }
        }
        try {assertTrue("TTS init timed out",latch.await(25,TimeUnit.SECONDS));assertTrue("Korean TTS unavailable",available.get())}
        catch(e:Throwable){instrumentation.runOnMainSync{a.close()};throw e}
        return a
    }
    private fun speaking(kind: SpeechOutputKind): Boolean =
        lastNativeStart.get() == kind && runtime.isSpeaking()

    private fun riskDeadline(): Long = SystemClock.elapsedRealtime() + DepthAgeBudget.RISK_GUIDANCE_MAX_AGE_MS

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

    @Test(timeout = 120_000)
    @SuppressLint("MissingPermission")
    fun pacedEmulatorGpsAnnouncesRightCrosswalkThenTheNextGuide() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("allowCrosswalkGpsReplay") == "true")
        kr.co.hanium.dreamup.walksafe.ForegroundAudioTestHost.open(instrumentation).use {
            val a = ready()
            val context = instrumentation.targetContext
            val gps = context.getSystemService(LocationManager::class.java)
            val fixes = LinkedBlockingQueue<Location>()
            val listener = LocationListener { fixes.offer(it) }
            try {
                val json = instrumentation.context.assets.open("directional-crosswalk-213.json")
                    .bufferedReader().use { JSONObject(it.readText()) }
                val shape = json.getJSONArray("polyline")
                fun point(index: Int) = shape.getJSONObject(index).let {
                    RoutePoint(it.getDouble("latitude"), it.getDouble("longitude"))
                }
                val route = parseWalkingRoute(json, WalkingRouteRequest(point(0), point(shape.length() - 1)))
                val navigator = RouteNavigator(RouteNavigatorConfig(noCheckNavigationTest = true)).apply { setRoute(route) }
                val spoken = mutableListOf<Int>()
                val submitted = mutableListOf<Int>()
                var activeCue: Pair<Int, String>? = null
                val nativeSequence = mutableListOf<Pair<Int?, SpeechOutputOutcome>>()
                val everWaited = AtomicBoolean(false)
                val ttsError = AtomicReference<String?>()
                main {
                    a.speechOutputListener = { event ->
                        if (event.kind == SpeechOutputKind.NAVIGATION &&
                            (event.outcome == SpeechOutputOutcome.STARTED || event.outcome == SpeechOutputOutcome.DONE)
                        ) {
                            val cue = activeCue
                            nativeSequence += cue?.first to event.outcome
                            val phase = if (event.outcome == SpeechOutputOutcome.STARTED) "START" else "DONE"
                            android.util.Log.i("CrosswalkDeviceTest",
                                "NAV_$phase guide=${cue?.first} at=${event.atElapsedRealtimeMs} text=${cue?.second}")
                        }
                    }
                    gps.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, context.mainExecutor, listener)
                }
                val beganAt = SystemClock.elapsedRealtime()
                android.util.Log.i("CrosswalkDeviceTest", "GPS_REPLAY_READY fixture=directional-crosswalk-213")
                while (SystemClock.elapsedRealtime() - beganAt < 74_000L && main { 2 !in spoken }) {
                    val fix = fixes.poll(250L, TimeUnit.MILLISECONDS) ?: continue
                    val at = fix.elapsedRealtimeNanos / 1_000_000L
                    if (at < beganAt || fix.latitude !in 37.00035..37.00060 || fix.longitude !in 126.99998..127.00021) continue
                    val now = SystemClock.elapsedRealtime()
                    main {
                        val observation = TrustedLocation(fix.latitude, fix.longitude, fix.accuracy, at)
                        val facing = RouteFacingObservation(if (fix.longitude < 127.00001) 355.0 else 55.7, 5.0, at)
                        val update = navigator.update(observation, now, false, facingObservation = facing)
                        val instruction = update.instruction
                        android.util.Log.i("CrosswalkDeviceTest", "GPS_UPDATE guide=${update.guideIndex} " +
                            "reason=${update.reason} alignment=${update.routeAlignmentDiagnostic?.reason}")
                        if (update.reason == "crosswalk_passage_wait") everWaited.set(true)
                        if (update.cancelStaleNavigationSpeech) a.cancelNavigationSpeech()
                        assertFalse(instruction.orEmpty().contains("통과 여부를 확인 중입니다"))
                        val guide = update.guideIndex
                        val token = update.speechCueToken
                        if ((guide != 1 && guide != 2) || instruction == null || token == null || guide in submitted) return@main
                        if (guide == 1) {
                            // Both crossing cues retain ordinary NAV priority. Only the verified action qualifies here.
                            if (!token.isMappedTurn || !token.isCrosswalkApproach ||
                                !instruction.contains("경로 기준 3시 방향으로 꺾으세요")) return@main
                            for (permission in listOf("건너세요", "건너도 됩니다", "건너도 안전합니다",
                                "횡단하세요", "횡단해도 됩니다", "횡단해도 안전합니다")) {
                                assertFalse("Crossing permission in turn cue: $instruction", instruction.contains(permission))
                            }
                        } else {
                            assertTrue("next guide requested before right-turn DONE", 1 in spoken)
                        }
                        assertNull("A previous navigation cue is still active", activeCue)
                        assertTrue(navigator.reserveInstruction(update))
                        activeCue = guide to instruction
                        android.util.Log.i("CrosswalkDeviceTest", "NAV_RESERVED guide=$guide text=$instruction")
                        assertEquals(NavigationSpeechDispatchResult.ACCEPTED, a.speakNavigation(
                            instruction, mappedTurn = token.isMappedTurn && !token.isCrosswalkApproach,
                            requiresExplicitTerminalCallback = true,
                            isStillValidAtStart = {
                                navigator.isInstructionStartContextCurrent(update, SystemClock.elapsedRealtime())
                            },
                            onCompleted = {
                                val doneAt = SystemClock.elapsedRealtime()
                                if (navigator.isInstructionCompletionCurrent(update, doneAt)) {
                                    navigator.acknowledgeInstruction(update, doneAt)
                                    spoken += guide
                                    activeCue = null
                                } else ttsError.set("stale completion for guide $guide")
                            },
                            onFailed = { ttsError.set("native failure for guide $guide") },
                            onCancelled = { ttsError.set("cancelled guide $guide") },
                        ))
                        submitted += guide
                    }
                    assertNull(ttsError.get())
                }
                assertNull(ttsError.get())
                assertEquals("native TTS completion order", listOf(1, 2), main { spoken.toList() })
                assertEquals("native NAV START/DONE order", listOf(
                    1 to SpeechOutputOutcome.STARTED,
                    1 to SpeechOutputOutcome.DONE,
                    2 to SpeechOutputOutcome.STARTED,
                    2 to SpeechOutputOutcome.DONE,
                ), main { nativeSequence.toList() })
                assertTrue("the app advanced with no intermediate passage evidence", everWaited.get())
                report("emulator_gps=true crosswalk_213_right_turn_start_done=true outgoing_evidence=true next_guide_start_done=true human_audibility=NOT_TESTED")
            } finally {
                main { gps.removeUpdates(listener); a.close() }
            }
        }
    }

    @Test(timeout = 45_000) fun singlePeripheralRecognitionPlaysAnActualDistanceFreeWarning() =
        kr.co.hanium.dreamup.walksafe.ForegroundAudioTestHost.open(instrumentation).use {
            verifyDistanceFreeWarning()
        }

    private fun verifyDistanceFreeWarning() {
        val a = ready()
        val safety = WalkRuntimeSafetyCoordinator(onSafeStop = { error("Unexpected stop: $it") })
        try {
            val visual = kr.co.hanium.dreamup.walksafe.runtime.vision.frame.DepthlessVisualObstacleAdvisory()
            val epoch = kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch("depthless-audio-test", 0)
            assertEquals(WalkRuntimeSafetyDisposition.NOT_CONFIGURED, safety.beginEpoch(epoch).disposition)
            val lease = Any()
            val warm = Terminal()
            main { assertEquals(NavigationSpeechDispatchResult.ACCEPTED, interaction(a, "한국어 음성 준비를 확인합니다.", warm)) }
            await("Korean TTS warmup") { warm.done.get() + warm.failed.get() > 0 }
            warm.assertCounts(1, 0, 0)
            val now = SystemClock.elapsedRealtime()
            fun observe(at: Long): NonMetricObstacleAdvisoryAction? {
                val frame = at * 1_000_000L
                val scope = kr.co.hanium.dreamup.walksafe.runtime.vision.frame.FramePresentationScope(
                    1, epoch, lease, 1L, now, now * 1_000_000L, true)
                val evidence = kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence(
                    frame, at, kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot(frame, null, null, null),
                    null, kr.co.hanium.dreamup.walksafe.navigation.TactileProjectionContext(
                        frame, null, null, null, null, null, null, null, at),
                    kr.co.hanium.dreamup.walksafe.depth.MotionContext(), false, false, geometryVersion = 0L)
                val snapshot = kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot.empty().copy(
                    identity = kr.co.hanium.dreamup.walksafe.navigation.AndroidDetectionSnapshotFrameIdentity(frame, at),
                    completedAtMs = at, capturedAtElapsedRealtimeMs = at, imageWidth = 640, imageHeight = 480,
                    detections = listOf(kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate("chair", .25f,
                        kr.co.hanium.dreamup.walksafe.depth.RectNorm(.02f, .04f, .1f, .1f))),
                    frameEvidence = evidence)
                return visual.observe(scope, 0L, snapshot, emptyList(), now)
            }
            val action = requireNotNull(observe(now - 1_400L))
            assertEquals(DEMO_RECOGNITION_WARNING_MESSAGE, action.message)
            val done = CountDownLatch(1)
            val success = AtomicBoolean(false)
            val events = mutableListOf<SpeechOutputEvent>()
            main {
                a.guidanceDiagnosticListener = { events += it }
                assertTrue(visual.policy.claimDelivery(action))
                val feedback = FeedbackAction(action.key, action.message, MessageLevel.WARNING, null,
                    "demo_camera_recognition_warning", action.validUntilMs)
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED, a.emit(feedback,
                    { success.set(visual.policy.confirmDelivery(action, SystemClock.elapsedRealtime())); done.countDown() },
                    { done.countDown() }, {
                        visual.policy.isDeliveryCurrent(action) &&
                            safety.evaluate(SystemClock.elapsedRealtime()).permitsDemoObstacleWarning(epoch)
                    }, { done.countDown() }).speech)
            }
            assertTrue("Visual warning did not finish", done.await(15, TimeUnit.SECONDS))
            assertTrue("Actual TTS did not confirm the warning", success.get())
            main {
                assertTrue(events.any { it.kind == SpeechOutputKind.RISK && it.outcome == SpeechOutputOutcome.STARTED })
                assertTrue(events.any { it.kind == SpeechOutputKind.RISK && it.outcome == SpeechOutputOutcome.DONE })
            }
            report("recognition_warning_start_done=true safety=NOT_CONFIGURED detections=1 source=SIMULATED depth=ABSENT")
        } finally { safety.close(); main { a.close() } }
    }

    @Test fun overlappingMeasuredTargetsPaintBothModelColors() = main {
        val context = instrumentation.targetContext
        val overlay = kr.co.hanium.dreamup.walksafe.DebugBboxOverlayView(context)
        overlay.layout(0, 0, 240, 260)
        val moment = SystemClock.elapsedRealtime()
        val rect = kr.co.hanium.dreamup.walksafe.depth.RectNorm(42f, 70f, 120f, 130f)
        val sam = kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningBox(
            rect, SelectedMeasuredWarning.Model.FASTSAM, "sam", moment)
        val yolo = kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningBox(
            rect, SelectedMeasuredWarning.Model.YOLO, "yolo", moment)
        var ownsSam = true
        assertTrue(overlay.showRecognitionWarning(sam) { ownsSam })
        assertTrue(overlay.showRecognitionWarning(yolo) { true })
        val bitmap = android.graphics.Bitmap.createBitmap(240, 260, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(bitmap)
            overlay.draw(canvas)
            assertEquals(0xff00e676.toInt(), bitmap.getPixel(42, 128))
            assertEquals(0xffff9800.toInt(), bitmap.getPixel(39, 128))
            ownsSam = false
            bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
            overlay.draw(canvas)
            assertEquals(0xff00e676.toInt(), bitmap.getPixel(42, 128))
            assertEquals(android.graphics.Color.TRANSPARENT, bitmap.getPixel(39, 128))
            report("same_bounds_yolo_green_fastsam_orange=true sam_owner_retired_yolo_retained=true source=SIMULATED")
        } finally {
            overlay.clear()
            bitmap.recycle()
        }
    }

    @Test(timeout = 45_000) fun measuredProximityWarningStartsCooldownOnActualKoreanSpeech() =
        kr.co.hanium.dreamup.walksafe.ForegroundAudioTestHost.open(instrumentation).use {
            verifyMeasuredProximitySpeech()
        }

    @Test(timeout = 45_000) fun delayedYoloWarningStartsActualKoreanSpeech() =
        kr.co.hanium.dreamup.walksafe.ForegroundAudioTestHost.open(instrumentation).use {
            verifyMeasuredProximitySpeech(trackPrefix = "track-")
        }

    private fun verifyMeasuredProximitySpeech(trackPrefix: String = "unknown:") {
        val a = ready()
        val terminal = Terminal()
        val maximumAge = DEMO_MEASURED_WARNING_MAX_AGE_MS
        val policy = WalkSafeFeedbackPolicy(FeedbackPolicyConfig(maxObservationAgeMs = maximumAge), proximityOnly = true)
        val startedAt = java.util.concurrent.atomic.AtomicLong(-1L)
        fun candidate(track: String, at: Long) = FeedbackCandidate("$trackPrefix$track", PROXIMITY_WARNING_MESSAGE,
            MessageLevel.WARNING, DepthSource.ARCORE_FULL_DEPTH, 0.55f, at, 1, 0L, false,
            validUntilMs = at + maximumAge, riskDistanceM = 2.5f, observedAtElapsedRealtimeMs = at,
            observationMaxAgeMs = maximumAge)
        try {
            val warm = Terminal()
            main { assertEquals(NavigationSpeechDispatchResult.ACCEPTED, interaction(a, "한국어 음성 준비를 확인합니다.", warm)) }
            await("Korean TTS warmup") { warm.done.get() + warm.failed.get() > 0 }
            warm.assertCounts(1, 0, 0)
            val outcomes = mutableListOf<SpeechOutputOutcome>()
            main {
                a.guidanceDiagnosticListener = { event ->
                    if (event.kind == SpeechOutputKind.RISK) outcomes += event.outcome
                }
                a.onValidatedObstacleSpeechStart = { at ->
                    assertTrue(startedAt.compareAndSet(-1L, at))
                    policy.noteObstacleSpeechStarted(at)
                }
                val proposedAt = SystemClock.elapsedRealtime()
                val action = requireNotNull(policy.evaluate(candidate("first", proposedAt - 1_400L), true, proposedAt))
                assertTrue(policy.claimFeedbackDelivery(action, proposedAt, proposedAt))
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED, a.emit(action, {
                    if (policy.confirmFeedbackDelivery(action, proposedAt, SystemClock.elapsedRealtime())) terminal.complete()
                }, terminal::fail, { policy.hasClaimedFeedbackDelivery(action) }, terminal::cancel).speech)
            }
            await("Actual warning must reach a terminal outcome", 15_000) {
                terminal.done.get() + terminal.failed.get() + terminal.cancelled.get() > 0
            }
            main { assertEquals(outcomes.toString(), listOf(SpeechOutputOutcome.REQUESTED, SpeechOutputOutcome.STARTED,
                SpeechOutputOutcome.DONE), outcomes) }
            terminal.assertCounts(1, 0, 0)
            val start = startedAt.get()
            assertTrue(start > 0L)
            assertNull(policy.evaluate(candidate("second", start + 2_999L), true, start + 2_999L))
            assertNotNull(policy.evaluate(candidate("second", start + 3_000L), true, start + 3_000L))
            report("proximity_warning_native_start_done=true capture_age_ms=1400 track_prefix=$trackPrefix " +
                "cooldown_2999_rejected_3000_allowed=true source=SIMULATED")
        } finally { main { a.close() } }
    }

    @Test(timeout=90_000) fun playingRouteThenInteractionArePreemptedAndStaleCancellationCannotStopRisk() {
        val a=ready();val nav=Terminal();val user=Terminal();val risk=Terminal();val suppressed=Terminal();val resumed=Terminal()
        try {
            assertEquals(NavigationSpeechDispatchResult.ACCEPTED,main {navigation(a,
                "시험용 경로 안내를 읽고 있습니다. 실제 이동 지시가 아닙니다. ".repeat(8),nav)})
            await("Native route must actually be speaking"){main{speaking(SpeechOutputKind.NAVIGATION)}}
            main{nav.assertCounts(0,0,0);assertEquals(NavigationSpeechDispatchResult.ACCEPTED,interaction(a,
                "시험용 사용자 응답입니다. 음성 우선순위를 확인하는 중입니다. ".repeat(8),user))}
            await("Route must be cancelled once"){nav.cancelled.get()==1}
            await("Interaction must own native speech"){main{speaking(SpeechOutputKind.INTERACTION)}}
            main {
                user.assertCounts(0,0,0)
                val action=FeedbackAction("synthetic-risk","시험 경고입니다. 이 음성은 실제 장애물 탐지 결과가 아닙니다.",
                    MessageLevel.WARNING,null,"synthetic-priority-test", validUntilMs = riskDeadline())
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

    @Test(timeout = 90_000)
    fun repeatedStopFramesKeepPlayingWarningUntilANewStopInterruptsIt() {
        val actuator = ready()
        val policy = WalkSafeFeedbackPolicy()
        val route = Terminal()
        val warning = Terminal()
        val stop = Terminal()
        fun candidate(id: String, level: MessageLevel, text: String, at: Long) = FeedbackCandidate(
            id, text, level, DepthSource.ARCORE_RAW_DEPTH, 0.95f, at, 8, 1_000L, false,
            validUntilMs = at + 800L, observedAtElapsedRealtimeMs = at, observationMaxAgeMs = 800L,
        )
        fun oldStop(at: Long) = candidate("old", MessageLevel.STOP, "시험용 정지 경고입니다.", at)
        fun otherWarning(at: Long) = candidate("other", MessageLevel.WARNING, "다른 물체의 시험 경고를 읽습니다. ".repeat(6), at)
        fun speak(action: FeedbackAction, at: Long, terminal: Terminal) {
            assertTrue(policy.claimFeedbackDelivery(action, at, at))
            assertEquals(NavigationSpeechDispatchResult.ACCEPTED, actuator.emit(action, {
                assertTrue(policy.confirmFeedbackDelivery(action, at, SystemClock.elapsedRealtime()))
                terminal.complete()
            }, terminal::fail, { policy.hasClaimedFeedbackDelivery(action) }, terminal::cancel).speech)
        }
        try {
            assertEquals(NavigationSpeechDispatchResult.ACCEPTED, main {
                navigation(actuator, "시험용 경로 안내입니다. ".repeat(12), route)
            })
            await("Expected native route playback") { main { speaking(SpeechOutputKind.NAVIGATION) } }
            val active = main {
                val now = SystemClock.elapsedRealtime()
                // Seed a completed warning for the old object; the other two utterances use actual Korean TTS.
                val earlier = now - 900L
                val previous = requireNotNull(policy.evaluate(oldStop(earlier), true, earlier))
                assertTrue(policy.claimFeedbackDelivery(previous, earlier, earlier))
                assertTrue(policy.confirmFeedbackDelivery(previous, earlier, earlier))
                requireNotNull(policy.evaluateCandidates(listOf(oldStop(now), otherWarning(now)), true, now)).also {
                    assertEquals("other", it.trackId)
                    speak(it, now, warning)
                }
            }
            await("Expected native warning playback") { main { speaking(SpeechOutputKind.RISK) } }
            repeat(4) {
                Thread.sleep(50)
                main {
                    val now = SystemClock.elapsedRealtime()
                    assertNull(policy.evaluateCandidates(listOf(oldStop(now), otherWarning(now)), true, now))
                    assertTrue(policy.hasClaimedFeedbackDelivery(active))
                    warning.assertCounts(0, 0, 0)
                }
            }
            main {
                val now = SystemClock.elapsedRealtime()
                val newStop = candidate("new", MessageLevel.STOP, "멈추세요. 새 장애물을 가정한 시험입니다.", now)
                val urgent = requireNotNull(policy.evaluateCandidates(listOf(oldStop(now), otherWarning(now), newStop), true, now))
                assertEquals("new", urgent.trackId)
                speak(urgent, now, stop)
            }
            await("Expected new STOP to finish", 20_000) { stop.done.get() == 1 }
            main {
                route.assertCounts(0, 0, 1)
                warning.assertCounts(0, 0, 1)
                stop.assertCounts(1, 0, 0)
            }
            report("repeated_frames=4 duplicate_dispatch=0 route_cancel=1 warning_cancel_for_new_stop=1 new_stop_done=1")
        } finally { main { actuator.close() } }
    }

    @Test(timeout=90_000) fun closeWhileSpeakingCannotCompleteOldOwnerAndNewOwnerCanSpeak() {
        val old=ready();val oldTerminal=Terminal();var next:AndroidFeedbackActuator?=null
        try {
            assertEquals(NavigationSpeechDispatchResult.ACCEPTED,main{interaction(old,
                "시험용 긴 안내입니다. 화면 소유자가 닫힌 뒤에는 완료로 처리되면 안 됩니다. ".repeat(8),oldTerminal)})
            await("Old owner must actually speak"){main{speaking(SpeechOutputKind.INTERACTION)}}
            main{old.close()}
            // close() retires the owner and clears callbacks; unlike cancellation it deliberately
            // emits no terminal. Main lifecycle separately invalidates command/feedback ownership.
            // Observe this exact contract through the complete lifetime of the next real utterance.
            main{oldTerminal.assertCounts(0,0,0)}
            val afterClose=listOf(oldTerminal.done.get(),oldTerminal.failed.get(),oldTerminal.cancelled.get())
            assertEquals(0,afterClose[0]);assertFalse(main{old.isAppSpeechActive()})
            val fresh=ready();next=fresh;val terminal=Terminal()
            main{assertEquals(NavigationSpeechDispatchResult.ACCEPTED,interaction(fresh,"새 음성 안내 시험을 완료했습니다.",terminal))}
            await("New owner must receive actual onDone",15_000){terminal.done.get()==1}
            main{terminal.assertCounts(1,0,0);assertEquals(afterClose,listOf(oldTerminal.done.get(),oldTerminal.failed.get(),oldTerminal.cancelled.get()));assertFalse(fresh.isAppSpeechActive())}
            report("closed_owner_terminals=0 callbacks_retired=true fresh_engine_actual_onDone=1 stale_callback_after_new_speech=NONE human_audibility=NOT_TESTED")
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
        val events=mutableListOf<SpeechOutputEvent>();var latest="old fixture"
        var delivered:String?=null
        try {
            main {
                a.speechOutputListener={events+=it}
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(
                    distanceTestWarning(),warning::complete,warning::fail,{true},warning::cancel,
                    distanceAfterWarning={
                        assertEquals(1,warning.done.get());reads.incrementAndGet();delivered=latest
                        ObstacleDistanceSpeech(latest,SystemClock.elapsedRealtime()+15_000){true}
                    }).speech)
            }
            await("Native STOP must start before distance is read"){main{speaking(SpeechOutputKind.RISK)}}
            main {
                assertEquals(0,reads.get());warning.assertCounts(0,0,0)
                latest="거리 안내 순서 시험입니다. 이 숫자는 측정값이 아닙니다. 약 일 점 이 미터입니다."
            }
            await("Native warning and distance must both finish",45_000){main{events.count{it.kind==SpeechOutputKind.RISK&&it.outcome==SpeechOutputOutcome.DONE}==2}}
            main {
                warning.assertCounts(1,0,0);assertEquals(1,reads.get());assertEquals(latest,delivered)
                val sequence=events.filter{it.kind==SpeechOutputKind.RISK&&it.outcome in setOf(SpeechOutputOutcome.STARTED,SpeechOutputOutcome.DONE)}
                assertEquals(listOf(SpeechOutputOutcome.STARTED,SpeechOutputOutcome.DONE,SpeechOutputOutcome.STARTED,SpeechOutputOutcome.DONE),sequence.map{it.outcome})
                assertTrue(sequence.zipWithNext().all{(x,y)->x.atElapsedRealtimeMs<=y.atElapsedRealtimeMs})
                assertFalse(a.isAppSpeechActive())
            }
            report("native_stop_then_distance=true fresh_provider_after_warning_done=true warning_done_once=true synthetic_range=true distance_accuracy_and_human_audibility=NOT_TESTED")
        } finally {main{a.close()}}
    }

    @Test(timeout=90_000) fun nativeDistanceYieldsToNewStop() = verifyDistancePreemption(MessageLevel.STOP)
    @Test(timeout=90_000) fun nativeDistanceYieldsToNewWarning() = verifyDistancePreemption(MessageLevel.WARNING)

    private fun verifyDistancePreemption(level:MessageLevel) {
        val a=ready();val warning=Terminal();val replacement=Terminal();val suppressed=Terminal()
        val events=mutableListOf<SpeechOutputEvent>()
        try {
            main {
                a.speechOutputListener={events+=it}
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(
                    distanceTestWarning(),warning::complete,warning::fail,{true},warning::cancel,
                    distanceAfterWarning={ObstacleDistanceSpeech(
                        "거리 후속 설명 중단 시험입니다. 실제 측정값이 아닙니다. ".repeat(8),
                        SystemClock.elapsedRealtime()+15_000){true}}).speech)
            }
            await("Native distance must be speaking",25_000){main{
                warning.done.get()==1&&runtime.isSpeaking()&&events.count{it.kind==SpeechOutputKind.RISK&&it.outcome==SpeechOutputOutcome.STARTED}==2
            }}
            main {
                assertEquals(NavigationSpeechDispatchResult.SUPPRESSED,interaction(a,"사용자 응답 시험",suppressed))
                assertEquals(NavigationSpeechDispatchResult.SUPPRESSED,navigation(a,"경로 안내 시험",suppressed))
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,a.emit(
                    FeedbackAction("replacement","새 경고 우선순위 시험입니다. 실제 이동 지시가 아닙니다.",level,null,"replacement-fixture", validUntilMs = riskDeadline()),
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
        val a=ready();val warning=Terminal();val events=mutableListOf<SpeechOutputEvent>();val reads=AtomicInteger()
        try {
            main {
                a.speechOutputListener={events+=it}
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
            await("Warning must actually start before owner closes"){main{speaking(SpeechOutputKind.RISK)}}
            main{a.close()};Thread.sleep(2_000)
            main{warning.assertCounts(0,0,0);assertEquals(0,reads.get());assertFalse(a.isAppSpeechActive())}
            report("native_warning_owner_closed=true distance_provider_calls=0 old_completion=0 observation_ms=2000")
        } finally {main{a.close()}}
    }

    private fun distanceTestWarning()=FeedbackAction("distance-test-stop",
        "멈추세요. 음성 순서를 확인하는 시험입니다. 실제 장애물 감지가 아닙니다.",
        MessageLevel.STOP,null,"distance-test-fixture", validUntilMs = riskDeadline())

    private fun verifyNativeFocusLoss(gain:Int) {
        val a=ready();val interrupted=Terminal();val replay=Terminal()
        val focusLost=AtomicInteger()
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
                a.speechOutputListener={if(it.outcome==SpeechOutputOutcome.FOCUS_LOST) focusLost.incrementAndGet()}
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,interaction(a,message,interrupted))
            }
            await("Actual native TTS must start before focus changes"){main{speaking(SpeechOutputKind.INTERACTION)}}
            assertEquals(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED,main{manager.requestAudioFocus(competing)})
            await("Native focus loss must fail the unfinished utterance"){interrupted.failed.get()==1}
            await("Interrupted native TTS must stop"){main{!runtime.isSpeaking()&&!a.isAppSpeechActive()}}
            main{interrupted.assertCounts(0,1,0);assertEquals(1,focusLost.get())}
            main{manager.abandonAudioFocusRequest(competing)}
            Thread.sleep(400)
            main{assertFalse("Focus return must not automatically resume old speech",a.isAppSpeechActive())
                assertEquals(NavigationSpeechDispatchResult.ACCEPTED,interaction(a,message,replay))}
            await("Same text explicit replay must finish",20_000){replay.done.get()==1}
            main{interrupted.assertCounts(0,1,0);replay.assertCounts(1,0,0);assertEquals(1,focusLost.get());assertFalse(a.isAppSpeechActive())}
            report("native_competing_focus_gain=$gain focus_lost=1 failed=1 old_done=0 explicit_same_text_done=1 automatic_resume=false human_audibility=NOT_TESTED other_uid_call_not_tested=true")
        } finally {main{manager.abandonAudioFocusRequest(competing);a.close()}}
    }

}

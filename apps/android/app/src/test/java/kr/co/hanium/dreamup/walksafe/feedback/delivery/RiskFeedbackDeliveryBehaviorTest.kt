package kr.co.hanium.dreamup.walksafe.feedback.delivery

import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.device.*
import kr.co.hanium.dreamup.walksafe.feedback.*
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.voice.interaction.port
import org.junit.Assert.*
import org.junit.Test

/** Production policy + production actuator native START/DONE path; fake only device/effect boundaries. */
class RiskFeedbackDeliveryBehaviorTest {
    @Test fun distanceFollowsNativeStopCompletionAndUsesCurrentSourceOnly() {
        for (expire in listOf(false, true)) {
            val f = RiskFixture(); f.runtime.ready()
            val action = f.reserve(level = MessageLevel.STOP)
            val measured = deliveryRiskOutput().copy(trackId = action.trackId,
                userFacing = UserFacingDepth(null, MessageLevel.STOP, action.message), measuredSurfaceRangeM = 1.25f)
            val dispatch = f.dispatch(action).copy(distanceOutputsByDeliveryKey = mapOf(action.deliveryKey to measured))
            f.controller.emitTactileFrameFeedback(dispatch)
            val warning = f.runtime.spoken.single()
            assertEquals(action.message, warning.message)
            f.runtime.start(warning.id)
            if (expire) f.runtime.advanceBy(701)
            f.runtime.done(warning.id)
            assertEquals(if (expire) 1 else 2, f.runtime.spoken.size)
            if (!expire) assertEquals("카메라에서 감지된 표면까지 약 1.3미터입니다.", f.runtime.spoken.last().message)
        }
    }

    @Test fun measuredDemoWarningAtMinimumConfidenceStartsWhenSharedTimingIsMissingButNotAfterStop() {
        for (state in listOf(WalkRuntimeSafetyDisposition.AWAITING_EVIDENCE, WalkRuntimeSafetyDisposition.SAFE_STOP_LATCHED)) {
            val policy = WalkSafeFeedbackPolicy(FeedbackPolicyConfig(maxObservationAgeMs = 2_000L), proximityOnly = true)
            val f = RiskFixture(policy).apply { safety = state }
            f.runtime.ready()
            val at = f.runtime.now
            val warning = requireNotNull(policy.evaluate(
                FeedbackCandidate("demo-side", PROXIMITY_WARNING_MESSAGE, MessageLevel.WARNING,
                    DepthSource.ARCORE_FULL_DEPTH, .50f, at, 1, 0, false,
                    validUntilMs = at + 2_000L, riskDistanceM = 0.6f,
                    observedAtElapsedRealtimeMs = at, observationMaxAgeMs = 2_000L), true, at))
            f.controller.emitTactileFrameFeedback(f.dispatch(warning))
            if (state == WalkRuntimeSafetyDisposition.SAFE_STOP_LATCHED) {
                assertTrue(f.runtime.spoken.isEmpty())
            } else {
                val speech = f.runtime.spoken.single()
                assertEquals(PROXIMITY_WARNING_MESSAGE, speech.message)
                f.runtime.start(speech.id); f.runtime.done(speech.id)
                assertTrue(f.events.contains("risk_feedback_emitted"))
            }
        }
    }

    @Test fun aFreshWarningCanSpeakAfterTheMappedTurnWithoutConsumingThePreviousReservation() {
        val policy = WalkSafeFeedbackPolicy(FeedbackPolicyConfig(maxObservationAgeMs = 2_000L), proximityOnly = true)
        val f = RiskFixture(policy).apply { safety = WalkRuntimeSafetyDisposition.AWAITING_EVIDENCE }
        f.runtime.ready()
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED, f.actor.speakNavigation(
            "3시 방향으로 꺾으세요.", requiresExplicitTerminalCallback = true, mappedTurn = true))
        val turn = f.runtime.spoken.single()
        f.runtime.start(turn.id)
        fun freshWarning(): FeedbackAction {
            val at = f.runtime.now
            return requireNotNull(policy.evaluate(
                FeedbackCandidate("obstacle", PROXIMITY_WARNING_MESSAGE, MessageLevel.WARNING,
                    DepthSource.ARCORE_FULL_DEPTH, .9f, at, 1, 0, false,
                    validUntilMs = at + 2_000L, riskDistanceM = 1.5f,
                    observedAtElapsedRealtimeMs = at, observationMaxAgeMs = 2_000L), true, at))
        }
        val deferred = freshWarning()
        f.controller.emitTactileFrameFeedback(f.dispatch(deferred))
        assertEquals(listOf(turn), f.runtime.spoken)
        assertFalse(policy.hasClaimedFeedbackDelivery(deferred))
        assertEquals(0, f.runtime.vibrationCalls)
        f.runtime.advanceBy(500L)
        f.runtime.done(turn.id)
        assertEquals(listOf(turn), f.runtime.spoken)
        f.controller.emitTactileFrameFeedback(f.dispatch(freshWarning()))
        assertEquals(PROXIMITY_WARNING_MESSAGE, f.runtime.spoken.last().message)
    }

    @Test fun measuredWarningCanInterruptCrossingReferenceWithNativeSpeechAndVibration() {
        val policy = WalkSafeFeedbackPolicy(FeedbackPolicyConfig(maxObservationAgeMs = 2_000L), proximityOnly = true)
        val f = RiskFixture(policy).apply { safety = WalkRuntimeSafetyDisposition.AWAITING_EVIDENCE }
        f.runtime.acceptsVibration = true
        f.runtime.ready()
        var crossingCancelled = 0
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED, f.actor.speakNavigation(
            "경로 기준 3시 방향에 횡단보도가 있습니다. 주변을 확인하세요.",
            requiresExplicitTerminalCallback = true, onCancelled = { crossingCancelled++ }))
        f.runtime.start(f.runtime.spoken.single().id)

        val action = reserveMeasuredDemoWarning(f, "obstacle")
        f.controller.emitTactileFrameFeedback(f.dispatch(action))
        val warning = f.runtime.spoken.last()
        assertEquals(PROXIMITY_WARNING_MESSAGE, warning.message)
        assertTrue(policy.hasClaimedFeedbackDelivery(action))
        assertEquals(1, f.runtime.vibrationCalls)
        assertEquals(1, crossingCancelled)
        f.runtime.start(warning.id)
        f.runtime.done(warning.id)
        assertTrue(f.events.contains("risk_feedback_emitted"))
    }

    @Test fun retiringGuardedIntroCannotStopReplacementCommandAudio() {
        val f = RiskFixture()
        f.runtime.ready()
        val introGuard = { true }
        var introCancelled = 0
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED, f.actor.speakGuardedHomeCommandInteraction(
            "경로 안내를 시작합니다.", introGuard, onFailed = { fail("Unexpected intro failure") },
            onCancelled = { introCancelled++ }))
        val intro = f.runtime.spoken.single()
        f.runtime.start(intro.id)
        f.actor.cancelGuardedCommandInteraction(introGuard)
        assertEquals(1, introCancelled)
        assertEquals(1, f.runtime.stops)

        var confirmationDone = 0
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED, f.actor.speakGuardedHomeCommandInteraction(
            "확인 후 출발해 주세요.", { true }, onFailed = { fail("Unexpected confirmation failure") },
            onCompleted = { confirmationDone++ }))
        val confirmation = f.runtime.spoken.last()
        f.runtime.start(confirmation.id)
        f.actor.cancelGuardedCommandInteraction(introGuard)
        f.runtime.done(intro.id)
        assertEquals(1, f.runtime.stops)
        assertEquals(1, introCancelled)
        f.runtime.done(confirmation.id)
        assertEquals(1, confirmationDone)
    }

    @Test fun speechReadyReevaluationCannotFallBackToDepthlessOrLowConfidenceWarnings() {
        for (input in listOf(deliveryRiskOutput(true),
            deliveryRiskOutput().copy(riskDistanceM = null),
            deliveryRiskOutput().copy(confidence = DepthConfidenceBreakdown(Math.nextDown(.50f), 1f, 1f, 1f, 1f, 1f, 1f, 1f)),
            deliveryRiskOutput().copy(rawYoloClassId = 3))) {
            val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true))
            f.runtime.ready()
            f.controller.rememberSpeechReadyRiskInput(deliveryFrame(listOf(input)), false, true,
                producerIsCurrent = { true }, currentGateAllowsAlerts = { true }, nowElapsedRealtimeMs = { f.runtime.now })
            f.controller.reevaluateCurrentRiskAfterSpeechReady(f.actor, f.generation, f.runtime.now)
            assertTrue("No RISK or ADVISORY for invalid obstacle evidence", f.runtime.spoken.isEmpty())
        }
    }

    @Test fun readyReevaluationProjectsUnlabelledMeasurementIntoDemoWarning() {
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true)).apply {
            safety = WalkRuntimeSafetyDisposition.AWAITING_EVIDENCE
        }
        f.runtime.ready()
        val measured = deliveryRiskOutput().copy(userFacing = UserFacingDepth(null, MessageLevel.NONE, null),
            confidence = DepthConfidenceBreakdown(.50f, 1f, 1f, 1f, 1f, 1f, 1f, 1f), trackAgeFrames = 1, trackStableMs = 0)
        f.controller.rememberSpeechReadyRiskInput(deliveryFrame(listOf(measured)), false, false,
            producerIsCurrent = { true }, currentGateAllowsAlerts = { true }, nowElapsedRealtimeMs = { f.runtime.now })
        f.controller.reevaluateCurrentRiskAfterSpeechReady(f.actor, f.generation, f.runtime.now)
        assertEquals(PROXIMITY_WARNING_MESSAGE, f.runtime.spoken.single().message)
    }

    @Test fun unconfiguredProductionSafetyAllowsOnlyTheActiveDemoWarning() {
        for ((demo, active, cameraAllows, shouldSpeak) in listOf(
                listOf(true, true, true, true),
                listOf(true, false, true, false),
                listOf(true, true, false, false),
                listOf(false, true, true, false),
            )) {
            val policy = WalkSafeFeedbackPolicy(proximityOnly = demo)
            val f = RiskFixture(policy).apply { gate = cameraAllows }
            val safety = WalkRuntimeSafetyCoordinator(onSafeStop = { error("Unexpected stop: $it") })
            try {
                val epoch = requireNotNull(f.epoch)
                assertEquals(WalkRuntimeSafetyDisposition.NOT_CONFIGURED, safety.beginEpoch(epoch).disposition)
                if (!active) assertTrue(safety.retireEpoch(epoch))
                f.safetyDecision = safety::evaluate
                f.runtime.ready()
                val at = f.runtime.now
                val warning = requireNotNull(policy.evaluate(
                    FeedbackCandidate("unconfigured-demo", PROXIMITY_WARNING_MESSAGE, MessageLevel.WARNING,
                        DepthSource.ARCORE_FULL_DEPTH, .9f, at, 3, 800L, false,
                        validUntilMs = at + 800L, riskDistanceM = .6f,
                        observedAtElapsedRealtimeMs = at, observationMaxAgeMs = 800L), true, at))
                f.controller.emitTactileFrameFeedback(f.dispatch(warning))
                if (shouldSpeak) {
                    val speech = f.runtime.spoken.single()
                    assertEquals(PROXIMITY_WARNING_MESSAGE, speech.message)
                    f.runtime.start(speech.id)
                    f.runtime.done(speech.id)
                    assertTrue(f.events.contains("risk_feedback_emitted"))
                } else assertTrue(f.runtime.spoken.isEmpty())
            } finally { safety.close() }
        }
    }

    @Test fun newerFramesAndRecognitionCannotReplaceTheQueuedDemoSpeech() {
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true))
        f.actor.onValidatedObstacleSpeechStart = f.policy::noteObstacleSpeechStarted
        f.runtime.ready()
        var exactReceiptCurrent = true
        val first = reserveMeasuredDemoWarning(f, "first")
        val frame = f.dispatch(first)
        f.controller.emitTactileFrameFeedback(frame, startIsCurrent = { exactReceiptCurrent })
        val original = f.runtime.spoken.single()
        f.runtime.advanceBy(120L)
        exactReceiptCurrent = false
        f.controller.emitTactileFrameFeedback(frame.copy(action = null, activeFeedbackDeliveryKeys = emptySet()))

        assertEquals(NavigationSpeechDispatchResult.SUPPRESSED, demoMeasuredSpeech(f) { true })
        assertEquals(listOf(original), f.runtime.spoken)
        f.runtime.start(original.id)
        f.runtime.done(original.id)
        assertEquals(1, f.events.count { it == "risk_feedback_emitted" })

        f.runtime.advanceBy(2_999L)
        assertEquals(NavigationSpeechDispatchResult.SUPPRESSED, demoMeasuredSpeech(f) { true })
        f.runtime.advanceBy(1L)
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED, demoMeasuredSpeech(f) { true })
        val next = f.runtime.spoken.last()
        assertEquals(PROXIMITY_WARNING_MESSAGE, next.message)
        f.runtime.start(next.id)
        f.runtime.done(next.id)
    }

    @Test fun queuedDemoSpeechDoesNotRenewAnExpiredCaptureOrIgnoreLiveRevocation() {
        for (revoke in listOf<(RiskFixture, FeedbackAction) -> Unit>(
            { f, _ -> f.screenCenterAllowed = false },
            { f, _ -> f.gate = false },
            { f, _ -> f.safety = WalkRuntimeSafetyDisposition.SAFE_STOP_LATCHED },
            { f, _ -> f.epoch = WalkRuntimeEpoch("another-walk", 0) },
            { f, action -> f.runtime.advanceBy(action.validUntilMs - f.runtime.now + 1L) },
        )) {
            val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true))
            val validatedStarts = mutableListOf<Long>()
            f.actor.onValidatedObstacleSpeechStart = { validatedStarts.add(it) }
            f.runtime.ready()
            val action = reserveMeasuredDemoWarning(f, "revoked")
            f.controller.emitTactileFrameFeedback(f.dispatch(action))
            val speech = f.runtime.spoken.single()
            revoke(f, action)
            f.runtime.start(speech.id)
            assertTrue(validatedStarts.isEmpty())
            assertFalse(f.actor.isAppSpeechActive())
            assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
        }
    }

    @Test fun invalidQueuedRecognitionYieldsOnlyAfterItsOwnStartCheckCancelsIt() {
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true))
        val validatedStarts = mutableListOf<Long>()
        f.actor.onValidatedObstacleSpeechStart = { validatedStarts.add(it) }
        f.runtime.ready()
        var current = true
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED, demoMeasuredSpeech(f) { current })
        val original = f.runtime.spoken.single()
        current = false
        assertEquals(NavigationSpeechDispatchResult.SUPPRESSED, demoMeasuredSpeech(f, "second") { true })
        assertEquals(listOf(original), f.runtime.spoken)
        f.runtime.start(original.id)
        assertTrue(validatedStarts.isEmpty())
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED, demoMeasuredSpeech(f, "second") { true })
        f.runtime.start(f.runtime.spoken.last().id)
        assertEquals(listOf(f.runtime.now), validatedStarts)
    }

    private fun reserveMeasuredDemoWarning(f: RiskFixture, track: String): FeedbackAction {
        val at = f.runtime.now
        return requireNotNull(f.policy.evaluate(FeedbackCandidate(
            track, PROXIMITY_WARNING_MESSAGE, MessageLevel.WARNING, DepthSource.ARCORE_FULL_DEPTH,
            .50f, at, 1, 0L, false, validUntilMs = at + 2_000L, riskDistanceM = .6f,
            observedAtElapsedRealtimeMs = at, observationMaxAgeMs = 2_000L,
        ), true, at))
    }

    private fun demoMeasuredSpeech(
        f: RiskFixture,
        track: String = "next-measured",
        current: () -> Boolean,
    ): NavigationSpeechDispatchResult {
        val now = f.runtime.now
        val measured = deliveryRiskOutput().copy(trackId = track,
            sourceObservedAtElapsedRealtimeMs = now, sourceValidUntilElapsedRealtimeMs = now + 800L)
        val candidate = requireNotNull(measured.proximityFeedbackOutput(now)?.toFeedbackCandidate())
        // Independent valid producer reservation; the shared actuator must still enforce queue lock/cooldown.
        val producer = WalkSafeFeedbackPolicy(proximityOnly = true)
        val action = requireNotNull(producer.evaluate(candidate, true, now))
        assertTrue(producer.claimFeedbackDelivery(action, now, now))
        return f.actor.emit(action, onSpeechCompleted = null, onSpeechFailed = null,
            isStillValidAtStart = { current() && f.policy.obstacleSpeechAllowed(f.runtime.now) }).speech
    }

    @Test fun controllerConstructionReadsNoAuthorityClockOrSdkAndSchedulesNothing() {
        val f=RiskFixture()
        assertTrue(f.events.isEmpty());assertEquals(0,f.clockReads);assertTrue(f.timers.isEmpty())
    }
    @Test fun acceptedSpeechDoesNotConfirmUntilNativeDoneAndCompletionCanOutliveCapture() {
        val f=RiskFixture();f.runtime.ready();val action=f.deliver()
        assertTrue(f.policy.hasClaimedFeedbackDelivery(action));assertFalse(f.events.contains("risk_feedback_emitted"))
        val speech=f.runtime.spoken.single();f.runtime.start(speech.id);f.runtime.advanceBy(701)
        f.runtime.done(speech.id);f.runtime.done(speech.id)
        assertEquals(1,f.events.count{it=="risk_feedback_emitted"});assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
        assertFalse(f.policy.canSpeakNavigation(f.runtime.now))
    }
    @Test fun lifetimeEpochAndMountingRetirementDoNotConfirmLateDone() {
        for(retire in listOf<(RiskFixture)->Unit>({it.generation++},{it.epoch=WalkRuntimeEpoch("new",0)},{it.mounted=false})) {
            val f=RiskFixture();f.runtime.ready();val action=f.deliver();val speech=f.runtime.spoken.single();f.runtime.start(speech.id)
            retire(f);f.runtime.done(speech.id)
            assertFalse(f.events.contains("risk_feedback_emitted"));assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
        }
    }
    @Test fun riskInterruptsGatewayBeforeRecognitionButInformationDoesNot() {
        val f=RiskFixture();f.runtime.ready();f.recognizing=true;f.deliver()
        assertEquals(listOf("gateway:risk_feedback","recognizer"),f.events.filter{it.startsWith("gateway")||it=="recognizer"})
        val info=RiskFixture();info.runtime.ready();info.recognizing=true
        info.deliver(level=MessageLevel.INFO)
        assertFalse(info.events.any{it.startsWith("gateway")||it=="recognizer"})
        assertTrue(info.runtime.spoken.isEmpty())
    }
    @Test fun failedNativeSpeechUsesOnlyAcceptedVibrationTimerAndNeverDispatchAck() {
        val f=RiskFixture();f.runtime.acceptsVibration=true;f.runtime.ready();val action=f.deliver(level=MessageLevel.WARNING)
        val speech=f.runtime.spoken.single();f.runtime.start(speech.id);f.runtime.nativeError(speech.id)
        assertEquals(1,f.timers.size);assertFalse(f.events.contains("risk_feedback_emitted"))
        val (task,delay)=f.timers.entries.single();assertTrue(delay>=1)
        f.runtime.advanceBy(delay);task.run()
        assertEquals(1,f.events.count{it=="risk_feedback_emitted"});assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
        val rejected=RiskFixture();rejected.runtime.ready();val failed=rejected.deliver()
        rejected.runtime.nativeError(rejected.runtime.spoken.single().id)
        assertTrue(rejected.timers.isEmpty());assertFalse(rejected.policy.hasClaimedFeedbackDelivery(failed))
    }
    @Test fun oldTerminalRunnableCannotConfirmOrClearTheReplacementTimer() {
        val f=RiskFixture();f.runtime.acceptsVibration=true;val first=f.deliver(level=MessageLevel.WARNING)
        val old=f.timers.keys.single();f.controller.cancelPendingFeedbackTerminalResolution()
        f.runtime.advanceBy(600);val second=f.deliver(track="new-risk",level=MessageLevel.STOP)
        val latest=f.timers.keys.single();assertNotSame(old,latest)
        old.run();assertFalse(f.events.contains("risk_feedback_emitted"));assertTrue(f.policy.hasClaimedFeedbackDelivery(second))
        assertFalse(f.policy.hasClaimedFeedbackDelivery(first));latest.run()
        assertEquals(1,f.events.count{it=="risk_feedback_emitted"})
    }
    @Test fun rejectedReplacementPreservesClaimAndTimerOfAcceptedOldWaveform() {
        val f=RiskFixture();f.runtime.acceptsVibration=true
        val first=f.reserve(level=MessageLevel.STOP,ttc=2_000,distance=1.1f)
        f.controller.emitTactileFrameFeedback(f.dispatch(first));val old=f.timers.keys.single()
        f.runtime.advanceBy(800);val proposal=f.reserve(level=MessageLevel.STOP,ttc=250,distance=1.0f)
        assertNotNull(proposal.replacesDeliveryOwner)
        f.controller.emitTactileFrameFeedback(f.dispatch(proposal),startIsCurrent={false})
        assertSame(old,f.timers.keys.single());assertTrue(f.policy.hasClaimedFeedbackDelivery(first))
        assertFalse(f.policy.hasClaimedFeedbackDelivery(proposal))
        old.run();assertEquals(1,f.events.count{it=="risk_feedback_emitted"})
    }

    @Test fun expiredStartAndRevokedGateRejectBeforeNativeSpeech() {
        for(retire in listOf<(RiskFixture)->Unit>({it.runtime.advanceBy(701)},{it.gate=false},{it.foreground=false})) {
            val f=RiskFixture();f.runtime.ready();val action=f.reserve();retire(f)
            f.controller.emitTactileFrameFeedback(f.dispatch(action))
            assertTrue(f.runtime.spoken.isEmpty());assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
        }
    }
    @Test fun readyReevaluationIsLatestSlotOnlyAndRechecksReentrantProducerIdentity() {
        val f=RiskFixture();f.runtime.ready();var replaces=false
        f.controller.rememberSpeechReadyRiskInput(deliveryFrame(listOf(deliveryRiskOutput())),false,false,
            producerIsCurrent={ if(!replaces){replaces=true;f.controller.clearSpeechReadyRiskInput()};true },
            currentGateAllowsAlerts={true},nowElapsedRealtimeMs={f.runtime.now})
        f.controller.reevaluateCurrentRiskAfterSpeechReady(f.actor,f.generation,f.runtime.now)
        assertTrue(replaces);assertEquals(0,f.frameDispatches);assertTrue(f.runtime.spoken.isEmpty())
    }
    @Test fun readyReevaluatesRealFrameCoordinatorForCautionButNeverReplaysInfo() {
        for(level in listOf(MessageLevel.INFO,MessageLevel.CAUTION)) {
            val f=RiskFixture();f.runtime.ready()
            val depth=deliveryRiskOutput().copy(userFacing=UserFacingDepth(null,level,"현재 위험 $level"))
            f.controller.rememberSpeechReadyRiskInput(deliveryFrame(listOf(depth)),false,false,
                producerIsCurrent={true},currentGateAllowsAlerts={f.gate},nowElapsedRealtimeMs={f.runtime.now})
            f.controller.reevaluateCurrentRiskAfterSpeechReady(f.actor,f.generation,f.runtime.now)
            assertEquals(if(level==MessageLevel.INFO)0 else 1,f.frameDispatches)
            assertEquals(if(level==MessageLevel.INFO)0 else 1,f.runtime.spoken.size)
            if(level==MessageLevel.CAUTION){val speech=f.runtime.spoken.single();f.runtime.start(speech.id);f.runtime.done(speech.id);assertTrue(f.events.contains("risk_feedback_emitted"))}
        }
    }
    @Test fun sourceReceiptRemainsTypedAndGateFailureDoesNotDispatchReadyFrame() {
        val f=RiskFixture();f.runtime.ready();val receipt=Any();f.currentReceipt=receipt
        f.controller.rememberSpeechReadyRiskInput(deliveryFrame(listOf(deliveryRiskOutput())),false,false,
            producerIsCurrent={true},currentGateAllowsAlerts={f.gate},sourceReceipt=receipt,nowElapsedRealtimeMs={f.runtime.now})
        f.gate=false;f.controller.reevaluateCurrentRiskAfterSpeechReady(f.actor,f.generation,f.runtime.now)
        assertEquals(0,f.frameDispatches)
        f.gate=true;f.controller.reevaluateCurrentRiskAfterSpeechReady(f.actor,f.generation,f.runtime.now)
        assertSame(receipt,f.lastDispatchedReceipt);assertEquals(1,f.frameDispatches)
    }
}

internal class RiskFixture(
    val policy: WalkSafeFeedbackPolicy = WalkSafeFeedbackPolicy(),
    publishMeasuredWarningTarget: ((SelectedMeasuredWarning, Long) -> Unit)? = null,
) {
    val runtime=DeliveryNativeRuntime();val lock=Any();val mountingLock=Any()
    var generation=7;var foreground=true;var epoch:WalkRuntimeEpoch?=WalkRuntimeEpoch("risk-walk",0)
    var gate=true;var mounted=true;var recognizing=false;var clockReads=0;var frameDispatches=0
    var safety = WalkRuntimeSafetyDisposition.ALLOW_SAFETY_OUTPUT
    var safetyDecision: ((Long) -> WalkRuntimeSafetyDecision)? = null
    var screenCenterAllowed = true
    var freshUnknown = emptyList<UnknownObjectFeedbackBatch>()
    var currentReceipt:Any?=null;var lastDispatchedReceipt:Any?=null
    val events=mutableListOf<String>();val timers=linkedMapOf<Runnable,Long>()
    val actor=AndroidFeedbackActuator(runtime=runtime,hapticAllowed={true})
    var currentActor:AndroidFeedbackActuator?=actor
    val coordinator: AndroidTactileFrameCoordinator = createProductionAndroidTactileFrameCoordinator(policy,TactileFrameFeedbackActuator { deliverDispatch(it) })
    val controller: RiskFeedbackDeliveryController<Any> = RiskFeedbackDeliveryController<Any>(policy,lock,mountingLock,
        admission=port { n,a -> when(n){
            "generation"->generation;"lifecycleCurrent"->foreground&&a[0]==generation
            "runtimeEpochOrNull"->epoch;"runtimeEpochCurrent"->a[0]==epoch
            "evaluateSafety"->safetyDecision?.invoke(a[0] as Long) ?: WalkRuntimeSafetyDecision(safety,epoch)
            "qualitativeAllowsWork","deviceGateAllowsAlerts"->gate
            "screenCenterAllows"->screenCenterAllowed
            "freshUnknownFeedbackBatches"->freshUnknown;"unknownFeedbackTrackIsCurrent"->true
            "phoneMountingOutputsAllowed"->{assertTrue(Thread.holdsLock(mountingLock));mounted}
            else->error(n)
        } },
        output=port { n,a->when(n){
            "currentActor","ensureActor"->currentActor
            "reconcileTalkBackRiskTracks"->{events+="reconcile";null}
            "guidanceVoiceInputActive","recognitionActive"->recognizing
            "cancelGatewaySpeechInteraction"->{events+="gateway:${a[0]}";null}
            "cancelVoiceCommandRecognition"->{events+="recognizer";recognizing=false;null}
            else->error(n)
        } },
        scheduler=port {n,a->when(n){
            "nowMs"->{clockReads++;runtime.now};"isMainThread","hasTerminalView"->true
            "runOnUiThread"->{@Suppress("UNCHECKED_CAST") (a[0] as ()->Unit).invoke();null}
            "postTerminal"->{timers[a[0] as Runnable]=a[1] as Long;null}
            "removeTerminal"->{timers.remove(a[0]);null}
            else->error(n)
        } },
        log=port{n,a->when(n){"initialized"->true;"recordEvent"->{events+=a[0] as String;null};else->error(n)}},
        frames=object:RiskFeedbackFrameDelivery<Any>{
            override fun deliver(dispatch:TactileFrameFeedbackDispatch)=deliverDispatch(dispatch)
            override fun dispatchTactileFrameFeedback(frame:TactileSnapshotFrameResult,stale:Boolean,deviceGateAllowsAlerts:Boolean,
                nowMs:Long,feedbackActuatorOverride:TactileFrameFeedbackActuator?,independentFreshOutputs:List<UnknownObjectFeedbackBatch>,warningContext:WarningRegionContext?):TactileFrameFeedbackDispatch {
                frameDispatches++
                return coordinator.dispatchFeedback(frame,stale,deviceGateAllowsAlerts,nowMs,feedbackActuatorOverride,independentFreshOutputs,warningContext)
            }
            override fun dispatchConsumedTactileFrameFeedback(receipt:Any,frame:TactileSnapshotFrameResult,stale:Boolean,deviceGateAllowsAlerts:Boolean,
                nowMs:Long,feedbackActuatorOverride:TactileFrameFeedbackActuator?,independentFreshOutputs:List<UnknownObjectFeedbackBatch>,warningContext:WarningRegionContext?):TactileFrameFeedbackDispatch? {
                if(receipt!==currentReceipt)return null
                lastDispatchedReceipt=receipt
                return dispatchTactileFrameFeedback(frame,stale,deviceGateAllowsAlerts,nowMs,feedbackActuatorOverride,independentFreshOutputs,warningContext)
            }
        }, publishMeasuredWarningTarget = publishMeasuredWarningTarget)
    fun reserve(track:String="risk",level:MessageLevel=MessageLevel.CAUTION,ttc:Long?=null,distance:Float=1f):FeedbackAction = requireNotNull(policy.evaluate(
        FeedbackCandidate(track,"위험 $track",level,DepthSource.ARCORE_RAW_DEPTH,.99f,runtime.now,10,1000,false,
            validUntilMs=runtime.now+700,timeToCollisionMs=ttc,riskDistanceM=distance,observedAtElapsedRealtimeMs=runtime.now,observationMaxAgeMs=700),true,runtime.now))
    fun dispatch(action:FeedbackAction)=TactileFrameFeedbackDispatch(setOf(action.trackId),setOf(action.deliveryKey),true,action,runtime.now,
        distanceOutputsByDeliveryKey=mapOf(action.deliveryKey to deliveryRiskOutput().copy(trackId=action.trackId,
            sourceObservedAtElapsedRealtimeMs=runtime.now,sourceValidUntilElapsedRealtimeMs=action.validUntilMs)))
    fun deliver(track:String="risk",level:MessageLevel=MessageLevel.CAUTION):FeedbackAction=reserve(track,level).also{controller.emitTactileFrameFeedback(dispatch(it))}
    private fun deliverDispatch(dispatch:TactileFrameFeedbackDispatch): Unit =controller.emitTactileFrameFeedback(dispatch)
}

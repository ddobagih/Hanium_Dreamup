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
            if (!expire) assertEquals("카메라 기준 약 1점3미터, 감지된 표면까지입니다.", f.runtime.spoken.last().message)
        }
    }

    @Test fun sameSpokenRangeSurvivesAFreshFrameBeforeNativeStart() {
        assertTrue(distanceStillPlayingAfterRefresh { it.copy(measuredSurfaceRangeM = 1.32f) })
    }

    @Test fun namedDistanceAfterAStartedWarningRequiresItsOwnCurrentProducerAndMeasurement() =
        checkDistanceAfterStartedWarning(unnamed = false)

    @Test fun unnamedDistanceAfterAStartedWarningRequiresItsOwnCurrentProducerAndMeasurement() =
        checkDistanceAfterStartedWarning(unnamed = true)

    @Test fun newerIndependentDepthBeforeUiPublicationMustSupportTheNumberAtPreparationAndNativeStart() {
        for (beforeDone in listOf(true, false)) {
            for (newRange in listOf(.72f, 1.4f, null)) {
                val f = RiskFixture()
                f.runtime.ready()
                val epoch = requireNotNull(f.epoch)
                val action = f.reserve(track = "unknown:1:7", level = MessageLevel.STOP)
                val initial = deliveryRiskOutput().copy(trackId = action.trackId, className = UnknownObjectFeedbackPolicy.CLASS_NAME,
                    walkingObstacleCandidate = true, measuredSurfaceRangeM = .7f,
                    userFacing = UserFacingDepth(null, action.level, action.message))
                fun measuredBatch(depth: TrackedObjectDepth) = UnknownObjectFeedbackBatch(depth.frameId, depth.timestampMs,
                    requireNotNull(depth.sourceObservedAtElapsedRealtimeMs) * 1_000_000L, f.runtime.now, epoch, listOf(depth))
                f.unknownBatches = listOf(measuredBatch(initial))
                val publication = f.dispatch(action).copy(distanceOutputsByDeliveryKey = mapOf(action.deliveryKey to initial))
                f.controller.emitTactileFrameFeedback(publication, FeedbackRejectionProducerScope(epoch, 4, 7), { true }, { true })
                val warning = f.runtime.spoken.single()
                f.runtime.start(warning.id)
                f.runtime.advanceBy(10L)
                fun updateSecondaryOnly() {
                    f.unknownBatches = listOf(measuredBatch(initial.copy(frameId = initial.frameId + 10_000_000L,
                        timestampMs = initial.timestampMs + 10, sourceObservedAtElapsedRealtimeMs = f.runtime.now,
                        measuredSurfaceRangeM = newRange)))
                }
                if (beforeDone) updateSecondaryOnly()
                f.runtime.done(warning.id)
                val detail = f.runtime.spoken.drop(1).singleOrNull()
                if (beforeDone && newRange != .72f) {
                    assertNull("The changed surface must withdraw its numeric detail before publication", detail)
                    continue
                }
                assertEquals("카메라 기준 약 0점7미터, 감지된 표면까지입니다.", requireNotNull(detail).message)
                if (!beforeDone) updateSecondaryOnly()
                f.runtime.start(detail.id)
                assertEquals("The current independently measured surface must support the prepared number",
                    newRange == .72f, f.actor.isAppSpeechActive())
            }
        }
    }

    private fun checkDistanceAfterStartedWarning(unnamed: Boolean) {
        for (case in listOf("continuous", "no-proof", "other-camera", "other-track", "other-depth",
                "lost", "old", "epoch", "gate", "withdraw-after-done")) {
            val f = RiskFixture()
            f.runtime.ready()
            val epoch = requireNotNull(f.epoch)
            val scope = FeedbackRejectionProducerScope(epoch, 4, 7)
            val track = if (unnamed) "unknown:1:7" else "person:3"
            val original = deliveryRiskOutput().copy(trackId = track,
                className = if (unnamed) UnknownObjectFeedbackPolicy.CLASS_NAME else "person",
                walkingObstacleCandidate = true, measuredSurfaceRangeM = 1f,
                userFacing = UserFacingDepth(null, MessageLevel.STOP, "멈추세요."))
            fun publish(measured: TrackedObjectDepth?, owner: FeedbackRejectionProducerScope?,
                sourceCurrent: (() -> Boolean)?) {
                f.unknownBatches = if (unnamed && measured != null) listOf(UnknownObjectFeedbackBatch(
                    measured.frameId, measured.timestampMs, requireNotNull(measured.sourceObservedAtElapsedRealtimeMs) * 1_000_000L,
                    f.runtime.now, epoch, listOf(measured))) else emptyList()
                val primary = if (unnamed) emptyList() else listOfNotNull(measured)
                f.coordinator.dispatchFeedback(deliveryFrame(primary), false, true, f.runtime.now,
                    TactileFrameFeedbackActuator {
                        f.controller.emitTactileFrameFeedback(it, owner, sourceCurrent, sourceCurrent)
                    }, f.unknownBatches)
            }
            var firstReceiptCurrent = true
            publish(original, scope) { firstReceiptCurrent }
            val warning = f.runtime.spoken.single()
            f.runtime.start(warning.id)
            firstReceiptCurrent = false
            f.runtime.advanceBy(810)
            val fresh = original.copy(frameId = original.frameId + 810_000_000L,
                timestampMs = original.timestampMs + 810L, measuredSurfaceRangeM = .7f,
                sourceObservedAtElapsedRealtimeMs = f.runtime.now, sourceValidUntilElapsedRealtimeMs = f.runtime.now + 700L)
            var secondReceiptCurrent = true
            val measured = when (case) {
                "lost" -> null
                "old" -> original
                "other-track" -> fresh.copy(trackId = if (unnamed) "unknown:1:8" else "person:4")
                "other-depth" -> fresh.copy(source = DepthSource.ARCORE_FULL_DEPTH)
                else -> fresh
            }
            val owner = if (case == "other-camera") scope.copy(arSessionGeneration = 8) else scope
            publish(measured, owner, if (case == "no-proof") null else ({ secondReceiptCurrent }))
            if (case == "epoch") f.epoch = WalkRuntimeEpoch("another-walk", 0)
            if (case == "gate") f.gate = false
            f.runtime.done(warning.id)
            val details = f.runtime.spoken.filter { it.message.contains("미터") }
            if (case != "continuous" && case != "withdraw-after-done") {
                assertTrue("$unnamed/$case", details.isEmpty())
                continue
            }
            assertEquals("A fresh measurement must supply the numeric distance after the original warning", 1, details.size)
            val detail = details.single()
            assertEquals("카메라 기준 약 0점7미터, 감지된 표면까지입니다.", detail.message)
            secondReceiptCurrent = false
            if (case == "continuous") {
                f.runtime.advanceBy(10)
                publish(fresh.copy(frameId = fresh.frameId + 10_000_000L, timestampMs = fresh.timestampMs + 10,
                    measuredSurfaceRangeM = .72f, sourceObservedAtElapsedRealtimeMs = f.runtime.now), scope) { true }
            }
            f.runtime.start(detail.id)
            assertEquals(case, case == "continuous", f.actor.isAppSpeechActive())
        }
    }

    @Test fun materiallyDifferentOrUnsupportedRangeRetiresThePreparedSentence() {
        assertFalse(distanceStillPlayingAfterRefresh { it.copy(measuredSurfaceRangeM = 1.41f) })
        assertFalse(distanceStillPlayingAfterRefresh { it.copy(measuredSurfaceRangeM = null) })
        assertFalse(distanceStillPlayingAfterRefresh { it.copy(trackId = "different-track") })
        assertFalse(distanceStillPlayingAfterRefresh { it.copy(sourceObservedAtElapsedRealtimeMs = 999L) })
        assertFalse(distanceStillPlayingAfterRefresh { it.copy(sourceValidUntilElapsedRealtimeMs = 1_005L) })
    }

    private fun distanceStillPlayingAfterRefresh(refresh: (TrackedObjectDepth) -> TrackedObjectDepth): Boolean {
        val f = RiskFixture()
        f.runtime.ready()
        val action = f.reserve(level = MessageLevel.STOP)
        val source = deliveryRiskOutput().copy(
            trackId = action.trackId, measuredSurfaceRangeM = 1.31f,
            userFacing = UserFacingDepth(null, MessageLevel.STOP, action.message),
        )
        val dispatch = f.dispatch(action).copy(distanceOutputsByDeliveryKey = mapOf(action.deliveryKey to source))
        f.controller.emitTactileFrameFeedback(dispatch)
        val warning = f.runtime.spoken.single()
        f.runtime.start(warning.id)
        f.runtime.done(warning.id)
        val detail = f.runtime.spoken.last()
        assertEquals("카메라 기준 약 1점3미터, 감지된 표면까지입니다.", detail.message)
        f.runtime.advanceBy(10L)
        val current = refresh(source.copy(frameId = source.frameId + 10_000_000L,
            timestampMs = source.timestampMs + 10L, sourceObservedAtElapsedRealtimeMs = f.runtime.now))
        val candidate = requireNotNull(current.toFeedbackCandidate())
        f.controller.emitTactileFrameFeedback(dispatch.copy(action = null, policyEvaluatedAtMs = f.runtime.now,
            activeFeedbackDeliveryKeys = setOf(candidate.deliveryKey),
            distanceOutputsByDeliveryKey = mapOf(candidate.deliveryKey to current)))
        f.runtime.start(detail.id)
        return f.actor.isAppSpeechActive()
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

    @Test fun completedUnnamedRiskCanSpeakOnceAfterAnEmptyOrStaleNamedFrameWithoutAnotherFrame() {
        for (stale in listOf(false, true)) {
            val f = RiskFixture()
            f.runtime.ready()
            val oldNamed = if (stale) listOf(deliveryRiskOutput().copy(
                userFacing = UserFacingDepth(null, MessageLevel.STOP, "이전 이름 있는 경고"))) else emptyList()
            val receipt = Any()
            f.currentReceipt = receipt
            f.controller.rememberSpeechReadyRiskInput(deliveryFrame(oldNamed), stale, false,
                { true }, { false }, sourceReceipt = receipt, nowElapsedRealtimeMs = { f.runtime.now })
            val batch = f.completedBatch()
            f.unknownBatches = listOf(batch)
            f.controller.reevaluateCompletedUnknownRisk(batch, f.generation, f.runtime.now) { true }
            assertSame(receipt, f.lastDispatchedReceipt)
            val speech = f.runtime.spoken.single()
            assertEquals("독립 물체 경고", speech.message)
            f.runtime.start(speech.id)
            f.runtime.done(speech.id)
            f.controller.reevaluateCompletedUnknownRisk(batch, f.generation, f.runtime.now) { true }
            assertEquals(1, f.runtime.spoken.count { it.message == "독립 물체 경고" })
        }
    }

    @Test fun secondaryCompletionRequiresLiveSourceReceiptBatchAndMetricAdmission() {
        for ((case, reason) in mapOf(
            "missing-receipt" to "NO_RISK_RECEIPT", "retired-receipt" to "RISK_RECEIPT_RETIRED",
            "foreign-batch" to "FASTSAM_BATCH_REPLACED_OR_INELIGIBLE", "expired" to "DEPTH_CAPTURE_EXPIRED",
            "walk" to "WALK_EPOCH_CHANGED", "generation" to "FEEDBACK_LIFECYCLE_CHANGED",
            "qualitative" to "QUALITATIVE_FRAME", "source" to "RISK_FRAME_OWNER_RETIRED",
            "gate" to "OUTPUT_GATE_BLOCKED")) {
            val f = RiskFixture(traceEnabled = true)
            f.runtime.ready()
            val receipt = Any()
            f.currentReceipt = if (case == "retired-receipt") Any() else receipt
            f.controller.rememberSpeechReadyRiskInput(deliveryFrame(emptyList()), false, case == "qualitative",
                { case != "source" }, { true }, sourceReceipt = receipt.takeUnless { case == "missing-receipt" },
                nowElapsedRealtimeMs = { f.runtime.now })
            val batch = f.completedBatch()
            f.unknownBatches = listOf(if (case == "foreign-batch") f.completedBatch() else batch)
            if (case == "walk") f.epoch = WalkRuntimeEpoch("other", 0)
            if (case == "expired") f.runtime.advanceBy(801)
            f.controller.reevaluateCompletedUnknownRisk(batch, f.generation + if (case == "generation") 1 else 0,
                f.runtime.now) { case != "gate" }
            assertEquals(case, 0, f.frameDispatches)
            assertTrue(case, f.runtime.spoken.isEmpty())
            val trace = f.warningTrace.single()
            assertTrue(trace, trace.contains("frame=${batch.sourceFrameId} stage=risk_evaluation reason=$reason "))
        }
    }

    @Test fun mountingOrCaptureRetirementBetweenSecondaryRequestAndSpeechStartCancelsTheClaim() {
        for (retireSource in listOf(false, true)) {
            val f = RiskFixture()
            f.runtime.ready()
            val receipt = Any()
            f.currentReceipt = receipt
            f.controller.rememberSpeechReadyRiskInput(deliveryFrame(emptyList()), false, false,
                { true }, { false }, sourceReceipt = receipt, nowElapsedRealtimeMs = { f.runtime.now })
            val batch = f.completedBatch()
            f.unknownBatches = listOf(batch)
            f.controller.reevaluateCompletedUnknownRisk(batch, f.generation, f.runtime.now) {
                f.mounted && f.unknownBatches.any { it === batch }
            }
            val request = f.runtime.spoken.single()
            if (retireSource) f.unknownBatches = emptyList() else f.mounted = false
            f.runtime.start(request.id)
            f.runtime.done(request.id)
            assertTrue(f.runtime.stops > 0)
            assertFalse(f.events.contains("risk_feedback_emitted"))
        }
    }

    @Test fun exactFastSamWarningSurvivesRenderReplacementBeforeSelectionAndNativeStart() {
        for (replaceWhileEvaluating in listOf(false, true)) {
            val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true))
            f.runtime.ready()
            f.runtime.acceptsVibration = true
            val batch = f.exactFastSamBatch()
            f.unknownBatches = listOf(batch)
            val scope = FeedbackRejectionProducerScope(batch.sourceEpoch, 4, 7, 9)
            fun publishRenderFrame() {
                val receipt = Any()
                f.currentReceipt = receipt
                f.controller.rememberSpeechReadyRiskInput(deliveryFrame(emptyList()), false, false,
                    { f.currentReceipt === receipt }, { true }, sourceReceipt = receipt)
            }
            if (replaceWhileEvaluating) publishRenderFrame()
            var replace = replaceWhileEvaluating
            f.controller.reevaluateIndependentMeasuredRisk(batch, f.generation, f.runtime.now, scope) {
                if (replace) {
                    replace = false
                    publishRenderFrame()
                }
                true
            }
            assertTrue(f.runtime.spoken.isEmpty())
            if (!replaceWhileEvaluating) publishRenderFrame()
            f.runtime.onFocusRequest = { publishRenderFrame() }
            f.riskReevaluations.removeFirst().run()
            val speech = f.runtime.spoken.single()
            assertEquals(PROXIMITY_WARNING_MESSAGE, speech.message)
            assertEquals(1, f.runtime.vibrationCalls)
            publishRenderFrame()
            f.runtime.start(speech.id)
            f.runtime.done(speech.id)
            assertTrue(f.events.contains("risk_feedback_emitted"))
            assertTrue(f.riskReevaluations.isEmpty())
        }
    }

    @Test fun temporarilyBlockedFastSamVibrationRetriesOnceAfterValidatedSpeechStart() {
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true), traceEnabled = true)
        f.runtime.ready()
        f.runtime.acceptsVibration = true
        val batch = f.exactFastSamBatch()
        f.unknownBatches = listOf(batch)
        val scope = FeedbackRejectionProducerScope(batch.sourceEpoch, 4, 7, 9)
        val receipt = Any()
        f.currentReceipt = receipt
        f.controller.rememberSpeechReadyRiskInput(deliveryFrame(emptyList()), false, false,
            { f.currentReceipt === receipt }, { true }, sourceReceipt = receipt)
        f.runtime.onSpeak = { f.measuredScopeCurrent = false }
        f.controller.reevaluateIndependentMeasuredRisk(batch, f.generation, f.runtime.now, scope) { true }
        assertEquals(1, f.runtime.spoken.size)
        val speech = f.runtime.spoken.single()
        assertEquals(PROXIMITY_WARNING_MESSAGE, speech.message)
        assertEquals(0, f.runtime.vibrationCalls)
        assertTrue(f.warningTrace.toString(),
            f.warningTrace.any { "stage=haptic reason=SOURCE_INVALID_AT_VIBRATION" in it })

        f.measuredScopeCurrent = true
        f.runtime.start(speech.id)
        f.runtime.start(speech.id)
        f.runtime.done(speech.id)
        assertEquals(1, f.runtime.vibrationCalls)
        assertTrue(f.warningTrace.any { "stage=haptic_at_validated_start reason=obstacle_vibration_requested" in it })
        assertTrue(f.events.contains("risk_feedback_emitted"))
    }

    @Test fun renderReplacementRetryCannotReviveExpiredWithdrawnOrUnsafeFastSamCapture() {
        for (invalidate in listOf("deadline", "withdrawn", "device")) {
            val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true))
            f.runtime.ready()
            f.runtime.acceptsVibration = true
            val batch = f.exactFastSamBatch()
            f.unknownBatches = listOf(batch)
            val scope = FeedbackRejectionProducerScope(batch.sourceEpoch, 4, 7, 9)
            var captureAllowed = true
            f.controller.reevaluateIndependentMeasuredRisk(batch, f.generation, f.runtime.now, scope) { captureAllowed }
            val receipt = Any()
            f.currentReceipt = receipt
            f.controller.rememberSpeechReadyRiskInput(deliveryFrame(emptyList()), false, false,
                { f.currentReceipt === receipt }, { true }, sourceReceipt = receipt)
            when (invalidate) {
                "deadline" -> f.runtime.now = batch.validUntilElapsedRealtimeMs + 1
                "withdrawn" -> f.unknownBatches = emptyList()
                "device" -> captureAllowed = false
            }
            f.riskReevaluations.removeFirst().run()
            assertTrue(invalidate, f.runtime.spoken.isEmpty())
            assertEquals(invalidate, 0, f.runtime.vibrationCalls)
        }
    }

    private fun RiskFixture.exactFastSamBatch(): UnknownObjectFeedbackBatch {
        val sample = deliveryRiskOutput().copy(
            trackId = "unknown:1:exact:7", className = UnknownObjectFeedbackPolicy.CLASS_NAME,
            walkingObstacleCandidate = true, depthReprojected = false,
            sourceObservedAtElapsedRealtimeMs = runtime.now)
        return requireNotNull(UnknownObjectFeedbackBatch.exactProximity(sample.frameId, sample.timestampMs,
            runtime.now * 1_000_000L, runtime.now, requireNotNull(epoch), listOf(sample)))
    }

    @Test fun retainedSubsetCanStartOnlyTheStillPresentWarningFromTheOriginalMeasurement() {
        for (restrictBeforeRequest in listOf(false, true)) {
            val f = RiskFixture()
            f.runtime.ready()
            val receipt = Any()
            f.currentReceipt = receipt
            f.controller.rememberSpeechReadyRiskInput(deliveryFrame(emptyList()), false, false,
                { true }, { false }, sourceReceipt = receipt, nowElapsedRealtimeMs = { f.runtime.now })
            val original = f.completedBatch()
            val a = original.outputs.single()
            val b = a.copy(trackId = "unknown:1:8", userFacing = UserFacingDepth(null, MessageLevel.STOP, "두 번째 경고"))
            val both = UnknownObjectFeedbackBatch(original.sourceFrameId, original.sourceTimestampMs,
                original.sourceCapturedAtElapsedRealtimeNs, original.completedAtElapsedRealtimeMs,
                original.sourceEpoch, listOf(a, b))
            val remaining = UnknownObjectFeedbackPolicy.mergeRetainedRegions(listOf(both), null,
                setOf(a.trackId), both.sourceEpoch, f.runtime.now).single()
            f.unknownBatches = listOf(if (restrictBeforeRequest) remaining else both)
            f.controller.reevaluateCompletedUnknownRisk(both, f.generation, f.runtime.now) { true }
            val request = f.runtime.spoken.single()
            assertEquals(if (restrictBeforeRequest) a.userFacing.message else b.userFacing.message, request.message)
            // An independent capture with identical B values cannot authorize the old B's native START.
            f.unknownBatches = listOf(remaining, UnknownObjectFeedbackBatch(both.sourceFrameId, both.sourceTimestampMs,
                both.sourceCapturedAtElapsedRealtimeNs, both.completedAtElapsedRealtimeMs, both.sourceEpoch, listOf(b)))
            f.runtime.start(request.id)
            f.runtime.done(request.id)
            assertEquals(restrictBeforeRequest, f.events.contains("risk_feedback_emitted"))
            assertEquals(!restrictBeforeRequest, f.runtime.stops > 0)
        }
    }
}

internal class RiskFixture(
    val policy: WalkSafeFeedbackPolicy = WalkSafeFeedbackPolicy(),
    traceEnabled: Boolean = false,
    publishMeasuredWarningTarget: ((SelectedMeasuredWarning, Long) -> Unit)? = null,
) {
    private val hasWarningTrace = traceEnabled || publishMeasuredWarningTarget != null
    val warningTrace = mutableListOf<String>()
    val runtime=DeliveryNativeRuntime();val lock=Any();val mountingLock=Any()
    var generation=7;var foreground=true;var epoch:WalkRuntimeEpoch?=WalkRuntimeEpoch("risk-walk",0)
    var gate=true;var mounted=true;var recognizing=false;var clockReads=0;var frameDispatches=0
    var currentReceipt:Any?=null;var lastDispatchedReceipt:Any?=null
    var measuredScopeCurrent = true
    var measuredDisplayScopeCurrent = true
    var screenCenterAllowed = true
    var onMainThread = true
    var deferUiPosts = false
    val uiPosts = ArrayDeque<() -> Unit>()
    val riskReevaluations = ArrayDeque<Runnable>()
    var safetyDecision: (Long) -> WalkRuntimeSafetyDecision = {
        WalkRuntimeSafetyDecision(WalkRuntimeSafetyDisposition.ALLOW_SAFETY_OUTPUT, epoch)
    }
    var unknownBatches = emptyList<UnknownObjectFeedbackBatch>()
    val events=mutableListOf<String>();val timers=linkedMapOf<Runnable,Long>()
    val actor=AndroidFeedbackActuator(runtime=runtime,hapticAllowed={true})
    var currentActor:AndroidFeedbackActuator?=actor
    val coordinator: AndroidTactileFrameCoordinator = createProductionAndroidTactileFrameCoordinator(policy,TactileFrameFeedbackActuator { deliverDispatch(it) })
    init {
        coordinator.measuredWarningDisplayRequested = { publishMeasuredWarningTarget != null }
        coordinator.warningSelectionTraceEnabled = hasWarningTrace
    }
    val controller: RiskFeedbackDeliveryController<Any> = RiskFeedbackDeliveryController<Any>(policy,lock,mountingLock,
        admission=port { n,a -> when(n){
            "generation"->generation;"lifecycleCurrent"->foreground&&a[0]==generation
            "runtimeEpochOrNull"->epoch;"runtimeEpochCurrent"->a[0]==epoch
            "evaluateSafety"->safetyDecision(a[0] as Long)
            "qualitativeAllowsWork","deviceGateAllowsAlerts"->gate
            "measuredCaptureScopeCurrent"->measuredScopeCurrent && (a[0] as FeedbackRejectionProducerScope).epoch == epoch
            "measuredWarningDisplayScopeCurrent"->measuredDisplayScopeCurrent && (a[0] as FeedbackRejectionProducerScope).epoch == epoch
            "screenCenterAllows"->screenCenterAllowed
            "freshUnknownFeedbackBatches"->unknownBatches;"unknownFeedbackTrackIsCurrent"->true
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
            "nowMs"->{clockReads++;runtime.now};"isMainThread"->onMainThread;"hasTerminalView"->true
            "postRiskReevaluation"->{riskReevaluations.addLast(a[0] as Runnable);null}
            "removeRiskReevaluation"->{riskReevaluations.remove(a[0] as Runnable);null}
            "runOnUiThread"->{
                @Suppress("UNCHECKED_CAST") val action = a[0] as () -> Unit
                if (deferUiPosts) uiPosts.addLast(action) else action()
                null
            }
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
        }, publishMeasuredWarningTarget = publishMeasuredWarningTarget,
        warningTrace = if (hasWarningTrace) ({ warningTrace += it }) else null)
    fun completedBatch(): UnknownObjectFeedbackBatch {
        val measured = deliveryRiskOutput().copy(trackId = "unknown:1:7", className = UnknownObjectFeedbackPolicy.CLASS_NAME,
            walkingObstacleCandidate = true, userFacing = UserFacingDepth(null, MessageLevel.CAUTION, "독립 물체 경고"))
        return UnknownObjectFeedbackBatch(measured.frameId, measured.timestampMs, runtime.now * 1_000_000L,
            runtime.now, requireNotNull(epoch), listOf(measured))
    }
    fun reserve(track:String="risk",level:MessageLevel=MessageLevel.CAUTION,ttc:Long?=null,distance:Float=1f):FeedbackAction = requireNotNull(policy.evaluate(
        FeedbackCandidate(track,"위험 $track",level,DepthSource.ARCORE_RAW_DEPTH,.99f,runtime.now,10,1000,false,
            validUntilMs=runtime.now+700,timeToCollisionMs=ttc,riskDistanceM=distance,observedAtElapsedRealtimeMs=runtime.now,observationMaxAgeMs=700),true,runtime.now))
    fun dispatch(action:FeedbackAction)=TactileFrameFeedbackDispatch(setOf(action.trackId),setOf(action.deliveryKey),true,action,runtime.now)
    fun deliver(track:String="risk",level:MessageLevel=MessageLevel.CAUTION):FeedbackAction=reserve(track,level).also{controller.emitTactileFrameFeedback(dispatch(it))}
    private fun deliverDispatch(dispatch:TactileFrameFeedbackDispatch): Unit =controller.emitTactileFrameFeedback(dispatch)
}

package kr.co.hanium.dreamup.walksafe.feedback.delivery

import android.speech.tts.TextToSpeech
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackBatch
import kr.co.hanium.dreamup.walksafe.depth.UnknownObjectFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.depth.UserFacingDepth
import kr.co.hanium.dreamup.walksafe.device.ApprovedWalkRuntimeSafetyThresholdProfile
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyCoordinator
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDecision
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyDisposition
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyObservation
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyStopCause
import kr.co.hanium.dreamup.walksafe.feedback.*
import kr.co.hanium.dreamup.walksafe.navigation.TactileFrameFeedbackActuator
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningBox
import kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningHold
import org.junit.Assert.*
import org.junit.Test

class SupplementalObstacleWarningDeliveryTest {
    @Test fun exactMeasuredWarningStartsWithAnAbsentOrPendingSharedSafetyProfile() {
        val configured = ApprovedWalkRuntimeSafetyThresholdProfile("delivery-test", 2_000, 800)
        for ((profile, disposition) in listOf(
            null to WalkRuntimeSafetyDisposition.NOT_CONFIGURED,
            configured to WalkRuntimeSafetyDisposition.AWAITING_EVIDENCE,
        )) {
            val f = fixture()
            val starts = mutableListOf<Long>()
            f.onSupplementalStart(starts)
            val safety = WalkRuntimeSafetyCoordinator(profile, onSafeStop = { error("unexpected stop: $it") })
            try {
                assertEquals(disposition, safety.beginEpoch(requireNotNull(f.epoch)).disposition)
                f.safetyDecision = safety::evaluate
                val action = requireNotNull(f.publish(f.measurement()))
                val warning = f.runtime.spoken.single()
                assertEquals(PROXIMITY_WARNING_MESSAGE, warning.message)
                f.runtime.start(warning.id)
                assertEquals(listOf(f.runtime.now), starts)
                assertTrue(f.policy.hasClaimedFeedbackDelivery(action))
                f.runtime.done(warning.id)
                assertFalse(f.policy.obstacleSpeechAllowed(f.runtime.now))
            } finally {
                safety.close()
            }
        }
    }

    @Test fun queuedMeasuredWarningDoesNotStartAfterSafetyStopInvalidTimeOrWrongEpoch() {
        val otherEpoch = WalkRuntimeEpoch("other-walk", 2L)
        for (decision in listOf(
            WalkRuntimeSafetyDecision(WalkRuntimeSafetyDisposition.SAFE_STOP_LATCHED, null),
            WalkRuntimeSafetyDecision(WalkRuntimeSafetyDisposition.AWAITING_EVIDENCE, null,
                setOf(WalkRuntimeSafetyStopCause.INVALID_TIME)),
            WalkRuntimeSafetyDecision(WalkRuntimeSafetyDisposition.NOT_CONFIGURED, otherEpoch),
        )) {
            val f = fixture()
            val starts = mutableListOf<Long>()
            f.onSupplementalStart(starts)
            val action = requireNotNull(f.publish(f.measurement()))
            val warning = f.runtime.spoken.single()
            f.safetyDecision = { decision.copy(epoch = decision.epoch ?: f.epoch) }
            f.runtime.start(warning.id)
            assertTrue(starts.isEmpty())
            assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
        }
    }

    @Test fun structuredStopStillRequiresTheSharedSafetyProfile() {
        val f = fixture()
        f.safetyDecision = { WalkRuntimeSafetyDecision(WalkRuntimeSafetyDisposition.NOT_CONFIGURED, f.epoch) }
        val action = requireNotNull(f.publish(f.structured(MessageLevel.STOP)))
        assertEquals(MessageLevel.STOP, action.level)
        assertTrue(f.runtime.spoken.isEmpty())
        assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
    }

    @Test fun acceptedSpeechKeepsCompanionVibrationWhenRendererAdvancesDuringNativeSubmission() {
        val f = fixture()
        f.runtime.acceptsVibration = true
        var receiptCurrent = true
        f.runtime.onSpeak = { receiptCurrent = false }
        val starts = mutableListOf<Long>()
        f.onSupplementalStart(starts)
        f.publish(f.measurement(), current = { receiptCurrent })
        f.runtime.start(f.runtime.spoken.single().id)
        assertEquals(listOf(f.runtime.now), starts)
        assertEquals(1, f.runtime.vibrationCalls)
    }

    @Test fun renderReceiptAdvanceDuringAudioFocusDoesNotDropMeasuredSpeechAndVibration() {
        val f = fixture()
        f.runtime.acceptsVibration = true
        val starts = mutableListOf<Long>()
        f.onSupplementalStart(starts)
        var receiptCurrent = true
        f.runtime.onFocusRequest = { receiptCurrent = false }

        f.publish(f.measurement(), current = { receiptCurrent })

        val speech = f.runtime.spoken.single()
        assertEquals(PROXIMITY_WARNING_MESSAGE, speech.message)
        assertEquals(1, f.runtime.vibrationCalls)
        f.runtime.start(speech.id)
        assertEquals(listOf(f.runtime.now), starts)
    }

    @Test fun newQueuedFrameCanWithdrawMeasuredWarningDuringAudioFocus() {
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true)) { _, _ -> }
        f.runtime.ready()
        f.runtime.acceptsVibration = true
        val scope = FeedbackRejectionProducerScope(requireNotNull(f.epoch), 4, 7, geometryVersion = 9L)
        var originalReceiptCurrent = true
        f.runtime.onFocusRequest = {
            originalReceiptCurrent = false
            val receipt = Any()
            f.currentReceipt = receipt
            val current = { f.currentReceipt === receipt }
            val frame = deliveryFrame(emptyList())
            f.controller.rememberSpeechReadyRiskInput(frame, false, false, current, { true },
                sourceReceipt = receipt, nowElapsedRealtimeMs = { f.runtime.now })
            f.onMainThread = false
            try {
                f.coordinator.dispatchFeedback(frame, false, true, f.runtime.now, TactileFrameFeedbackActuator {
                    f.controller.emitConsumedTactileFrameFeedback(it, scope, current, current)
                })
            } finally {
                f.onMainThread = true
            }
        }

        f.publish(f.measurement(), current = { originalReceiptCurrent })

        assertTrue(f.runtime.spoken.isEmpty())
        assertEquals(0, f.runtime.vibrationCalls)
        assertTrue(f.warningTrace.any { "stage=delivery_gate reason=QUEUED_MEASUREMENT_WITHDRAWN" in it })
    }

    @Test fun nativeSubmissionDoesNotAuthorizeVibrationFromRetiredOrExpiredCapture() {
        for (invalidate in listOf<RiskFixture.() -> Unit>(
            { measuredScopeCurrent = false },
            { runtime.now += DEMO_MEASURED_WARNING_MAX_AGE_MS + 1 },
        )) {
            val f = fixture()
            f.runtime.acceptsVibration = true
            f.runtime.onSpeak = { invalidate(f) }
            f.publish(f.measurement())
            assertEquals(0, f.runtime.vibrationCalls)
        }
    }

    @Test fun invalidSpeechStartCannotReplayACompanionVibration() {
        val f = fixture()
        f.runtime.acceptsVibration = true
        f.runtime.onSpeak = { f.measuredScopeCurrent = false }
        assertNotNull(f.publish(f.measurement()))
        assertEquals(0, f.runtime.vibrationCalls)
        f.runtime.start(f.runtime.spoken.single().id)
        assertEquals(0, f.runtime.vibrationCalls)
    }

    @Test fun defaultSafetyOwnerAllowsBothMeasuredBoxesEvenWhenSpeechIsBlocked() {
        val targets = mutableListOf<SelectedMeasuredWarning>()
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true)) { target, _ -> targets += target }
        f.runtime.ready()
        val epoch = requireNotNull(f.epoch)
        val safety = WalkRuntimeSafetyCoordinator(onSafeStop = {})
        safety.beginEpoch(epoch)
        f.safetyDecision = safety::evaluate
        f.gate = false
        f.measuredScopeCurrent = false
        val scope = FeedbackRejectionProducerScope(epoch, 4, 7, geometryVersion = 9L)
        val yolo = f.measurement()
        val sam = yolo.copy(className = UnknownObjectFeedbackPolicy.CLASS_NAME, trackId = "unknown:1:7")
        val batch = requireNotNull(UnknownObjectFeedbackBatch.exactProximity(sam.frameId, sam.timestampMs,
            f.runtime.now * 1_000_000L, f.runtime.now, epoch, listOf(sam)))
        fun dispatch(named: TrackedObjectDepth = yolo, independent: List<UnknownObjectFeedbackBatch> = listOf(batch)) =
            f.coordinator.dispatchFeedback(deliveryFrame(listOf(named)), false, false, f.runtime.now,
                TactileFrameFeedbackActuator { f.controller.emitTactileFrameFeedback(it, scope, { true }, { true }) },
                independent)

        assertNull(dispatch().action)
        assertEquals(setOf(SelectedMeasuredWarning.Model.YOLO, SelectedMeasuredWarning.Model.FASTSAM),
            targets.map { it.model }.toSet())
        assertTrue(f.runtime.spoken.isEmpty())

        targets.clear()
        f.measuredDisplayScopeCurrent = false
        dispatch()
        assertTrue(targets.isEmpty())
        f.measuredDisplayScopeCurrent = true
        dispatch(yolo.copy(depthReprojected = true), emptyList())
        assertTrue(targets.isEmpty())
        safety.observe(WalkRuntimeSafetyObservation(epoch, f.runtime.now, thermalCritical = true))
        dispatch()
        assertTrue(targets.isEmpty())
    }

    @Test fun warningBoxAdmissionSurvivesAQueuedEmptyCameraFrameAndHoldsForOneSecond() {
        val hold = RecognitionWarningHold()
        var scene = 1
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true)) { target, now ->
            val admittedScene = scene
            assertTrue(hold.admit(RecognitionWarningBox(target.bboxNorm, target.model, target.trackId,
                target.observedAtMs), now) { scene == admittedScene })
        }
        f.runtime.ready()
        f.onMainThread = false
        f.deferUiPosts = true
        val scope = FeedbackRejectionProducerScope(requireNotNull(f.epoch), 4, 7, geometryVersion = 9L)
        fun offer(output: TrackedObjectDepth?) {
            val receipt = Any()
            val panel = scene
            f.currentReceipt = receipt
            val current = { f.currentReceipt === receipt }
            val frame = deliveryFrame(listOfNotNull(output))
            f.controller.rememberSpeechReadyRiskInput(frame, false, false, current, { false },
                sourceReceipt = receipt, nowElapsedRealtimeMs = { f.runtime.now })
            f.coordinator.dispatchFeedback(frame, false, false, f.runtime.now, TactileFrameFeedbackActuator {
                f.controller.emitConsumedTactileFrameFeedback(it, scope, current, current) { panel == scene }
            })
        }

        val warning = f.measurement()
        offer(warning)
        f.runtime.advanceBy(33L)
        offer(null) // The receipt advances before either warning publication or speech queue runs.
        f.onMainThread = true
        f.deferUiPosts = false
        f.uiPosts.removeFirst().invoke()
        f.riskReevaluations.removeFirst().run()
        val painted = mutableListOf<String>()
        fun paint() = hold.paint(f.runtime.now) { painted.add(it.trackId) }
        assertEquals(1_000L, paint())
        f.runtime.advanceBy(999L)
        assertEquals(1L, paint())
        f.runtime.advanceBy(1L)
        assertNull(paint())
        assertEquals(listOf(warning.trackId, warning.trackId), painted)
        assertTrue(f.runtime.spoken.isEmpty())

        f.onMainThread = false
        f.deferUiPosts = true
        offer(f.measurement())
        scene++ // Closing/reopening the panel invalidates the already queued admission.
        f.uiPosts.removeFirst().invoke()
        assertNull(paint())
        assertEquals(2, painted.size)
    }

    @Test fun checkedMeasurementNeedsFiniteConfidenceAndIndependentSameCaptureDepthButNotAStableTrack() {
        val f = fixture()
        val input = f.measurement()
        val measured = input.copy(confidence = input.confidence.copy(sourceQuality = .20f))
        assertEquals(0.20f, measured.confidence.finalScore, 0f)
        assertEquals(MeasuredProximityRejection.DEPTH_UNRELIABLE,
            measured.measuredProximityRejection(f.runtime.now, generalWarning = false))
        val urgent = input.copy(confidence = input.confidence.copy(sourceQuality = .30f))
        assertNull(urgent.measuredProximityRejection(f.runtime.now, generalWarning = false))
        for (rejected in listOf(
            measured.copy(validSampleCount = 0),
            measured.copy(confidence = measured.confidence.copy(sourceQuality = .199f)),
            measured.copy(confidence = measured.confidence.copy(sampleQuality = Float.NaN)),
            measured.copy(depthAvailability = kr.co.hanium.dreamup.walksafe.depth.DepthAvailability.PREDICTED),
            measured.copy(namedDisplayDepthContested = true),
            measured.copy(depthObservedAtMs = measured.timestampMs - 1L),
            measured.copy(depthReprojected = true),
            measured.copy(depthReprojected = null),
            measured.copy(riskDistanceM = null),
            measured.copy(riskDistanceM = Float.NaN),
            measured.copy(riskDistanceM = Float.POSITIVE_INFINITY),
            measured.copy(riskDistanceM = 2.501f),
            measured.copy(sourceObservedAtElapsedRealtimeMs = null),
        )) {
            assertNull(f.publish(rejected))
        }
        f.runtime.advanceBy(DEMO_MEASURED_WARNING_MAX_AGE_MS)
        val action = requireNotNull(f.publish(measured))
        assertEquals(f.runtime.now, action.validUntilMs)
        val native = f.runtime.spoken.single()
        assertEquals(PROXIMITY_WARNING_MESSAGE, native.message)
        f.runtime.start(native.id)
        f.runtime.done(native.id)
        assertEquals(listOf(PROXIMITY_WARNING_MESSAGE), f.runtime.spoken.map { it.message })
        f.runtime.advanceBy(1L)
        assertNull(f.publish(measured))
    }

    @Test fun supersededFrameKeepsAnAcceptedWarningAndCooldownUsesItsActualNativeStart() {
        val f = fixture()
        val starts = mutableListOf<Long>()
        f.onSupplementalStart(starts)
        var originalReceiptCurrent = true
        val action = requireNotNull(f.publish(f.measurement(), current = { originalReceiptCurrent }))
        val original = f.runtime.spoken.single()
        assertTrue(f.policy.obstacleSpeechAllowed(f.runtime.now))
        f.runtime.advanceBy(420L)
        originalReceiptCurrent = false
        f.publish(null)
        assertNull(f.publish(f.measurement()))
        assertEquals(listOf(original), f.runtime.spoken)
        val startedAt = f.runtime.now
        f.runtime.start(original.id)
        f.runtime.start(original.id)
        f.runtime.advanceBy(160L) // DONE must not move the START-based deadline.
        f.runtime.done(original.id)
        assertEquals(listOf(startedAt), starts)
        assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
        assertEquals(1, f.events.count { it == "risk_feedback_emitted" })

        f.runtime.advanceBy(2_839L)
        assertNull(f.publish(f.measurement()))
        assertEquals(1, f.runtime.spoken.size)
        f.runtime.advanceBy(1L)
        assertNotNull(f.publish(f.measurement()))
        val next = f.runtime.spoken.last()
        f.runtime.start(next.id)
        f.runtime.done(next.id)
        assertEquals(listOf(startedAt, startedAt + 3_000L), starts)
        assertNull(f.publish(f.measurement()))
    }

    @Test fun savedCaptureCannotBypassSafetyStopRebindEpochOrLiveFrameGateAtStart() {
        val revocations: List<RiskFixture.(FeedbackAction) -> Unit> = listOf(
            { _ -> safetyDecision = { WalkRuntimeSafetyDecision(WalkRuntimeSafetyDisposition.SAFE_STOP_LATCHED, epoch) } },
            { _ -> measuredScopeCurrent = false },
            { _ -> screenCenterAllowed = false },
            { _ -> epoch = WalkRuntimeEpoch("retired-walk", 0) },
            { _ -> gate = false },
            { _ -> publish(null, frameGate = false) },
            { _ -> currentActor = null },
            { action -> runtime.advanceBy(action.validUntilMs - runtime.now + 1L) },
        )
        for (revoke in revocations) {
            val f = fixture()
            val starts = mutableListOf<Long>()
            f.onSupplementalStart(starts)
            val action = requireNotNull(f.publish(f.measurement()))
            val native = f.runtime.spoken.single()
            f.revoke(action)
            f.runtime.start(native.id)
            f.runtime.done(native.id)
            assertTrue(starts.isEmpty())
            assertFalse(f.policy.hasClaimedFeedbackDelivery(action))
            assertFalse(f.events.contains("risk_feedback_emitted"))
        }
    }

    @Test fun checkedStructuredObstacleUsesTheSameStartCooldownAndCannotReplaceAnOrdinaryWarning() {
        val f = fixture()
        val starts = mutableListOf<Long>()
        f.onSupplementalStart(starts)
        val original = f.structured(MessageLevel.WARNING)
        val issued = requireNotNull(f.publish(original))
        val first = f.runtime.spoken.single()
        f.runtime.advanceBy(100L)
        assertNull(f.publish(f.structured(MessageLevel.WARNING).copy(riskDistanceM = .5f)))
        assertTrue(f.policy.hasClaimedFeedbackDelivery(issued))
        f.runtime.start(first.id)
        f.runtime.done(first.id)
        val startedAt = f.runtime.now
        assertEquals(listOf(startedAt), starts)
        f.runtime.advanceBy(2_999L)
        assertNull(f.publish(f.measurement()))
        assertNull(f.publish(f.structured(MessageLevel.CAUTION)))
        f.runtime.advanceBy(1L)
        assertNotNull(f.publish(f.structured(MessageLevel.CAUTION)))
        val next = f.runtime.spoken.last()
        f.runtime.start(next.id)
        f.runtime.done(next.id)
        assertEquals(listOf(startedAt, startedAt + 3_000L), starts)
    }

    @Test fun structuredWarningCanFinishWithFreshSurfaceDistance() {
        val f = fixture()
        val starts = mutableListOf<Long>()
        f.onSupplementalStart(starts)
        val measured = f.structured(MessageLevel.WARNING).copy(measuredSurfaceRangeM = 1.2f)
        assertNotNull(f.publish(measured))
        val warning = f.runtime.spoken.single()
        f.runtime.start(warning.id)
        f.runtime.done(warning.id)
        assertEquals(listOf(warning.message, "카메라 기준 약 1점2미터, 감지된 표면까지입니다."),
            f.runtime.spoken.map { it.message })
        assertEquals(listOf(f.runtime.now), starts)
        assertFalse(f.policy.obstacleSpeechAllowed(f.runtime.now))
    }

    @Test fun rawClassAndMissingMetricEvidenceCannotReachEitherObstacleSpeechRoute() {
        val f = fixture()
        for (classId in listOf(0, 1, 2, 3, 11, 12)) {
            assertNull(f.publish(f.measurement().copy(rawYoloClassId = classId)))
            val structured = f.structured(MessageLevel.WARNING).copy(rawYoloClassId = classId)
            assertNull(structured.proximityFeedbackOutput(f.runtime.now))
            assertNull(f.publish(structured))
        }
        val structured = f.structured(MessageLevel.WARNING)
        assertNull(f.publish(structured.copy(riskDistanceM = null)))
        assertNull(f.publish(structured.copy(riskDistanceM = 2.501f)))
        assertNull(f.publish(structured.copy(source = kr.co.hanium.dreamup.walksafe.depth.DepthSource.MONOCULAR_METRIC_DEPTH)))
        assertNull(f.publish(structured.copy(depthReprojected = true)))
        assertNull(f.publish(deliveryRiskOutput(qualitativeMode = true)))
        assertTrue(f.runtime.spoken.isEmpty())
    }

    @Test fun referenceCuesKeepTheirExistingSpeechAdmission() {
        for ((name, id) in listOf("linear_tactile_paving" to 0, "crosswalk" to 11, "traffic_light" to 12)) {
            val f = fixture()
            val reference = f.structured(MessageLevel.CAUTION).copy(
                className = name, rawYoloClassId = id, depthReprojected = null, riskDistanceM = 4f)
            f.policy.noteObstacleSpeechStarted(f.runtime.now)
            assertNotNull(f.publish(reference))
            assertEquals(reference.userFacing.message, f.runtime.spoken.single().message)
        }
    }

    @Test fun structuredStopStillOwnsImmediateRiskAdmissionDuringGenericCooldown() {
        val f = fixture()
        val starts = mutableListOf<Long>()
        f.onSupplementalStart(starts)
        val measured = requireNotNull(f.publish(f.measurement()))
        f.runtime.start(f.runtime.spoken.single().id)
        assertFalse(f.policy.obstacleSpeechAllowed(f.runtime.now))
        val stop = requireNotNull(f.publish(f.structured(MessageLevel.STOP)))
        assertFalse(f.policy.hasClaimedFeedbackDelivery(measured))
        val nativeStop = f.runtime.spoken.last()
        assertEquals(stop.message, nativeStop.message)
        f.runtime.start(nativeStop.id)
        f.runtime.done(nativeStop.id)
        assertEquals(1, starts.size)
        assertTrue(f.events.contains("risk_feedback_emitted"))
    }

    @Test fun independentWarningRequiresItsOriginalBatchBeforeSubmission() {
        val f = fixture()
        val measured = f.measurement().copy(
            className = UnknownObjectFeedbackPolicy.CLASS_NAME,
            trackId = "unknown:1:7",
        )
        assertNull(measured.rawYoloClassId)
        fun batch() = requireNotNull(UnknownObjectFeedbackBatch.exactProximity(measured.frameId,
            measured.timestampMs, f.runtime.now * 1_000_000L, f.runtime.now, requireNotNull(f.epoch), listOf(measured)))
        val original = batch()
        val unownedReplay = batch()
        val scope = FeedbackRejectionProducerScope(requireNotNull(f.epoch), 4, 7, geometryVersion = 9L)
        var receiptCurrent = true
        fun dispatchOriginal() = f.coordinator.dispatchFeedback(deliveryFrame(emptyList()), false, true, f.runtime.now,
            TactileFrameFeedbackActuator { f.controller.emitTactileFrameFeedback(it, scope, { receiptCurrent }, { receiptCurrent }) },
            independentFreshOutputs = listOf(original))

        f.unknownBatches = listOf(unownedReplay)
        assertNotNull(dispatchOriginal().action)
        assertTrue(f.runtime.spoken.isEmpty())
        f.unknownBatches = listOf(original)
        assertNotNull(dispatchOriginal().action)
        val native = f.runtime.spoken.single()
        f.unknownBatches = emptyList()
        receiptCurrent = false
        f.runtime.start(native.id)
        f.runtime.done(native.id)
        assertTrue(f.events.contains("risk_feedback_emitted"))
    }

    @Test fun projectionDoesNotDowngradeTrustedStructuredRisk() {
        val f = fixture()
        val output = f.structured(MessageLevel.WARNING)
        for (level in listOf(MessageLevel.CAUTION, MessageLevel.WARNING, MessageLevel.STOP)) {
            val structured = output.copy(userFacing = UserFacingDepth(null, level, "structured $level"))
            assertSame(structured, structured.proximityFeedbackOutput(f.runtime.now))
        }
    }

    @Test fun overlappingMeasuredTargetsPublishIndependentlyOfNativeSpeechAndCooldown() {
        val targets = mutableListOf<SelectedMeasuredWarning>()
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true)) { target, _ -> targets += target }
        val starts = mutableListOf<Long>()
        f.runtime.acceptsVibration = true
        f.onSupplementalStart(starts)
        f.runtime.ready()
        val epoch = requireNotNull(f.epoch)
        val scope = FeedbackRejectionProducerScope(epoch, 4, 7, geometryVersion = 9L)
        val sam = f.measurement().copy(className = UnknownObjectFeedbackPolicy.CLASS_NAME, trackId = "unknown:1:7")
        val batch = requireNotNull(UnknownObjectFeedbackBatch.exactProximity(sam.frameId, sam.timestampMs,
            f.runtime.now * 1_000_000L, f.runtime.now, epoch, listOf(sam)))
        f.unknownBatches = listOf(batch)
        fun dispatch(yolo: TrackedObjectDepth?, current: Boolean = true) = f.coordinator.dispatchFeedback(
            deliveryFrame(listOfNotNull(yolo)), false, true, f.runtime.now,
            TactileFrameFeedbackActuator { f.controller.emitTactileFrameFeedback(it, scope, { current }, { true }) },
            f.unknownBatches)

        dispatch(null)
        assertTrue(f.warningTrace.any { "model=FastSAM" in it && "track=${sam.trackId} stage=haptic reason=obstacle_vibration_requested" in it })
        assertEquals(listOf(SelectedMeasuredWarning.Model.FASTSAM), targets.map { it.model })
        val speech = f.runtime.spoken.single()
        f.runtime.start(speech.id)
        f.runtime.done(speech.id)
        f.runtime.advanceBy(350L)
        targets.clear()
        assertNull(dispatch(f.measurement()).action)
        assertEquals(setOf(SelectedMeasuredWarning.Model.FASTSAM, SelectedMeasuredWarning.Model.YOLO),
            targets.map { it.model }.toSet())
        assertEquals(listOf(speech), f.runtime.spoken)
        assertTrue(f.warningTrace.any { "model=YOLO" in it && "track=${f.measurement().trackId} stage=selection reason=OBSTACLE_COOLDOWN" in it })
        assertEquals(1, f.runtime.vibrationCalls)

        targets.clear()
        dispatch(f.measurement(), current = false)
        assertTrue(targets.isEmpty())
        f.safetyDecision = { WalkRuntimeSafetyDecision(WalkRuntimeSafetyDisposition.SAFE_STOP_LATCHED, epoch) }
        dispatch(f.measurement())
        assertTrue(targets.isEmpty())
    }

    @Test fun mappedTurnHoldsOrdinaryWarningButNotStop() {
        val f = fixture()
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED,
            f.actor.speakNavigation("다음 교차로에서 왼쪽으로 도세요.", mappedTurn = true))
        val turn = f.runtime.spoken.single()
        f.runtime.start(turn.id)
        val ordinary = requireNotNull(f.publish(f.measurement()))
        assertFalse(f.policy.hasClaimedFeedbackDelivery(ordinary))
        assertEquals(listOf(turn), f.runtime.spoken)
        val stop = requireNotNull(f.publish(f.structured(MessageLevel.STOP)))
        assertEquals(stop.message, f.runtime.spoken.last().message)
    }

    @Test fun earlyYoloNeverPreemptsNavigationAndItsHapticsCannotDelayANearWarning() {
        val f = fixture()
        f.runtime.acceptsVibration = true
        var navCompleted = false
        assertEquals(NavigationSpeechDispatchResult.ACCEPTED,
            f.actor.speakNavigation("계속 직진하세요.", onCompleted = { navCompleted = true }))
        val nav = f.runtime.spoken.single()
        f.runtime.start(nav.id)

        val early = requireNotNull(f.publish(f.earlyMeasurement()))
        assertTrue(early.isEarlyMeasuredYoloWarning())
        assertEquals(listOf(nav), f.runtime.spoken)
        assertEquals(0, f.runtime.stops)
        assertEquals(1, f.runtime.vibrationCalls)
        assertFalse(f.policy.obstacleSpeechAllowed(f.runtime.now, earlyYolo = true))
        assertTrue(f.policy.obstacleSpeechAllowed(f.runtime.now))
        assertFalse(f.events.any { it.startsWith("gateway:") })

        f.runtime.done(nav.id)
        assertTrue(navCompleted)
        f.runtime.advanceBy(33L)
        val urgent = requireNotNull(f.publish(f.measurement()))
        assertFalse(urgent.isEarlyMeasuredYoloWarning())
        assertFalse(f.policy.hasClaimedFeedbackDelivery(early))
        assertEquals(TextToSpeech.QUEUE_FLUSH, f.runtime.spoken.last().queueMode)
        assertEquals(2, f.runtime.vibrationCalls)
    }

    @Test fun urgentWarningCanReplaceSpokenEarlyYoloEvenWithTheSameTrackAndText() {
        val f = fixture()
        val nearStarts = mutableListOf<Long>()
        f.onSupplementalStart(nearStarts)
        val early = requireNotNull(f.publish(f.earlyMeasurement()))
        val earlySpeech = f.runtime.spoken.single()
        assertEquals(TextToSpeech.QUEUE_ADD, earlySpeech.queueMode)
        f.runtime.start(earlySpeech.id)
        assertTrue(nearStarts.isEmpty())
        assertFalse(f.policy.obstacleSpeechAllowed(f.runtime.now, earlyYolo = true))
        assertTrue(f.policy.obstacleSpeechAllowed(f.runtime.now))

        f.runtime.advanceBy(33L)
        val urgent = requireNotNull(f.publish(f.measurement()))
        val urgentSpeech = f.runtime.spoken.last()
        assertEquals(early.trackId, urgent.trackId)
        assertEquals(earlySpeech.message, urgentSpeech.message)
        assertNotEquals(earlySpeech.id, urgentSpeech.id)
        assertEquals(TextToSpeech.QUEUE_FLUSH, urgentSpeech.queueMode)
        f.runtime.start(urgentSpeech.id)
        assertEquals(listOf(f.runtime.now), nearStarts)
    }

    @Test fun earlyYoloRevalidatesTheCenterBeforeNativeSpeechAndHaptics() {
        val f = fixture()
        f.runtime.acceptsVibration = true
        f.runtime.onFocusRequest = { f.screenCenterAllowed = false }
        val early = requireNotNull(f.publish(f.earlyMeasurement()))
        assertTrue(f.runtime.spoken.isEmpty())
        assertEquals(0, f.runtime.vibrationCalls)
        assertFalse(f.policy.hasClaimedFeedbackDelivery(early))
        assertTrue(f.policy.obstacleSpeechAllowed(f.runtime.now, earlyYolo = true))
    }

    @Test fun earlyYoloStillRejectsUnreliableReprojectedOrExpiredMeasurements() {
        val f = fixture()
        val early = f.earlyMeasurement()
        assertNull(f.publish(early.copy(confidence = early.confidence.copy(hardGate = 0f))))
        assertNull(f.publish(early.copy(depthReprojected = true)))
        assertNull(f.publish(early.copy(riskDistanceM = 4.01f)))
        f.runtime.advanceBy(DEMO_MEASURED_WARNING_MAX_AGE_MS + 1)
        assertNull(f.publish(early))
        assertTrue(f.runtime.spoken.isEmpty())
        assertEquals(0, f.runtime.vibrationCalls)
    }

    @Test fun fastSamDoesNotInheritTheEarlyYoloDistanceBand() {
        val f = fixture()
        val sam = f.earlyMeasurement().copy(className = UnknownObjectFeedbackPolicy.CLASS_NAME, trackId = "unknown:1:7")
        assertEquals(MeasuredProximityRejection.OUTSIDE_2_5M,
            sam.copy(riskDistanceM = 2.51f).measuredProximityRejection(f.runtime.now))
        assertNull(sam.proximityFeedbackOutput(f.runtime.now))
        assertNotNull(sam.copy(riskDistanceM = 2.5f).proximityFeedbackOutput(f.runtime.now))
    }

    @Test fun warningTraceSeparatesYoloHapticRejectionFromAcceptedSpeech() {
        val boxes = mutableListOf<SelectedMeasuredWarning>()
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true)) { target, _ -> boxes += target }
        f.runtime.ready()
        f.runtime.acceptsVibration = false
        val input = f.measurement()
        f.publish(input)
        val box = boxes.single()
        val identity = "model=YOLO frame=${box.frameId} track=${box.trackId}"
        assertEquals(input.frameId, box.frameId)
        assertTrue(f.warningTrace.contains("$identity stage=haptic reason=obstacle_vibration_platform_unavailable"))
        assertTrue(f.warningTrace.contains("$identity stage=tts_submission reason=ACCEPTED"))
        val speech = f.runtime.spoken.single()
        f.runtime.start(speech.id)
        f.runtime.done(speech.id)
        assertTrue(f.warningTrace.contains("$identity stage=tts_callback reason=COMPLETED"))
    }


    @Test fun visualAdmissionsSurviveReceiptReplacementWhileSpeechUsesTheLatestCapture() {
        val published = mutableListOf<String>()
        val f = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true)) { target, _ -> published += target.trackId }
        f.runtime.ready()
        f.onMainThread = false
        f.deferUiPosts = true
        val scope = FeedbackRejectionProducerScope(requireNotNull(f.epoch), 4, 7, geometryVersion = 9L)
        fun offer(track: String): Any {
            val receipt = Any()
            f.currentReceipt = receipt
            val current = { f.currentReceipt === receipt }
            val frame = deliveryFrame(listOf(f.measurement().copy(trackId = track)))
            f.controller.rememberSpeechReadyRiskInput(frame, false, false, current, { true },
                sourceReceipt = receipt, nowElapsedRealtimeMs = { f.runtime.now })
            f.coordinator.dispatchFeedback(frame, false, true, f.runtime.now, TactileFrameFeedbackActuator {
                f.controller.emitConsumedTactileFrameFeedback(it, scope, current, current)
            })
            return receipt
        }

        offer("superseded")
        val latest = offer("latest")
        assertTrue(f.runtime.spoken.isEmpty())
        assertTrue(published.isEmpty())
        assertEquals(1, f.riskReevaluations.size)
        f.onMainThread = true
        f.deferUiPosts = false
        while (f.uiPosts.isNotEmpty()) f.uiPosts.removeFirst().invoke()
        assertEquals(listOf("superseded", "latest"), published)
        f.riskReevaluations.removeFirst().run()
        assertSame(latest, f.lastDispatchedReceipt)
        assertEquals(1, f.frameDispatches)
        assertEquals(listOf("superseded", "latest"), published)
        assertEquals(PROXIMITY_WARNING_MESSAGE, f.runtime.spoken.single().message)
        assertTrue(f.riskReevaluations.isEmpty())
    }

    @Test fun measuredWarningStartsAfterAnotherRenderReceiptConfirmsTheSameCapture() {
        val f = fixture()
        val starts = mutableListOf<Long>()
        f.onSupplementalStart(starts)
        val scope = FeedbackRejectionProducerScope(requireNotNull(f.epoch), 4, 7, geometryVersion = 9L)
        val measurement = f.measurement()
        fun offer(): FeedbackAction? {
            val receipt = Any()
            f.currentReceipt = receipt
            val current = { f.currentReceipt === receipt }
            val frame = deliveryFrame(listOf(measurement))
            f.controller.rememberSpeechReadyRiskInput(frame, false, false, current, { true },
                sourceReceipt = receipt, nowElapsedRealtimeMs = { f.runtime.now })
            return f.coordinator.dispatchFeedback(frame, false, true, f.runtime.now, TactileFrameFeedbackActuator {
                f.controller.emitConsumedTactileFrameFeedback(it, scope, current, current)
            }).action
        }

        f.onMainThread = false
        assertNotNull(offer())
        f.runtime.advanceBy(33L)
        assertNull(offer())
        f.onMainThread = true
        f.riskReevaluations.removeFirst().run()
        val warning = f.runtime.spoken.single()
        f.runtime.advanceBy(33L)
        f.onMainThread = false
        assertNull(offer())
        f.onMainThread = true
        f.runtime.start(warning.id)
        assertEquals(listOf(f.runtime.now), starts)
    }


    private fun fixture() = RiskFixture(WalkSafeFeedbackPolicy(proximityOnly = true)).also { it.runtime.ready() }

    private fun RiskFixture.onSupplementalStart(starts: MutableList<Long>) {
        actor.onValidatedObstacleSpeechStart = {
            starts += it
            policy.noteObstacleSpeechStarted(it)
        }
    }

    private fun RiskFixture.measurement(): TrackedObjectDepth = deliveryRiskOutput().let { measured ->
        measured.copy(riskDistanceM = 2.5f, confidence = measured.confidence.copy(sourceQuality = .5f),
            userFacing = UserFacingDepth(null, MessageLevel.WARNING, PROXIMITY_WARNING_MESSAGE),
            trackAgeFrames = 1, trackStableMs = 0L, depthReprojected = false,
            sourceObservedAtElapsedRealtimeMs = runtime.now,
            sourceValidUntilElapsedRealtimeMs = runtime.now + DEMO_MEASURED_WARNING_MAX_AGE_MS,
            sourceMaxAgeMs = DEMO_MEASURED_WARNING_MAX_AGE_MS)
    }

    private fun RiskFixture.earlyMeasurement() = measurement().copy(riskDistanceM = 4f,
        inMeasuredEarlyYoloCorridor = true)

    private fun RiskFixture.structured(level: MessageLevel) = measurement().let { measured ->
        measured.copy(riskDistanceM = 1f, confidence = measured.confidence.copy(sourceQuality = .95f),
            userFacing = UserFacingDepth(null, level, "structured $level"),
            trackAgeFrames = 20, trackStableMs = 1_900L)
    }

    private fun RiskFixture.publish(output: TrackedObjectDepth?, frameGate: Boolean = true, current: () -> Boolean = { true }): FeedbackAction? {
        val scope = FeedbackRejectionProducerScope(requireNotNull(epoch), 4, 7, geometryVersion = 9L)
        return coordinator.dispatchFeedback(deliveryFrame(listOfNotNull(output)), false, frameGate, runtime.now,
            TactileFrameFeedbackActuator { controller.emitTactileFrameFeedback(it, scope, current, current) }).action
    }

}

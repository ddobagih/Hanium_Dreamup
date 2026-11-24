package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.*
import kr.co.hanium.dreamup.walksafe.runtime.vision.primary.PrimaryDetectorWorkerBodiesTest
import kr.co.hanium.dreamup.walksafe.runtime.vision.primary.PrimaryArDetectionWork
import kr.co.hanium.dreamup.walksafe.navigation.AndroidDetectionSnapshotFrameIdentity
import kr.co.hanium.dreamup.walksafe.navigation.TactileProjectionContext
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.vision.primary.PrimaryDetectorFrameSchedulingOwner
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedDeque
import java.nio.ByteBuffer
import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownObjectDepthPipeline
import kr.co.hanium.dreamup.walksafe.device.*
import kr.co.hanium.dreamup.walksafe.inference.*
import kr.co.hanium.dreamup.walksafe.inference.tracking.UnknownMaterialPointTestScene
import kr.co.hanium.dreamup.walksafe.inference.tracking.UnknownMaterialPointLumaCapture
import kr.co.hanium.dreamup.walksafe.inference.unknown.*
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.*
import kr.co.hanium.dreamup.walksafe.navigation.TactileMaskCaptureBundle
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Real lease/tracker/depth consumer. Controlled measured flow does not claim Android/native LK. */
class UnknownCaptureCoordinatorTest {

    @Test fun recoveryOwnsNamedLaneUntilServiceDrainsAndIsRateLimited() {
        assumeTrue(kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK)
        val lane = PrimaryDetectorWorkerBodiesTest.Lane()
        val f = Fixture(nativeEnabled = true, queueFrames = true, allowSubmission = true, tasks = lane.tasks)
        val primary = PrimaryDetectorWorkerBodiesTest.Fixture(lock = f.frameLock, lane = lane,
            epoch = WalkRuntimeEpoch("walk", 1L), auxiliaryCopyInFlight = { f.coordinator.blocksPrimaryAdmission })
        val service = f.startService()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            f.admission = AuxiliaryInferenceAdmission.THERMAL_HOLD
            f.queueCapture(service, 0L)
            lane.runNext()
            assertEquals(0L, service.stats().admitted)
            assertFalse(f.coordinator.blocksPrimaryAdmission)

            f.admission = AuxiliaryInferenceAdmission.LOAD_RECOVERY
            f.queueCapture(service, 50L)
            primary.now = f.nowMs
            assertTrue(primary.owner.workIsDue(f.nowMs))
            assertNull("A queued recovery reserves the named lane before native invocation", primary.owner.tryStartWork(f.nowMs))
            f.onSamInvoke { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
            lane.runNext()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertFalse(f.coordinator.frameCopyInFlight)
            f.coordinator.invalidateUnknownObjectObservations()
            assertNull("Retiring the scene must not release an active native turn", primary.owner.tryStartWork(f.nowMs))

            release.countDown()
            service.consumerIdleFuture().get(3, TimeUnit.SECONDS)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L)
            while (f.coordinator.blocksPrimaryAdmission && System.nanoTime() < deadline) Thread.yield()
            assertNotNull("Named inference can run after the retired recovery drains", primary.owner.tryStartWork(f.nowMs))

            f.queueCapture(service, 3_049L)
            while (lane.tasks.isNotEmpty()) lane.runNext() // retirement also queued a tracker reset
            assertEquals("One millisecond before the next recovery slot", 1L, service.stats().admitted)
            f.queueCapture(service, 3_050L)
            while (lane.tasks.isNotEmpty()) lane.runNext()
            service.consumerIdleFuture().get(3, TimeUnit.SECONDS)
            assertEquals("Next fresh frame can take the released recovery turn", 2L, service.stats().admitted)
        } finally {
            release.countDown()
            f.services.closeActiveForDetector()
            service.releasedFuture().get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun severeHeatAfterQueueingRejectsRecoveryWithoutStrandingNamedLane() {
        assumeTrue(kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK)
        val f = Fixture(nativeEnabled = true, queueFrames = true, allowSubmission = true)
        val service = f.startService()
        try {
            f.admission = AuxiliaryInferenceAdmission.LOAD_RECOVERY
            f.queueCapture(service, 0L)
            assertTrue(f.coordinator.blocksPrimaryAdmission)
            f.admission = AuxiliaryInferenceAdmission.THERMAL_HOLD
            f.tasks.removeAt(0).run()
            assertEquals(0L, service.stats().admitted)
            assertFalse(f.coordinator.blocksPrimaryAdmission)
            f.admission = AuxiliaryInferenceAdmission.REGULAR
            f.queueCapture(service, 50L)
            f.tasks.removeAt(0).run()
            service.consumerIdleFuture().get(3, TimeUnit.SECONDS)
            assertEquals(1L, service.stats().admitted)
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun lateNoCheckSamCompletionIsHistoricalOnlyUntilOriginalCaptureExpires() {
        assumeTrue(kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK)
        val f = Fixture(nativeEnabled = true, allowSubmission = true)
        val service = f.startService()
        try {
            f.onSamInvoke { f.nowMs += 2_200L }
            f.queueCapture(service, 0L)
            service.consumerIdleFuture().get(3L, TimeUnit.SECONDS)

            val display = requireNotNull(f.coordinator.historicalSamDisplay())
            val capturedAt = f.nowMs - 2_200L
            assertEquals(capturedAt, display.capturedAtElapsedRealtimeMs)
            assertEquals(0, display.maskCount)
            assertEquals(1L, service.stats().stale)
            assertEquals(0L, service.stats().cpuPostCompleted)
            assertTrue(f.coordinator.freshUnknownFeedbackBatches(f.nowMs).isEmpty())
            assertTrue(f.warningEvents.any { "model=FASTSAM stage=native_discard" in it &&
                "depth_confidence=-" in it && "reason=stale_after_decode" in it })

            f.nowMs = capturedAt + 2_500L
            assertEquals(display, f.coordinator.historicalSamDisplay())
            f.geometryVersion++
            assertNull(f.coordinator.historicalSamDisplay())
            f.geometryVersion--
            f.nowMs++
            assertNull(f.coordinator.historicalSamDisplay())
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun repeatedlyRetiredAuxiliaryReservationsLeaveNamedInferenceATurn() =
        replaySharedLane(replaceGeometry = false, phase = 0)

    @Test fun stableContextAllowsProgressInOppositeAdmissionPhase() =
        replaySharedLane(replaceGeometry = false, phase = 1)

    @Test fun sameGenerationGeometryChurnStillLetsBothModelsComplete() {
        val outcomes = (0..4).map { runCatching { replaySharedLane(replaceGeometry = true, phase = it) } }
        outcomes.forEach { it.getOrThrow() }
    }

    private fun replaySharedLane(replaceGeometry: Boolean, phase: Int) {
        val lane = PrimaryDetectorWorkerBodiesTest.Lane()
        val f = Fixture(nativeEnabled = true, queueFrames = true, allowSubmission = true, tasks = lane.tasks)
        val primary = PrimaryDetectorWorkerBodiesTest.Fixture(lock = f.frameLock, lane = lane,
            epoch = WalkRuntimeEpoch("walk", 1L), auxiliaryCopyInFlight = { f.coordinator.frameCopyInFlight })
        f.primaryInFlight = { primary.owner.projection().workInFlight }
        val scheduling = PrimaryDetectorFrameSchedulingOwner(f.frameLock, primary.owner)
        val service = f.startService()
        var queuedWithNamed = 0
        var queuedWhileNamedDue = 0
        try {
            for (at in 0L..4_000L step 50L) {
                // Guidance's actual GL ordering: SAM first, then named on the same capture.
                f.sourceCurrent = true
                if (replaceGeometry) f.geometryVersion++
                val (input, snapshot) = f.queueCapture(service, at)
                primary.now = f.nowMs
                val frameId = snapshot.frameTimestampNs
                val reserved = f.coordinator.frameCopyReserved
                if (reserved && primary.owner.workIsDue(f.nowMs)) queuedWhileNamedDue++
                val admission = scheduling.admit({ frameId }, 0, 7L, f.nowMs, { true }, { false })
                if (reserved && admission != null) queuedWithNamed++
                if (admission != null) {
                    val timestampMs = frameId / 1_000_000L
                    val identity = AndroidDetectionSnapshotFrameIdentity(frameId, timestampMs)
                    val evidence = DetectionFrameEvidence(frameId, timestampMs, snapshot, null,
                        TactileProjectionContext(frameId, null, null, null, null, null, null, null, f.nowMs),
                        MotionContext(), false, false, imageQuarterTurns = 0, geometryVersion = f.geometryVersion)
                    val sharedInput = FrameRecognitionInput(input.cameraFrame, input.cameraTimestampNs, null,
                        input.qualityObservation.copy(occludedFraction = .1, mountPitchDegrees = 30.0), 0, f.geometryVersion)
                    primary.worker.submit(PrimaryArDetectionWork(sharedInput, Any(), 0, primary.epoch,
                        admission.ticket, false, timestampMs, f.nowMs, f.nowMs, input.cameraFrame.width,
                        input.cameraFrame.height, 0, identity, evidence, snapshot, null))
                }
                // Model a live visual window that closes between GL and the shared worker on
                // the same source gate is presented to both real workers. For the churn case,
                // keep repeatable valid windows long enough for both contenders to use the lane.
                f.sourceCurrent = if (replaceGeometry) (at / 50L + phase) % 5L >= 2L
                    else (at / 50L + phase) % 2L != 0L
                primary.visualAllowed = f.sourceCurrent
                while (lane.tasks.isNotEmpty()) lane.runNext()
                assertFalse(f.coordinator.frameCopyInFlight)
                assertFalse(f.coordinator.frameCopyReserved)
                // Drain legitimate SAM service work before the next frame. This tests
                // independent progress, not just relief from an artificially permanent block.
                if (service.stats().admitted > f.loadCompletions.size.toLong()) {
                    f.coordinator.consumeUnknownObjectResult(f.awaitResult())
                }
            }
            assertTrue("Replay must exercise queued contention", queuedWhileNamedDue >= 1)
            assertTrue("Replay must exercise actual worker context rejection", f.diagnostics.count(4L, RecognitionStageReason.SAM_CONTEXT) >= 3L)
            val returned = primary.nativeCalls
            println("E7 replay churn=$replaceGeometry phase=$phase: YOLO=$returned SAM=${f.loadCompletions.size} queuedWithNamed=$queuedWithNamed queuedWhileNamedDue=$queuedWhileNamedDue")
            assertTrue("Qualified named frames must repeatedly reach native return despite SAM claim churn (returns=$returned)", returned >= 3)
            assertTrue("Queued work must not masquerade as active copying", queuedWithNamed >= 1)
            assertEquals(returned, primary.metadata.size)
            assertTrue("The fix must still allow SAM completions on valid windows", f.loadCompletions.size >= 3)
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun physicalCopyStillBlocksNamedAndRetirementCannotEndItOrClearItsSuccessor() {
        val lane = PrimaryDetectorWorkerBodiesTest.Lane()
        val f = Fixture(nativeEnabled = true, queueFrames = true, allowSubmission = true, tasks = lane.tasks)
        val primary = PrimaryDetectorWorkerBodiesTest.Fixture(lock = f.frameLock, lane = lane,
            epoch = WalkRuntimeEpoch("walk", 1L), auxiliaryCopyInFlight = { f.coordinator.frameCopyInFlight })
        val service = f.startService()
        try {
            f.queueCapture(service, 0L)
            assertTrue(f.coordinator.frameCopyReserved)
            assertFalse(f.coordinator.frameCopyInFlight)
            var reachedCopy = false
            f.onDepthAuthority = probe@ {
                if (!f.coordinator.frameCopyInFlight) return@probe
                reachedCopy = true
                f.onDepthAuthority = {}
                assertTrue(primary.owner.workIsDue(f.nowMs))
                assertNull("Physical copy must still block named admission", primary.owner.tryStartWork(f.nowMs))
                f.coordinator.invalidateUnknownObjectObservations()
                assertTrue("Retirement cannot terminate physical copy ownership", f.coordinator.frameCopyInFlight)
                assertFalse(f.coordinator.frameCopyReserved)
                f.geometryVersion++
                f.queueCapture(service, 50L)
                assertTrue(f.coordinator.frameCopyReserved)
            }
            lane.runNext()
            assertTrue("Reached the post-conversion live authority recheck", reachedCopy)
            assertFalse(f.coordinator.frameCopyInFlight)
            assertTrue("Retired worker must not release successor intent", f.coordinator.frameCopyReserved)
            assertEquals("Retired conversion may not submit", 0L, service.stats().admitted)
            while (lane.tasks.isNotEmpty()) lane.runNext()
            assertFalse(f.coordinator.frameCopyReserved)
            assertFalse(f.coordinator.frameCopyInFlight)
            assertEquals(1L, service.stats().admitted)
            f.coordinator.consumeUnknownObjectResult(f.awaitResult())
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun retirementAfterLastClaimCheckMustNotAdmitOldCapture() {
        val f = Fixture(nativeEnabled = true, queueFrames = true, allowSubmission = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0L)
            val retiredWhileCopyHeld = java.util.concurrent.CompletableFuture<Boolean>()
            var retirementCompletedBeforeSubmit = false
            f.onSubmitAttempt = {
                f.onSubmitAttempt = {}
                Thread {
                    try {
                        f.coordinator.invalidateUnknownObjectObservations()
                        val retired = f.coordinator.frameCopyInFlight && !f.coordinator.frameCopyReserved
                        f.geometryVersion++
                        f.queueCapture(service, 50L)
                        retiredWhileCopyHeld.complete(retired && f.coordinator.frameCopyReserved)
                    } catch (t: Throwable) { retiredWhileCopyHeld.completeExceptionally(t) }
                }.apply { isDaemon = true }.start()
                retirementCompletedBeforeSubmit = retiredWhileCopyHeld.get(2, TimeUnit.SECONDS)
            }
            f.tasks.removeAt(0).run()
            assertTrue("Other thread retired the claim while physical ownership stayed held", retirementCompletedBeforeSubmit)
            assertFalse(f.coordinator.frameCopyInFlight)
            assertEquals("Retired capture must not enter the still-live service", 0L, service.stats().admitted)
            assertTrue("Old cleanup must not clear successor intent", f.coordinator.frameCopyReserved)
            while (f.tasks.isNotEmpty()) f.tasks.removeAt(0).run()
            assertEquals(1L, service.stats().admitted)
            f.coordinator.consumeUnknownObjectResult(f.awaitResult())
            assertEquals(1, f.loadCompletions.size)
            assertFalse(f.coordinator.frameCopyReserved)
            assertFalse(f.coordinator.frameCopyInFlight)
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun samLeaseAndTrackingShortCircuitAtOriginalDecisionAndInactiveGenerationCannotCount() {
        for (tracking in listOf(false, true)) {
            val f = Fixture(nativeEnabled = true, allowSubmission = true)
            val service = f.startService()
            try {
                f.tracking = tracking; f.sourceCurrent = false
                f.queueCapture(service, 0L)
                assertEquals(0L, service.stats().admitted)
                val reason = if (tracking) RecognitionStageReason.SAM_VISUAL_LEASE else RecognitionStageReason.SAM_TRACKING
                assertEquals(1L, f.diagnostics.count(4L, reason))
                assertEquals(if (tracking) 1 else 0, f.depthOrder.count { it == "source" })
                f.diagnostics.retire()
                val before = f.diagnostics.snapshot()
                f.queueCapture(service, 25L)
                assertEquals(before, f.diagnostics.snapshot())
            } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
        }
    }
    @Test fun samQueueFailureHasTypedReasonAndReleasesCopyReservation() {
        val f = Fixture(nativeEnabled = true, rejectFrames = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0L)
            assertEquals(1L, f.diagnostics.count(4L, RecognitionStageReason.SAM_QUEUE_FAILURE))
            assertFalse(f.coordinator.frameCopyInFlight)
            assertEquals(0L, service.stats().admitted)
        } finally { f.rejectFrames = false; f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun diagnosticsDistinguishNoServicePrimaryBusyQualityAndRealCompletion() {
        val idle = Fixture()
        assertFalse(idle.coordinator.unknownFrameCaptureIsDue(idle.nowMs))
        assertEquals(1L, idle.diagnostics.count(4L, RecognitionStageReason.SAM_NO_SERVICE))
        idle.primaryBusy = true
        assertFalse(idle.coordinator.unknownFrameCaptureIsDue(idle.nowMs))
        assertEquals(1L, idle.diagnostics.count(4L, RecognitionStageReason.SAM_PRIMARY_BUSY))
        for (quality in listOf(false, true)) {
            val f = Fixture(nativeEnabled = true, allowSubmission = quality)
            val service = f.startService()
            try {
                f.queueCapture(service, 0L)
                if (!quality) {
                    assertEquals(1L, f.diagnostics.count(4L, RecognitionStageReason.SAM_QUALITY))
                    assertEquals(0L, service.stats().admitted)
                } else {
                    val result = f.awaitResult()
                    f.coordinator.consumeUnknownObjectResult(result)
                    assertEquals(1L, f.diagnostics.count(4L, RecognitionStageReason.SAM_SUBMIT_ATTEMPT))
                    assertEquals(1L, f.diagnostics.count(4L, RecognitionStageReason.SAM_ACCEPTED))
                    assertEquals(1L, f.diagnostics.count(4L, RecognitionStageReason.SAM_COMPLETED))
                    f.coordinator.consumeUnknownObjectResult(result)
                    assertEquals(1L, f.diagnostics.count(4L, RecognitionStageReason.SAM_COMPLETION_DUPLICATE))
                }
            } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
        }
    }
    @Test fun throwingDiagnosticsCannotChangeSamAdmissionOrCompletion() {
        val f = Fixture(nativeEnabled = true, allowSubmission = true, throwingDiagnostics = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0L)
            val result = f.awaitResult()
            f.coordinator.consumeUnknownObjectResult(result)
            assertEquals(1, f.loadCompletions.size)
            assertTrue(f.leaseOf(result).isClosed)
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun actualServiceResultCompletesItsOriginalCaptureOnceWithoutDuplicateLoadObservation() {
        val f = Fixture(nativeEnabled = true, allowSubmission = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0L)
            val result = f.awaitResult()
            f.nowMs += 100L
            f.coordinator.consumeUnknownObjectResult(result)
            assertEquals(1, f.loadCompletions.size)
            assertTrue(f.leaseOf(result).isClosed)
            val status = f.coordinator.status
            f.coordinator.consumeUnknownObjectResult(result)
            f.coordinator.handleUnknownFrameDiscard(result.token, "stale_duplicate")
            assertEquals(1, f.loadCompletions.size)
            assertEquals(status, f.coordinator.status)
            assertTrue(f.coordinator.unknownFrameCaptureIsDue(f.nowMs + 1_000L))
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun invalidatedActualResultCannotRetireANewerContextsCapture() {
        val f = Fixture(nativeEnabled = true, allowSubmission = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0L)
            val old = f.awaitResult()
            f.coordinator.invalidateUnknownObjectObservations()
            assertTrue(f.leaseOf(old).isClosed)
            f.queueCapture(service, 25L)
            val newer = f.awaitResult()
            assertFalse(f.leaseOf(newer).isClosed)
            f.coordinator.consumeUnknownObjectResult(old)
            assertFalse(f.leaseOf(newer).isClosed)
            assertFalse(f.coordinator.unknownFrameCaptureIsDue(f.nowMs))
            assertTrue(f.loadCompletions.isEmpty())
            f.coordinator.consumeUnknownObjectResult(newer)
            assertTrue(f.leaseOf(newer).isClosed)
            assertEquals(1, f.loadCompletions.size)
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun constructionDoesNotReadSdkOrRuntimeAuthority() {
        val f = Fixture()
        assertEquals(0, f.authorityReads)
        assertEquals(0, f.factoryReads)
        assertFalse(f.coordinator.frameCopyInFlight)
        assertTrue(f.coordinator.feedbackTrackIsCurrent("named:1"))
        assertFalse(f.coordinator.feedbackTrackIsCurrent("unknown:1:1"))
    }

    @Test fun actualConsumerRetainsMeasuredPointsOriginalCaptureDistanceAndStationaryMotion() {
        val f = Fixture()
        val scene = UnknownMaterialPointTestScene()
        var offered = -25L
        var lastOriginalToken: FastSamFrameToken? = null
        val pipeline = UnknownObjectDepthPipeline(elapsedRealtimeMs = { f.nowMs })
        val results = (0L..1_800L step 200L).map { at ->
            scene.offerThrough(offered + 25L, at + 100L, 25L)
            offered = at + 100L
            val capture = scene.capture(at)
            lastOriginalToken = capture.token
            f.nowMs = capture.token.capturedElapsedNs / 1_000_000L + 100L
            f.coordinator.processUnknownMaterialPointCapture(pipeline, scene.producer, capture, capture.token,
                listOf(scene.mask()), f.nowMs, scene.nanoTime, 5_000_000L, { scene.nanoTime })
        }
        val latest = results.last()
        assertTrue(scene.flow.seeds > 0)
        assertEquals(ObjectMovementDirection.STATIONARY, latest.objects.single().motionEstimate.direction)
        assertEquals(0f, latest.objects.single().motionEstimate.objectSpeedMps!!, .0001f)
        assertSame(lastOriginalToken, latest.token)
        assertEquals(scene.token(1_800L).frameId, latest.token.frameId)
        assertEquals(scene.token(1_800L).cameraTimestampNs / 1_000_000L,
            latest.objects.single().motionEstimate.observedAtMs)
        assertEquals(2f, latest.objects.single().riskDistanceM!!, .001f)
        assertTrue(results.all { it.objects.single().depthAvailability == DepthAvailability.MEASURED })
    }

    @Test fun spentCallbackBudgetCannotGrantAnotherAllowance() {
        val f = Fixture()
        val scene = UnknownMaterialPointTestScene()
        scene.offerThrough(0L, 100L, 25L)
        scene.nanoTime = 5_000_000L
        val capture = scene.capture(0L)
        f.nowMs = capture.token.capturedElapsedNs / 1_000_000L + 100L
        val result = f.coordinator.processUnknownMaterialPointCapture(
            UnknownObjectDepthPipeline(elapsedRealtimeMs = { f.nowMs }), scene.producer, capture,
            capture.token, listOf(scene.mask()), f.nowMs, 0L, 5_000_000L, { scene.nanoTime })
        assertEquals(0, scene.flow.seeds)
        assertTrue(scene.flow.targets.isEmpty())
        assertEquals(2f, result.objects.single().riskDistanceM!!, .001f)
        assertEquals(ObjectMovementDirection.UNKNOWN, result.objects.single().motionEstimate.direction)
    }

    @Test fun canceledConsumerClosesTheOriginalReservedLeaseBeforeProducerDispatch() {
        val f = Fixture()
        val scene = UnknownMaterialPointTestScene()
        scene.offerThrough(0L, 100L, 25L)
        val capture = scene.capture(0L)
        f.nowMs = capture.token.capturedElapsedNs / 1_000_000L + 100L
        val lease = requireNotNull(scene.producer.reserveCapture(capture.token, 0, f.nowMs).lease)
        val result = f.coordinator.processUnknownMaterialPointCapture(
            UnknownObjectDepthPipeline(elapsedRealtimeMs = { f.nowMs }), scene.producer, capture,
            capture.token, listOf(scene.mask()), f.nowMs, 0L, 5_000_000L, { scene.nanoTime },
            lease, contextIsCurrent = { false })
        assertEquals("capture_context_invalidated", result.rejectionReason)
        assertTrue(lease.isClosed)
        assertEquals(0, scene.flow.seeds)
    }

    @Test fun rejectedOrThrowingSubmissionClosesItsExactLeaseWhileAcceptanceTransfersOwnership() {
        val f = Fixture()
        val scene = UnknownMaterialPointTestScene()
        scene.offerThrough(0L, 100L, 25L)
        val token = scene.token(0L)
        fun reserve() = requireNotNull(scene.producer.reserveCapture(token, 0, 100_100L).lease)
        val rejected = reserve()
        assertEquals(FastSamRuntimeService.Admission.NOT_READY,
            f.coordinator.submitReservedUnknownFrame(rejected) { FastSamRuntimeService.Admission.NOT_READY })
        assertTrue(rejected.isClosed)
        val failed = reserve()
        val marker = IllegalStateException("submission")
        try { f.coordinator.submitReservedUnknownFrame(failed) { throw marker }; fail() }
        catch (error: IllegalStateException) { assertSame(marker, error) }
        assertTrue(failed.isClosed)
        val accepted = reserve()
        assertEquals(FastSamRuntimeService.Admission.ACCEPTED,
            f.coordinator.submitReservedUnknownFrame(accepted) { FastSamRuntimeService.Admission.ACCEPTED })
        assertFalse(accepted.isClosed)
        accepted.close()
    }

    @Test fun ageAndGapAreCheckedInsideTheOriginalLockBeforeLazySourceAdmission() {
        val f = Fixture()
        val originalLease = Any()
        val capture = UnknownCaptureProcessingLease(UnknownCameraSourceLease(originalLease, 7L), 10L, 100L, 700L)
        f.nowMs = 700L
        assertTrue(f.coordinator.currentUnknownCaptureProcessingAllowsWork(capture))
        assertSame(originalLease, f.lastLease?.arLease?.originalLease)
        assertEquals(listOf("lock", "clock", "source", "unlock"), f.depthOrder)
        f.depthOrder.clear(); f.nowMs = 701L
        assertFalse(f.coordinator.currentUnknownCaptureProcessingAllowsWork(capture))
        assertEquals(listOf("lock", "clock", "unlock"), f.depthOrder)
        val sourceDeadline = capture.capturedAtElapsedRealtimeMs + UnknownObjectFeedbackPolicy.liveSourceMaxAgeMs(
            kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK)
        f.depthOrder.clear(); f.nowMs = sourceDeadline
        assertTrue(f.coordinator.currentUnknownCaptureProcessingAllowsWork(capture.copy(gapDeadlineElapsedRealtimeMs = null)))
        assertEquals(listOf("lock", "clock", "source", "unlock"), f.depthOrder)
        f.depthOrder.clear(); f.nowMs = sourceDeadline + 1L
        assertFalse(f.coordinator.currentUnknownCaptureProcessingAllowsWork(capture.copy(gapDeadlineElapsedRealtimeMs = null)))
        assertEquals(listOf("lock", "clock", "unlock"), f.depthOrder)
    }

    @Test fun missingTrackingOrRetiredSourceCannotAdmitEvenFreshOriginalCapture() {
        val f = Fixture()
        val capture = UnknownCaptureProcessingLease(UnknownCameraSourceLease(Any(), 7L), 10L, 100L, null)
        f.nowMs = 900L
        f.tracking = false
        assertFalse(f.coordinator.currentUnknownCaptureProcessingAllowsWork(capture))
        assertFalse(f.depthOrder.contains("source"))
        f.tracking = true; f.sourceCurrent = false; f.depthOrder.clear()
        assertFalse(f.coordinator.currentUnknownCaptureProcessingAllowsWork(capture))
        assertEquals(listOf("lock", "clock", "source", "unlock"), f.depthOrder)
    }

    @Test fun immediateInvalidationReleasesActualQueuedCopyBeforeOldDrainRuns() {
        val f = Fixture(nativeEnabled = true, queueFrames = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0L)
            assertTrue(f.coordinator.frameCopyReserved)
            assertEquals(1, f.tasks.size)
            assertEquals(1, f.evidenceCopies)
            f.coordinator.invalidateUnknownObjectObservations()
            assertFalse(f.coordinator.frameCopyInFlight)
            while (f.tasks.isNotEmpty()) f.tasks.removeAt(0).run()
            assertEquals(0, f.cameraObservations)
            assertTrue(f.coordinator.freshUnknownFeedbackBatches(f.nowMs).isEmpty())
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun lateOldDrainAndTrackerResetCannotReleaseTheNewContextsQueuedCopy() {
        val f = Fixture(nativeEnabled = true, queueFrames = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0L)
            f.coordinator.invalidateUnknownObjectObservations()
            f.queueCapture(service, 25L)
            assertTrue(f.coordinator.frameCopyReserved)
            assertEquals(2, f.evidenceCopies)
            f.tasks.removeAt(0).run() // retired queue drain
            f.tasks.removeAt(0).run() // exact old tracker reset
            assertTrue("Old callbacks must not clear the fresh copy reservation", f.coordinator.frameCopyReserved)
            f.tasks.removeAt(0).run()
            assertFalse(f.coordinator.frameCopyInFlight)
            assertEquals(1, f.cameraObservations)
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun samRetirementDiscriminator() {
        data class Case(val label: String, val reason: RecognitionStageReason?, val retires: Boolean,
            val change: (Fixture) -> Unit)
        val cases = listOf(
            Case("current-empty", null, false) {},
            Case("background-first", null, true) { it.foreground = false; it.closing = true; it.frameOwned = false },
            Case("closing-first", null, true) { it.closing = true; it.frameOwned = false },
            Case("frame-owner", null, true) { it.frameOwned = false },
            Case("context", null, true) { it.coordinator.invalidateUnknownObjectObservations() },
            Case("capture-clock", RecognitionStageReason.SAM_STALE, true) {
                it.nowMs += UnknownObjectFeedbackPolicy.liveSourceMaxAgeMs(kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK) + 1L
            },
            Case("future-capture", RecognitionStageReason.SAM_CAPTURE, true) { it.latestFrameId-- },
            Case("tracking", RecognitionStageReason.SAM_TRACKING, true) { it.tracking = false },
            Case("visual-lease", RecognitionStageReason.SAM_VISUAL_LEASE, true) { it.sourceCurrent = false }
        )
        fun field(x: Any, name: String) = x.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(x)
        for (c in cases) {
            val f = Fixture(nativeEnabled = true, allowSubmission = true, groupedOpen = true)
            val service = f.startService()
            try {
                f.queueCapture(service, 0L)
                val result = f.awaitResult()
                val join = requireNotNull(field(requireNotNull(field(result.attachment, "grouped")), "join"))
                assertNull(field(join, "sam"))
                assertTrue(result.masks.isEmpty()) // unchanged zero-tensor host effect in every arm
                val silent = mapOf("frame-owner" to "SAM_COMPLETION_FRAME_OWNER", "context" to "SAM_COMPLETION_CONTEXT",
                    "background-first" to "SAM_COMPLETION_BACKGROUND", "closing-first" to "SAM_COMPLETION_CLOSING")
                val before = f.diagnostics.snapshot().counts
                c.change(f)
                f.coordinator.consumeUnknownObjectResult(result)
                val after = f.diagnostics.snapshot().counts
                fun delta(r: RecognitionStageReason) = after[r.ordinal] - before[r.ordinal]
                assertEquals(c.label, 1L, delta(RecognitionStageReason.SAM_COMPLETED))
                assertEquals(c.label, if (c.retires) 1L else 0L, delta(RecognitionStageReason.SAM_COMPLETION_RETIRED))
                for (r in listOf(RecognitionStageReason.SAM_CAPTURE, RecognitionStageReason.SAM_STALE,
                    RecognitionStageReason.SAM_TRACKING, RecognitionStageReason.SAM_VISUAL_LEASE)) {
                    // The callback's finally may recheck the same live predicate for load accounting.
                    if (r == c.reason) assertTrue(c.label + " " + r, delta(r) in 1L..2L)
                    else assertEquals(c.label + " " + r, 0L, delta(r))
                }
                val silentHits = RecognitionStageReason.entries.filter { it.name in listOf(
                    "SAM_COMPLETION_CONTEXT", "SAM_COMPLETION_SERVICE", "SAM_COMPLETION_QUEUE",
                    "SAM_COMPLETION_BACKGROUND", "SAM_COMPLETION_CLOSING", "SAM_COMPLETION_FRAME_OWNER",
                    "SAM_COMPLETION_AR_GENERATION") && delta(it) > 0L }
                assertEquals(c.label, listOfNotNull(silent[c.label]), silentHits.map { it.name })
                silentHits.forEach { assertEquals(1L, delta(it)) }
                // None of these fixtures sends a named result: recording the masks is the seam.
                val groupedRecorded = field(join, "sam") != null
                assertEquals(c.label, !c.retires, groupedRecorded)
                println("SAM replay ${c.label}: completed=1 retired=${delta(RecognitionStageReason.SAM_COMPLETION_RETIRED)} reason=${c.reason} groupedMasksRecorded=$groupedRecorded")
            } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
        }
    }

    private class Fixture(private val nativeEnabled: Boolean = false, queueFrames: Boolean = false,
        private val allowSubmission: Boolean = false,
        val throwingDiagnostics: Boolean = false, var rejectFrames: Boolean = false,
        val tasks: MutableList<Runnable> = mutableListOf(), private val groupedOpen: Boolean = false,
    ) : UnknownCaptureClock {
        val diagnostics = RecognitionStageCounters(4L)
        var primaryBusy = false
        var admission = AuxiliaryInferenceAdmission.REGULAR
        var primaryInFlight: () -> Boolean = { primaryBusy }
        var onDepthAuthority: () -> Unit = {}
        var onSubmitAttempt: () -> Unit = {}
        var nowMs = 100_100L
        var authorityReads = 0
        var factoryReads = 0
        var tracking = true
        var sourceCurrent = true
        var foreground = true
        var closing = false
        var frameOwned = true
        var underDepthLock = false
        var lastLease: UnknownCaptureProcessingLease? = null
        var geometryVersion = 2L
        var latestFrameId = 10L
        var evidenceCopies = 0
        var cameraObservations = 0
        val frameLock = Any()
        private val results = ConcurrentLinkedDeque<FastSamResult<UnknownRuntimeAttachment>>()
        val warningEvents = ConcurrentLinkedDeque<String>()
        val loadCompletions = mutableListOf<RuntimeLoadCompletion>()
        private val frameExecutor = Executor { if (rejectFrames) throw java.util.concurrent.RejectedExecutionException("private sentinel"); if (queueFrames) tasks += it else it.run() }
        private val native = UnknownRuntimeServiceTestFactory()
        fun onSamInvoke(action: () -> Unit) { native.onInvoke = Runnable { action() } }
        private val serviceCallbacks = ConcurrentLinkedDeque<() -> Unit>()
        val depthOrder = mutableListOf<String>()
        override fun elapsedRealtimeMs(): Long {
            if (underDepthLock) depthOrder += "clock"
            return nowMs
        }
        override fun elapsedRealtimeNanos() = nowMs * 1_000_000L
        override fun cpuNanos() = 0L
        val services: UnknownRuntimeServiceOwner = UnknownRuntimeServiceOwner(object : UnknownRuntimeProfileRepository {
            override fun createBinding(config: TwoModelRuntimeConfig, primary: RuntimeCandidate, scope: RuntimeFeatureScope): UnknownRuntimeBinding? = null
            override fun load(binding: UnknownRuntimeBinding): UnknownRuntimeProfile? = null
            override fun needsRecheck(binding: UnknownRuntimeBinding, manual: Boolean) = false
            override fun markPending(binding: UnknownRuntimeBinding, reason: DeviceTuningRecheckReason) = false
        }, object : UnknownRuntimeFactory {
            override fun createService(epoch: Long, options: FastSamRuntimeOptions,
                listener: FastSamRuntimeService.Listener<UnknownRuntimeAttachment>): FastSamRuntimeService<UnknownRuntimeAttachment> {
                factoryReads++
                if (!nativeEnabled) error("No native factory call is expected")
                return native.create(epoch, options, listener, this@Fixture::elapsedRealtimeNanos)
            }
            override fun createCalibration(request: UnknownCalibrationRequest): UnknownCalibrationSession {
                factoryReads++; error("No native factory call is expected")
            }
        }, object : UnknownRuntimeServiceAuthority {
            override fun destroyedOrDetectorClosing(): Boolean { authorityReads++; return false }
            override fun mayStartWalkingService(): Boolean { authorityReads++; return true }
            override fun calibrationCameraAvailable(): Boolean { authorityReads++; return true }
            override fun speechActive(): Boolean { authorityReads++; return false }
        }, this, Executor { it.run() }, { serviceCallbacks.addLast(it) },
            { invalidateCoordinator() }, { results.addLast(it) }, { token, reason -> discardCoordinator(token, reason) }, {})
        val coordinator: UnknownCaptureCoordinator = UnknownCaptureCoordinator(frameLock, frameExecutor, { it() },
            object : UnknownCaptureScopeReader {
                override fun runtime(): UnknownCaptureRuntimeScope {
                    authorityReads++
                    return UnknownCaptureRuntimeScope(WalkRuntimeEpoch("walk", 1L), foreground, closing, 4, 7L, geometryVersion, 9L, 3, .65f, null)
                }
                override fun withDepthAuthority(lease: UnknownCaptureProcessingLease,
                    check: (UnknownCaptureDepthAuthority) -> Boolean): Boolean {
                    onDepthAuthority()
                    lastLease = lease
                    kotlin.check(!underDepthLock); underDepthLock = true; depthOrder += "lock"
                    try { return check(UnknownCaptureDepthAuthority(latestFrameId, tracking) {
                        kotlin.check(underDepthLock); depthOrder += "source"; sourceCurrent
                    }) } finally { underDepthLock = false; depthOrder += "unlock" }
                }
                override fun ownsFrame(generation: Int, epoch: WalkRuntimeEpoch) = frameOwned
                override fun execution() = UnknownCaptureExecutionObservation(
                    admission == AuxiliaryInferenceAdmission.THERMAL_HOLD, admission)
                override fun metricOutputAllowsWork(expectedArGeneration: Long) = true
                override fun cameraProfile(): ApprovedCameraFrameQualityProfile? = if (allowSubmission)
                    ApprovedCameraFrameQualityProfile("test-only", .1, .2, 180.0, -90.0, 90.0, 800L) else null
                override fun powerSaveMode() = false
            }, this, object : UnknownCaptureObserver {
                override fun observeCamera(observation: CameraFrameQualityObservation) { cameraObservations++ }
                override fun projectTactile(bundle: TactileMaskCaptureBundle, atElapsedRealtimeNs: Long): List<TactileMaskSurfaceResult> = emptyList()
                override fun publishTactile(bundle: TactileMaskCaptureBundle, surfaces: List<TactileMaskSurfaceResult>,
                    publication: UnknownTactilePublication, decisionNs: Long,
                    admissionIsCurrent: () -> Boolean, outputIsCurrent: () -> Boolean) = false
                override fun cancelFeedbackForTrackPrefix(prefix: String) {}
                override fun retireTerminalFeedbackForTrackPrefix(prefix: String) {}
                override fun observeLoad(nowMs: Long, normal: Boolean, completion: RuntimeLoadCompletion) { loadCompletions += completion }
            }, services, if (throwingDiagnostics) RecognitionStageDiagnostics { _, _ -> error("private sentinel") } else RecognitionStageDiagnostics { generation, reason ->
                diagnostics.record(generation, reason)
                if (reason == RecognitionStageReason.SAM_SUBMIT_ATTEMPT) onSubmitAttempt()
            }, groupedSamPanel = { if (groupedOpen) kr.co.hanium.dreamup.walksafe.runtime.vision.advisory.GroupedSamPanel(7L) { true } else null },
            warningLog = { warningEvents.addLast(it) }) { primaryInFlight() }
        fun startService(): FastSamRuntimeService<UnknownRuntimeAttachment> {
            services.startForWalk(UnknownWalkingSource(Any(), Any(), "runtime", 1L, WalkRuntimeEpoch("walk", 1L)) { true }, { TwoModelRuntimeConfig("test", null, TwoModelRuntimeConfig.UNIFIED_MODEL_KEY,
                null, null, null, null) }, { RuntimeCandidate(RuntimeBackend.CPU, 1) })
            val service = requireNotNull(services.loadingService)
            service.start().get(3, TimeUnit.SECONDS)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (serviceCallbacks.isEmpty() && System.nanoTime() < deadline) Thread.yield()
            assertFalse("Expected the actual service readiness callback", serviceCallbacks.isEmpty())
            requireNotNull(serviceCallbacks.pollFirst())()
            assertSame(service, services.currentService)
            return service
        }
        private fun invalidateCoordinator() { coordinator.invalidateUnknownObjectObservations() }
        private fun discardCoordinator(token: FastSamFrameToken, reason: String) { coordinator.handleUnknownFrameDiscard(token, reason) }
        fun awaitResult(): FastSamResult<UnknownRuntimeAttachment> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while ((results.isEmpty() || services.currentService?.stats()?.inflight == true) && System.nanoTime() < deadline) Thread.yield()
            assertFalse("Expected a result from the actual submitted service frame", results.isEmpty())
            return requireNotNull(results.pollFirst())
        }
        fun leaseOf(result: FastSamResult<UnknownRuntimeAttachment>) = result.attachment.javaClass
            .getDeclaredField("captureLease").apply { isAccessible = true }.get(result.attachment) as
            kr.co.hanium.dreamup.walksafe.inference.tracking.UnknownMaterialPointCaptureLease
        fun queueCapture(service: FastSamRuntimeService<UnknownRuntimeAttachment>, at: Long): Pair<UnknownCaptureFrameInput, DepthFrameSnapshot> {
            val scene = UnknownMaterialPointTestScene()
            val token = scene.token(at, service.sessionEpoch, "7:$geometryVersion:40x32:q0")
            nowMs = token.capturedElapsedNs / 1_000_000L
            latestFrameId = token.frameId
            val y = ByteBuffer.wrap(ByteArray(40 * 32) { 77 })
            val chroma = ByteBuffer.wrap(ByteArray(20 * 16) { 128.toByte() })
            val owned = OwnedYuvFrame.copyOf(40, 32, y, chroma, chroma, 40, 1, 20, 1)
            val luma = requireNotNull(UnknownMaterialPointLumaCapture.copyFromLuma(token, 0,
                token.cpuImageTimestampNs, 40, 32, y, 40, 1))
            val epoch = WalkRuntimeEpoch("walk", 1L)
            val quality = CameraFrameQualityObservation(epoch, nowMs, true, .5, 0.0, null, 0.0)
            val input = UnknownCaptureFrameInput(owned, token.cpuImageTimestampNs, quality, 0, geometryVersion,
                UnknownCaptureLumaInput(service, luma), if (groupedOpen)
                    CameraImageTimestampEvidence(Any(), 1L, object : com.google.ar.core.Frame() {},
                        token.frameId, token.cpuImageTimestampNs) else null)
            val snapshot = DepthFrameSnapshot(token.frameId, null, null, null,
                cameraImageTimestampNs = token.cpuImageTimestampNs)
            val capture = UnknownCaptureProcessingLease(UnknownCameraSourceLease(Any(), 7L), token.frameId, nowMs, null)
            coordinator.scheduleUnknownDetectionIfDue(input, snapshot, token.frameId, nowMs, 4, epoch, capture) {
                evidenceCopies++
                UnknownCaptureEvidence(token.frameId, snapshot, null, MotionContext(), 0, capture, 9L)
            }
            return input to snapshot
        }
    }
}

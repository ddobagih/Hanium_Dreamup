package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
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
import kr.co.hanium.dreamup.walksafe.navigation.FrozenImageToDepthTransform
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.*
import org.junit.Test

/** Real lease/tracker/depth consumer. Controlled measured flow does not claim Android/native LK. */
class UnknownCaptureCoordinatorTest {
    @Test fun historicalSamCountOutlivesWarningLeaseButNotItsOriginalCaptureOrGeometry() {
        val f = Fixture(nativeEnabled = true, allowSubmission = true, exactCaptureProximity = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0)
            val result = f.awaitResult()
            val capturedAt = result.token.capturedElapsedNs / 1_000_000L
            f.nowMs = capturedAt + 2_200
            f.coordinator.consumeUnknownObjectResult(result)
            val display = requireNotNull(f.coordinator.historicalSamDisplay())
            assertEquals(capturedAt, display.capturedAtElapsedRealtimeMs)
            assertEquals(result.masks.size, display.maskCount)
            assertTrue(f.coordinator.freshUnknownFeedbackBatches(f.nowMs).isEmpty())
            assertTrue(f.postedRisk.isEmpty())

            f.nowMs = capturedAt + 2_500
            assertEquals(display, f.coordinator.historicalSamDisplay())
            ++f.geometryVersion
            assertNull(f.coordinator.historicalSamDisplay())
            --f.geometryVersion
            ++f.nowMs
            assertNull(f.coordinator.historicalSamDisplay())
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun freshDepthlessSamMaskRemainsVisibleButPublishesNoFeedbackOnReplayEither() {
        val f = Fixture(nativeEnabled = true, allowSubmission = true, measuredMask = true, exactCaptureProximity = true)
        val service = f.startService()
        try {
            f.queueCapture(service, 0, withDepth = false)
            val result = f.awaitResult()
            val captureAt = result.token.capturedElapsedNs / 1_000_000L
            f.nowMs = captureAt + 2_000
            f.coordinator.consumeUnknownObjectResult(result)
            assertEquals(result.masks.size, requireNotNull(f.coordinator.historicalSamDisplay()).maskCount)
            assertTrue(f.postedRisk.isEmpty())
            assertTrue(f.coordinator.freshUnknownFeedbackBatches(f.nowMs).isEmpty())
            f.coordinator.consumeUnknownObjectResult(result)
            assertTrue(f.postedRisk.isEmpty())
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun retainedOnlyDepthResultBeforeMainDispatchKeepsTheOriginalMeasuredWarningAndDeadline() {
        val f = Fixture(nativeEnabled = true, allowSubmission = true, measuredMask = true, regionalSurface = true)
        val service = f.startService()
        try {
            for (at in 0L..750L step 250L) {
                f.queueCapture(service, at)
                val result = f.awaitResult()
                f.nowMs += 50L
                f.coordinator.consumeUnknownObjectResult(result)
            }
            val original = f.coordinator.freshUnknownFeedbackBatches(f.nowMs).single()
            assertTrue(original.outputs.any { it.userFacing.messageLevel >= MessageLevel.CAUTION })
            assertTrue(f.postedRisk.isEmpty())
            f.queueCapture(service, 1_000L, depthAt = 750L)
            val repeated = f.awaitResult()
            f.nowMs += 50L
            f.coordinator.consumeUnknownObjectResult(repeated)
            val retained = f.coordinator.freshUnknownFeedbackBatches(f.nowMs).single()
            assertNotSame(original, retained)
            assertEquals(original.sourceFrameId, retained.sourceFrameId)
            assertEquals(original.validUntilElapsedRealtimeMs, retained.validUntilElapsedRealtimeMs)
            assertEquals(original.outputs.map { it.trackId }, retained.outputs.map { it.trackId })
            f.mainCallbacks.toList().forEach { it() }
            assertEquals(1, f.postedRisk.size)
            assertSame(original, f.postedRisk.single().first)
            assertTrue(f.postedRisk.single().second())
            f.nowMs = original.validUntilElapsedRealtimeMs + 1
            assertFalse(f.postedRisk.single().second())
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun completedMeasuredMaskEvaluatesWithoutAnotherFrameWhileOriginalScopeAndDeadlineOwnIt() {
        val f = Fixture(nativeEnabled = true, allowSubmission = true, measuredMask = true)
        val service = f.startService()
        try {
            var batch: UnknownObjectFeedbackBatch? = null
            for (at in 0L..2_000L step 250L) {
                f.queueCapture(service, at)
                val result = f.awaitResult()
                assertEquals(1, result.masks.size)
                f.nowMs += 100L
                f.coordinator.consumeUnknownObjectResult(result)
                f.coordinator.consumeUnknownObjectResult(result)
                batch = f.coordinator.freshUnknownFeedbackBatches(f.nowMs).firstOrNull { item ->
                    item.outputs.any { it.userFacing.messageLevel >= MessageLevel.CAUTION }
                }
                if (batch != null) break
            }
            val expected = requireNotNull(batch) { "A near, repeatedly measured source must qualify before testing delivery" }
            assertEquals("The newly completed original batch must be evaluated exactly once without a later camera frame",
                1, f.postedRisk.size)
            val posted = f.postedRisk.single()
            assertSame(expected, posted.first)
            assertTrue(posted.second())
            f.nowMs = expected.validUntilElapsedRealtimeMs
            assertTrue(posted.second())
            ++f.feedbackGeneration
            assertFalse(posted.second())
            --f.feedbackGeneration
            ++f.nowMs
            assertFalse(posted.second())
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
        f.depthOrder.clear(); f.nowMs = 901L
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
            assertTrue(f.coordinator.frameCopyInFlight)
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
            assertTrue(f.coordinator.frameCopyInFlight)
            assertEquals(2, f.evidenceCopies)
            f.tasks.removeAt(0).run() // retired queue drain
            f.tasks.removeAt(0).run() // exact old tracker reset
            assertTrue("Old callbacks must not clear the fresh copy reservation", f.coordinator.frameCopyInFlight)
            f.tasks.removeAt(0).run()
            assertFalse(f.coordinator.frameCopyInFlight)
            assertEquals(1, f.cameraObservations)
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun recoveryYieldsToHeatBeforeDispatchAndCanRetryAfterItsBoundedInterval() {
        verifyHotRecoveryBoundary(3_000L)
    }

    @Test fun shorterRecoveryIntervalStillYieldsToHeatAndWaitsTwoSeconds() {
        verifyHotRecoveryBoundary(2_000L)
    }

    private fun verifyHotRecoveryBoundary(intervalMs: Long) {
        val f = Fixture(nativeEnabled = true, queueFrames = true, allowSubmission = true,
            loadRecoveryIntervalMs = intervalMs)
        val service = f.startService()
        try {
            f.execution = UnknownCaptureExecutionObservation(false, AuxiliaryInferenceAdmission.LOAD_RECOVERY)
            f.queueCapture(service, 0L)
            assertTrue(f.coordinator.blocksPrimaryAdmission)
            f.execution = UnknownCaptureExecutionObservation(true, AuxiliaryInferenceAdmission.THERMAL_HOLD)
            f.tasks.removeAt(0).run()
            assertFalse(f.coordinator.blocksPrimaryAdmission)
            assertEquals(0L, service.stats().admitted)
            f.execution = UnknownCaptureExecutionObservation(false, AuxiliaryInferenceAdmission.LOAD_RECOVERY)
            f.queueCapture(service, intervalMs - 1L)
            f.tasks.removeAt(0).run()
            assertEquals(1, f.evidenceCopies)
            f.queueCapture(service, intervalMs)
            assertTrue(f.coordinator.blocksPrimaryAdmission)
            assertEquals(2, f.evidenceCopies)
        } finally { f.services.closeActiveForDetector(); service.releasedFuture().get(3, TimeUnit.SECONDS) }
    }

    @Test fun aRetiredRecoveryStillBlocksPrimaryUntilItsDispatchedConsumerDrains() {
        val f = Fixture(nativeEnabled = true, queueFrames = true, allowSubmission = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.beforeNativeReturn = { entered.countDown(); assertTrue(release.await(3, TimeUnit.SECONDS)) }
        val service = f.startService()
        try {
            f.execution = UnknownCaptureExecutionObservation(false, AuxiliaryInferenceAdmission.LOAD_RECOVERY)
            f.queueCapture(service, 0L)
            f.tasks.removeAt(0).run()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            f.coordinator.invalidateUnknownObjectObservations()
            assertFalse(f.coordinator.frameCopyInFlight)
            assertTrue(f.coordinator.blocksPrimaryAdmission)
            val drained = service.consumerIdleFuture()
            assertFalse(drained.isDone)
            release.countDown()
            drained.get(3, TimeUnit.SECONDS)
            assertFalse(f.coordinator.blocksPrimaryAdmission)
            assertEquals(0L, service.stats().cpuPostCompleted)
        } finally {
            release.countDown()
            f.services.closeActiveForDetector()
            service.releasedFuture().get(3, TimeUnit.SECONDS)
        }
    }

    private class Fixture(private val nativeEnabled: Boolean = false, queueFrames: Boolean = false,
        private val allowSubmission: Boolean = false, private val measuredMask: Boolean = false,
        private val regionalSurface: Boolean = false,
        private val exactCaptureProximity: Boolean = false,
        private val loadRecoveryIntervalMs: Long = 3_000L,
    ) : UnknownCaptureClock {
        var nowMs = 100_100L
        var authorityReads = 0
        var factoryReads = 0
        var tracking = true
        var sourceCurrent = true
        var underDepthLock = false
        var lastLease: UnknownCaptureProcessingLease? = null
        var latestFrameId = 10L
        var evidenceCopies = 0
        var cameraObservations = 0
        var geometryVersion = 2L
        var feedbackGeneration = 3
        val postedRisk = mutableListOf<Pair<UnknownObjectFeedbackBatch, () -> Boolean>>()
        var execution = UnknownCaptureExecutionObservation(false)
        var beforeNativeReturn: (() -> Unit)? = null
        val mainCallbacks = mutableListOf<() -> Unit>()
        val tasks = mutableListOf<Runnable>()
        private val results = ConcurrentLinkedDeque<FastSamResult<UnknownRuntimeAttachment>>()
        val loadCompletions = mutableListOf<RuntimeLoadCompletion>()
        private val frameExecutor = Executor { if (queueFrames) tasks += it else it.run() }
        private val native = UnknownRuntimeServiceTestFactory().also { factory ->
            factory.nativeOutputs = java.util.function.Consumer { planes ->
                beforeNativeReturn?.invoke()
                if (!measuredMask) return@Consumer
                // One central decoder proposal with a solid measured surface in a 40×32 camera.
                val anchors = FastSamModelContract.DETECTION_FLOATS / 37
                val box = if (regionalSurface) listOf(.425f, .5f, .45f, .6f) else listOf(.5f, .5f, .5f, .4f)
                (box + listOf(.99f, 1f)).forEachIndexed { index, value ->
                    planes[0][index * anchors] = value
                }
                for (cell in planes[1].indices step 32) planes[1][cell] = 1f
            }
        }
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
            { invalidateCoordinator() }, { results.addLast(it) }, { token, reason -> discardCoordinator(token, reason) }, {},
            exactCaptureProximity = exactCaptureProximity)
        val coordinator: UnknownCaptureCoordinator = UnknownCaptureCoordinator(Any(), frameExecutor,
            { if (regionalSurface) mainCallbacks += it else it() },
            object : UnknownCaptureScopeReader {
                override fun runtime(): UnknownCaptureRuntimeScope {
                    authorityReads++
                    return UnknownCaptureRuntimeScope(WalkRuntimeEpoch("walk", 1L), true, false, 4, 7L,
                        geometryVersion, 9L, feedbackGeneration, .65f, null)
                }
                override fun withDepthAuthority(lease: UnknownCaptureProcessingLease,
                    check: (UnknownCaptureDepthAuthority) -> Boolean): Boolean {
                    lastLease = lease
                    kotlin.check(!underDepthLock); underDepthLock = true; depthOrder += "lock"
                    try { return check(UnknownCaptureDepthAuthority(latestFrameId, tracking) {
                        kotlin.check(underDepthLock); depthOrder += "source"; sourceCurrent
                    }) } finally { underDepthLock = false; depthOrder += "unlock" }
                }
                override fun ownsFrame(generation: Int, epoch: WalkRuntimeEpoch) = true
                override fun execution() = this@Fixture.execution
                override fun metricOutputAllowsWork(expectedArGeneration: Long) = true
                override fun cameraProfile(): ApprovedCameraFrameQualityProfile? = if (allowSubmission)
                    ApprovedCameraFrameQualityProfile("test-only", .1, .2, 180.0, -90.0, 90.0, 800L) else null
                override fun powerSaveMode() = false
            }, this, object : UnknownCaptureObserver {
                override fun observeCamera(observation: CameraFrameQualityObservation) { cameraObservations++ }
                override fun evaluateCompletedRisk(batch: UnknownObjectFeedbackBatch, feedbackGeneration: Int,
                    arGeneration: Long, sourceIsCurrent: () -> Boolean) { postedRisk += batch to sourceIsCurrent }
                override fun projectTactile(bundle: TactileMaskCaptureBundle, atElapsedRealtimeNs: Long): List<TactileMaskSurfaceResult> = emptyList()
                override fun publishTactile(bundle: TactileMaskCaptureBundle, surfaces: List<TactileMaskSurfaceResult>,
                    publication: UnknownTactilePublication, decisionNs: Long,
                    admissionIsCurrent: () -> Boolean, outputIsCurrent: () -> Boolean) = false
                override fun cancelFeedbackForTrackPrefix(prefix: String) {}
                override fun retireTerminalFeedbackForTrackPrefix(prefix: String) {}
                override fun observeLoad(nowMs: Long, normal: Boolean, completion: RuntimeLoadCompletion) { loadCompletions += completion }
            }, services, exactCaptureProximity = exactCaptureProximity, loadRecoveryIntervalMs = loadRecoveryIntervalMs) { false }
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
        fun queueCapture(service: FastSamRuntimeService<UnknownRuntimeAttachment>, at: Long, depthAt: Long = at,
            withDepth: Boolean = measuredMask) {
            val width = if (regionalSurface) 100 else 40
            val height = if (regionalSurface) 100 else 32
            val scene = UnknownMaterialPointTestScene(width = width, height = height)
            val token = scene.token(at, service.sessionEpoch, "7:2:${width}x${height}:q0")
            val rawTimestamp = scene.token(depthAt).cpuImageTimestampNs
            nowMs = token.capturedElapsedNs / 1_000_000L
            latestFrameId = token.frameId
            val y = ByteBuffer.wrap(ByteArray(width * height) { 77 })
            val chroma = ByteBuffer.wrap(ByteArray(width * height / 4) { 128.toByte() })
            val owned = OwnedYuvFrame.copyOf(width, height, y, chroma, chroma, width, 1, width / 2, 1)
            val luma = requireNotNull(UnknownMaterialPointLumaCapture.copyFromLuma(token, 0,
                token.cpuImageTimestampNs, width, height, y, width, 1))
            val epoch = WalkRuntimeEpoch("walk", 1L)
            val quality = CameraFrameQualityObservation(epoch, nowMs, true, .5, 0.0, null, 0.0)
            val input = UnknownCaptureFrameInput(owned, token.cpuImageTimestampNs, quality, 0, 2L,
                UnknownCaptureLumaInput(service, luma), null)
            val snapshot = DepthFrameSnapshot(token.frameId,
                if (withDepth) DepthImage16(width, height, IntArray(width * height) { pos ->
                    if (!regionalSurface) 1_100 else if (pos % width in 42..57 && pos / width in 40 until 60) 1_000 else 8_000
                }) else null,
                if (withDepth) ConfidenceImage8(width, height, ByteArray(width * height) { -1 }) else null, null,
                rawDepthTimestampNs = rawTimestamp.takeIf { withDepth },
                rawConfidenceTimestampNs = rawTimestamp.takeIf { withDepth },
                cameraImageTimestampNs = token.cpuImageTimestampNs,
                cameraPoseEvidence = if (withDepth) CameraPoseEvidence(7L, token.frameId / 1_000_000L,
                    0f, 1.5f, 0f, 0f, 0f, -1f, CameraImageProjection(width, height, width * .8f, height.toFloat(), width / 2f, height / 2f,
                        1f, 0f, 0f, 0f, 1f, 0f), gravityUpInAnchor = Vec3(0f, 1f, 0f)) else null)
            val mapper = if (withDepth) FrozenImageToTextureCoordinateMapper(token.frameId,
                requireNotNull(FrozenImageToDepthTransform.create(token.frameId,
                    listOf(Point2(0f, 0f), Point2(1f, 0f), Point2(0f, 1f), Point2(1f, 1f)), Point2(.5f, .5f))),
                ImageSize(width, height)) else null
            val capture = UnknownCaptureProcessingLease(UnknownCameraSourceLease(Any(), 7L), token.frameId, nowMs, null)
            coordinator.scheduleUnknownDetectionIfDue(input, snapshot, token.frameId, nowMs, 4, epoch, capture) {
                evidenceCopies++
                UnknownCaptureEvidence(token.frameId, snapshot, mapper, MotionContext(), 0, capture, 9L)
            }
        }
    }
}

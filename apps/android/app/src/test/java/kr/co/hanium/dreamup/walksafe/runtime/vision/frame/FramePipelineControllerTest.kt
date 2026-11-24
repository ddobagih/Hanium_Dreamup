package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import android.media.CameraTimestampTestImage
import android.media.FramePipelineTestImage
import android.media.Image
import com.google.ar.core.*
import com.google.ar.core.CameraIntrinsics
import java.nio.ByteBuffer
import kr.co.hanium.dreamup.walksafe.MetadataCaptureLogEntry
import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.device.CameraFrameQualityObservation
import kr.co.hanium.dreamup.walksafe.device.DeviceGateState
import kr.co.hanium.dreamup.walksafe.feedback.TactileDotReferenceDeliveryOwner
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.DEMO_MEASURED_WARNING_MAX_AGE_MS
import kr.co.hanium.dreamup.walksafe.feedback.DEMO_RECOGNITION_WARNING_MESSAGE
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackAction
import kr.co.hanium.dreamup.walksafe.feedback.FeedbackPolicyConfig
import kr.co.hanium.dreamup.walksafe.feedback.PROXIMITY_WARNING_MESSAGE
import kr.co.hanium.dreamup.walksafe.feedback.delivery.FeedbackRejectionProducerScope
import kr.co.hanium.dreamup.walksafe.inference.tracking.*
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.UnknownRuntimeAttachment
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.*
import org.junit.Test

/** Real frame pipeline/provider/tracker/coordinator, with SDK and external owner ports doubled. */
class FramePipelineControllerTest {
    @Test fun constructionDoesNotReadAnOwnerSdkFrameOrClock() {
        val f = Fixture()
        assertTrue(f.trace.isEmpty())
        assertEquals(0, f.frame.timestampReads)
    }

    @Test fun startupRejectionDoesNotRenewRuntimeEvidenceOrScheduleDetectors() {
        val f = Fixture(); f.startup = false
        f.draw()
        assertTrue(f.trace.contains("revoke"))
        assertFalse(f.trace.contains("metric"))
        assertFalse(f.trace.contains("unknown"))
        assertFalse(f.trace.contains("primary"))
        assertEquals(1, f.frame.rgb.closes)
    }

    @Test fun missingWalkEpochRevokesOutputWithoutClaimingTheCameraFrame() {
        val f = Fixture(); f.epochPresent = false
        f.draw()
        assertTrue(f.trace.contains("revoke"))
        assertFalse(f.trace.contains("metric"))
        f.epochPresent = true; f.frame.rgb = FramePipelineTestImage(900_000_000L)
        f.draw()
        assertTrue(f.trace.contains("primary"))
    }

    @Test fun repeatedSourceStillChecksMetricLossButCannotRenewDetectionOrMetadata() {
        val f = Fixture(); f.draw()
        val first = f.trace.count { it == "metadata" }
        f.trace.clear(); f.frame.rgb = FramePipelineTestImage(900_000_000L)
        f.draw()
        assertTrue(f.trace.contains("metric"))
        assertFalse(f.trace.contains("fps"))
        assertFalse(f.trace.contains("unknown"))
        assertFalse(f.trace.contains("primary"))
        assertEquals(1, first)
        assertFalse(f.trace.contains("metadata"))
    }

    @Test fun metricRetirementIsCheckedBeforeReadingTheDuplicateAdmissionTimestamp() {
        val f = Fixture(); f.onMetric = { f.current = false; f.frame.rejectTimestamp = true }
        f.draw()
        assertFalse(f.trace.contains("fps"))
        assertFalse(f.trace.contains("primary"))
        assertFalse(f.trace.contains("metadata"))
    }

    @Test fun unknownAndPrimaryReceiveTheOriginalSameClosedImageAndCaptureTimes() {
        val f = Fixture(); f.draw()
        assertTrue(f.trace.indexOf("metric") < f.trace.indexOf("unknown"))
        assertTrue(f.trace.indexOf("unknown") < f.trace.indexOf("primary"))
        assertSame(f.frame, f.unknownNative)
        assertSame(f.frame, f.primaryNative)
        assertSame(f.unknownInput, f.primaryInput)
        assertSame(f.unknownSnapshot, f.primarySnapshot)
        assertEquals(1_000L, f.primaryTimestampMs)
        assertEquals(7_000L, f.primaryWallMs)
        assertEquals(100_000L, f.primaryReceiptMs)
        assertEquals(1, f.frame.rgb.closes)
    }

    @Test fun lostVisualReadinessRecordsFailureButDoesNotEvaluateTactileOrPublishRisk() {
        val f = Fixture(); f.visual = false; f.cameraVisible = false
        f.draw()
        assertTrue(f.trace.contains("acquisition"))
        assertFalse(f.trace.contains("frozen"))
        assertFalse(f.trace.contains("coordinator"))
        assertFalse(f.trace.contains("consume"))
        assertFalse(f.trace.contains("report"))
    }

    @Test fun staleConsumedResultCannotReachOverlayTelemetryReportOrFeedback() {
        val f = Fixture(); f.onSource = { f.current = false }
        f.draw()
        assertTrue(f.trace.contains("consume"))
        assertFalse(f.trace.contains("crosswalk"))
        assertFalse(f.trace.contains("metadata"))
        assertFalse(f.trace.contains("report"))
        assertFalse(f.trace.contains("dispatch"))
    }

    @Test fun guidanceShowsFreshNamedResultWithoutTrackedGeometryOrTactileReceipt() {
        val f = Fixture(); f.recognitionGeneration = 1L; f.frame.tracking = true
        f.publishNamedDetection(); f.rejectTactile = true; f.draw()
        assertTrue(f.trace.contains("consume"))
        assertFalse(f.trace.contains("dispatch"))
        f.frame.rejectTimestamp = true; f.drainUi()
        val display = f.recognitionDisplay ?: throw AssertionError("Guidance never published the fresh named result")
        assertEquals(1, display.count)
        assertEquals(1, display.visibleItems(100_000L).size)
        assertEquals(listOf(RecognitionStageReason.DISPLAY_UI_DELIVERED), f.displayCounters)
        val item = display.items.single()
        assertEquals(99_900L, item.capturedAtMs)
        assertTrue(item.label(100_000L).contains("거리 미확인"))
        assertNull(item.distanceM)
        val box = requireNotNull(item.rect)
        assertEquals(.2f, box.x, .001f)
        assertEquals(.8f, box.width, .001f)
        assertTrue(display.visibleItems(101_101L).isEmpty())
    }

    @Test fun guidanceDistinguishesWaitingFromAnAdmittedEmptyInference() {
        val waiting = Fixture().apply { recognitionGeneration = 1L; frame.tracking = true; rejectTactile = true }
        waiting.draw(); waiting.drainUi()
        assertNull(requireNotNull(waiting.recognitionDisplay).count)
        assertTrue(requireNotNull(waiting.recognitionDisplay).items.isEmpty())
        assertFalse(waiting.trace.contains("dispatch"))
        val completed = Fixture().apply { recognitionGeneration = 1L; frame.tracking = true; rejectTactile = true }
        completed.publishNamedDetection(empty = true); completed.draw(); completed.drainUi()
        assertEquals(0, requireNotNull(completed.recognitionDisplay).count)
        assertTrue(requireNotNull(completed.recognitionDisplay).items.isEmpty())
        assertFalse(completed.trace.contains("dispatch"))
    }

    @Test fun guidanceShowsNamedResultWhenTactileAcceptsButTrackerHasNoGeometry() {
        val f = Fixture(); f.recognitionGeneration = 1L; f.frame.tracking = true
        f.publishNamedDetection(); f.draw(); f.drainUi()
        assertTrue(f.trace.contains("dispatch"))
        val display = requireNotNull(f.recognitionDisplay)
        assertEquals(1, display.count)
        assertNotNull(display.items.single().rect)
        assertNull(display.items.single().distanceM)
    }

    @Test fun guidanceUsesExactCapturedFullDepthEvenWithoutTrackedGeometry() {
        for (reject in listOf(false, true)) {
            val f = Fixture().apply {
                recognitionGeneration = 1L; frame.tracking = true; rejectTactile = reject
            }
            f.publishNamedDetection(withFullDepth = true)
            f.draw(); f.drainUi()
            val display = requireNotNull(f.recognitionDisplay)
            val item = display.items.single()
            assertNotNull(item.rect)
            assertEquals(2f, requireNotNull(item.distanceM), .01f)
            assertTrue(item.label(100_000L).contains("촬영 당시 거리(Full 추정) 2.00m · 현재 경고 판단 아님"))
            assertEquals(100_700L, item.distanceUntilMs)
            assertTrue(item.label(100_701L).contains("거리 미확인"))
            assertTrue(f.dispatched?.guidance?.outputs.orEmpty().isEmpty())
            assertEquals(!reject, f.trace.contains("dispatch"))
        }
    }

    @Test fun exactYoloCaptureCanWarnAtTwoSecondsWithoutOpticalFlowOrFreshReportEvidence() {
        val f = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            metadataStaleReason = "source_age>800ms"
            publishNamedDetection(capturedAt = 98_000L, withFullDepth = true, wallAge = 2_000L)
        }
        f.draw()
        val output = requireNotNull(f.dispatched).guidance.outputs.single()
        assertEquals(2f, requireNotNull(output.riskDistanceM), .01f)
        assertEquals(98_000L, output.sourceObservedAtElapsedRealtimeMs)
        assertEquals(100_000L, output.sourceValidUntilElapsedRealtimeMs)
        assertFalse(f.dispatchedStale)
        assertEquals(PROXIMITY_WARNING_MESSAGE, f.dispatchedAction?.message)
        assertNull(f.report?.automaticOutput)
        assertTrue(f.warningEvents.any { "index=0 class=person class_id=-" in it &&
            "depth_confidence=${output.confidence.finalScore} " in it && "reason=PROXIMITY_CANDIDATE" in it })

        val expired = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            publishNamedDetection(capturedAt = 97_999L, withFullDepth = true, wallAge = 2_001L)
        }
        expired.draw()
        assertTrue(requireNotNull(expired.dispatched).guidance.outputs.isEmpty())
        assertNull(expired.dispatchedAction)
        assertTrue(expired.warningEvents.any { "index=0 class=person class_id=-" in it &&
            "depth_confidence=-" in it && "reason=CAPTURE_EXPIRED" in it })
    }

    @Test fun exactYoloKeepsCentralWarningsUnlessTheMeasuredBoxClearsTheWalkingCorridor() {
        org.junit.Assume.assumeTrue(kr.co.hanium.dreamup.walksafe.BuildConfig.NO_DEVICE_CHECK)
        val ahead = Vec3(0f, 0f, 1f)
        val diagonal = Vec3(.7071f, 0f, .7071f)
        val narrow = RectNorm(.43f, .2f, .14f, .5f)
        val protrudes = RectNorm(.35f, .2f, .43f, .5f)
        for ((travel, box, allowed) in listOf(
            Triple(null, narrow, true), Triple(ahead, narrow, true),
            Triple(diagonal, narrow, false), Triple(diagonal, protrudes, true),
        )) {
            val f = Fixture(exactCaptureProximity = true).apply {
                frame.tracking = true
                publishNamedDetection(box = box, withRawDepth = true, measuredTravel = travel)
            }
            f.draw()
            assertEquals("travel=$travel box=$box", allowed, f.dispatchedAction?.message == PROXIMITY_WARNING_MESSAGE)
            assertEquals(!allowed, f.warningEvents.any { "reason=OUTSIDE_MEASURED_WALKING_CORRIDOR" in it })
        }
    }

    @Test fun yoloDepthFromAnotherGeometryAndUnmeasuredObjectsCannotJoinWarnings() {
        val foreign = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            publishNamedDetection(geometryVersion = 1L, withFullDepth = true)
        }
        foreign.draw()
        assertTrue(requireNotNull(foreign.dispatched).guidance.outputs.isEmpty())
        assertTrue(foreign.warningEvents.any { "reason=CAPTURE_IDENTITY_MISMATCH" in it })
        val missing = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            publishNamedDetection(withFullDepth = false)
        }
        missing.draw()
        assertTrue(requireNotNull(missing.dispatched).guidance.outputs.isEmpty())
        assertTrue(missing.warningEvents.any { "reason=DEPTH_MAPPER_UNAVAILABLE" in it })
    }

    @Test fun unmeasuredTrackUsesItsOwnOriginalGeometryAndLiveMeasurementTakesPriority() {
        val f = Fixture()
        f.publishNamedDetection(withFullDepth = true)
        val snapshot = f.synthesis.detectionSnapshot
        val evidence = requireNotNull(snapshot.frameEvidence)
        val source = VisualFrameKey(7L, evidence.frameId, 890_000_000L, 99_900L, 0L)
        val target = VisualFrameKey(7L, f.frame.timeNs, 999_000_000L, 100_000L, 0L)
        val origin = evidence.copy(visualFrameKey = source)
        val owned = snapshot.copy(frameEvidence = origin)
        val original = owned.detections.single()
        val tracked = original.copy(bboxNorm = original.bboxNorm.copy(x = .4f))
        val currentKey = target.frameId
        val transform = requireNotNull(FrozenImageToDepthTransform.create(currentKey,
            listOf(Point2(0f, 0f), Point2(1f, 0f), Point2(0f, 1f), Point2(1f, 1f)), Point2(.5f, .5f)))
        val currentEvidence = origin.copy(frameId = currentKey, frameTimestampMs = 1_000L,
            depthSnapshot = DepthFrameSnapshot(currentKey, null, null, null, cameraImageTimestampNs = target.cameraTimestampNs),
            depthMapper = FrozenImageToTextureCoordinateMapper(currentKey, transform, ImageSize(100, 100)),
            tactileContext = origin.tactileContext.copy(captureFrameId = currentKey), visualFrameKey = target)
        val tracking = VisualTrackingResult(source, target, listOf(VisualTrackingObservation(
            sourceIndex = 0, detectorSourceKey = source, trackedTargetKey = target, status = VisualTrackingStatus.TRACKED,
            geometry = tracked, trackingQuality = .8f, failure = null, translationNorm = Point2(.3f, 0f),
            originalFeatureCount = 8, survivingFeatureCount = 8, residualPx = 0f, polygonConstrained = false,
        )), VisualTrackingMetrics(0L, 1, 0L, false, 2, 0))
        val current = requireNotNull(CurrentTrackedFrameEvidence.fromTrackingResult(owned, tracking, currentEvidence, 100_000L))
        val frozen = f.tactile.prepareFrozen(owned, 7_000L, 1_000L, 100_000L) { capture, detections ->
            f.synthesis.processFrozenDepth(owned, capture, detections, 4, f.epoch)
        }.frame
        val historical = frozen.guidance.outputs.single()
        val live = historical.copy(frameId = currentKey, timestampMs = 1_000L, bboxNorm = tracked.bboxNorm,
            depthObservedAtMs = 1_000L, sourceObservedAtElapsedRealtimeMs = 100_000L, riskDistanceM = 1.5f)
        fun display(output: TrackedObjectDepth) = ArFrameGeometryFreezer({ 100_000L }, { ImageSize(2, 2) }, { "" })
            .recognitionFrame(f.frame, owned, frozen, current, listOf(output), 2, 2, 99_900L, true).items.single()
        val fallback = display(live.copy(depthAvailability = DepthAvailability.UNAVAILABLE, riskDistanceM = null))
        assertEquals(.2f, requireNotNull(fallback.rect).x, .001f)
        assertTrue(fallback.label(100_000L).contains("촬영 당시"))
        val preferred = display(live)
        assertEquals(.8f, requireNotNull(preferred.rect).x, .001f)
        assertTrue(preferred.label(100_000L).contains("판단 거리(Full 추정) 1.50m"))
        assertFalse(preferred.label(100_000L).contains("촬영 당시"))
    }

    @Test fun peripheralRecognitionWithoutReliableDistanceNeverReservesSpeech() {
        val f = Fixture()
        f.publishNamedDetection(withFullDepth = true)
        val original = f.synthesis.detectionSnapshot
        val evidence = requireNotNull(original.frameEvidence)
        val availableDepth = f.tactile.prepareFrozen(original, 7_000L, 1_000L, 100_000L) { capture, detections ->
            f.synthesis.processFrozenDepth(original, capture, detections, 4, f.epoch)
        }.frame.guidance.outputs.single()
        val visual = DepthlessVisualObstacleAdvisory()
        val lease = Any()
        fun observe(at: Long, age: Long = 100L, measured: Boolean = false, confidence: Float = .9f) :
            kr.co.hanium.dreamup.walksafe.feedback.NonMetricObstacleAdvisoryAction? {
            val id = at * 1_000_000L
            val now = at + age
            val current = now * 1_000_000L
            val snapshot = original.copy(detections = listOf(DetectionCandidate("chair", confidence, RectNorm(.01f, .01f, .1f, .1f))),
                identity = AndroidDetectionSnapshotFrameIdentity(id, at), capturedAtElapsedRealtimeMs = at,
                frameEvidence = evidence.copy(frameId = id, frameTimestampMs = at))
            val depth = availableDepth.copy(frameId = current, timestampMs = now, depthObservedAtMs = now,
                sourceDetectionIndex = 0, sourceObservedAtElapsedRealtimeMs = now,
                sourceValidUntilElapsedRealtimeMs = now + 800L, riskDistanceM = if (measured) 5f else null,
                confidence = availableDepth.confidence.copy(hardGate = 0f))
            return visual.observe(FramePresentationScope(4, f.epoch, lease, 2L, now, current, true),
                0L, snapshot, listOf(depth), now)
        }
        // Supersedes the previous recognition-only speech contract: no distance means no warning.
        assertNull(observe(1_000, age = 1_400L, confidence = .30f))
        assertNull(observe(1_000))
        assertNull(observe(2_000, measured = true))
        assertNull(observe(3_000, age = 2_001))
    }

    @Test fun missingSnapshotDeliversWaitingFrameWithoutClaimingEmptyDetection() {
        val f = Fixture(); f.recognitionGeneration = 1L; f.frame.tracking = true
        f.draw(); f.drainUi()
        assertNull(requireNotNull(f.recognitionDisplay).count)
        assertEquals(listOf(RecognitionStageReason.DISPLAY_SNAPSHOT_MISSING,
            RecognitionStageReason.DISPLAY_UI_DELIVERED), f.displayCounters)
    }

    @Test fun guidanceDoesNotPresentStaleFutureOrForeignGeometryDetections() {
        for ((at, geometry) in listOf(98_799L to 0L, 100_001L to 0L, 99_900L to 1L)) {
            val f = Fixture(); f.recognitionGeneration = 1L; f.frame.tracking = true
            f.publishNamedDetection(at, geometry); f.draw(); f.drainUi()
            val display = requireNotNull(f.recognitionDisplay)
            assertNull(display.count)
            assertTrue(display.items.isEmpty())
            assertEquals(listOf(if (geometry == 0L) RecognitionStageReason.DISPLAY_SNAPSHOT_STALE
                else RecognitionStageReason.DISPLAY_SNAPSHOT_BINDING, RecognitionStageReason.DISPLAY_UI_DELIVERED), f.displayCounters)
        }
    }

    @Test fun guidanceShowsAnInformationalLabelWithoutDrawingAnInvalidBox() {
        val f = Fixture(); f.recognitionGeneration = 1L; f.frame.tracking = true
        f.publishNamedDetection(box = RectNorm(1f, .1f, .2f, .5f)); f.draw(); f.drainUi()
        val display = requireNotNull(f.recognitionDisplay)
        assertEquals(1, display.count)
        assertNull(display.items.single().rect)
        assertNull(display.items.single().distanceM)
    }

    @Test fun guidancePublishesNothingAfterFrameOwnerRetires() {
        val f = Fixture(); f.recognitionGeneration = 1L; f.frame.tracking = true
        f.publishNamedDetection(); f.draw(); f.current = false; f.drainUi()
        assertNull(f.recognitionDisplay)
        assertEquals(listOf(RecognitionStageReason.DISPLAY_UI_REJECTED), f.displayCounters)
    }

    @Test fun metricPublicationKeepsMetadataTelemetryReportAndFeedbackOrder() {
        val f = Fixture(); f.draw()
        val steps = listOf("metadata", "upload", "gate", "location", "heartbeat", "telemetry", "report", "remember", "dispatch", "dot")
        val positions = steps.map { f.trace.indexOf(it) }
        assertTrue("Missing steps: ${f.trace}", positions.all { it >= 0 })
        assertTrue("Changed publication order: ${f.trace}", positions.zipWithNext().all { (a,b) -> a < b })
        assertSame(f.result, f.remembered)
        assertSame(f.result, f.dispatched)
        assertSame(f.receipt, f.dispatchedReceipt)
        assertSame(f.sourceOwner, f.dotOwner)
        assertEquals(f.epoch, requireNotNull(f.report).epoch)
        assertSame(f.primarySnapshot, f.audit?.depth)
    }

    @Test fun reportRejectionTerminatesDeliveryWithoutDiscardingTheOriginalMetadata() {
        val f = Fixture(); f.reportAllowed = false; f.draw()
        assertTrue(f.trace.contains("metadata"))
        assertTrue(f.trace.contains("report"))
        assertFalse(f.trace.contains("remember"))
        assertFalse(f.trace.contains("dispatch"))
        assertFalse(f.trace.contains("dot"))
    }

    @Test fun lossAfterReportPublicationStopsFeedbackDelivery() {
        val f = Fixture(); f.onReport = { f.metric = false }; f.draw()
        assertTrue(f.trace.contains("report"))
        assertFalse(f.trace.contains("remember"))
        assertFalse(f.trace.contains("dispatch"))
    }

    @Test fun depthGapUsesQualitativeDeliveryWithoutMetricReportAndKeepsOriginalFrameScalarForLateUi() {
        val f = Fixture(); f.metric = false; f.cameraVisible = true; f.frame.tracking = true; f.draw()
        assertFalse(f.trace.contains("frozen"))
        assertFalse(f.trace.contains("metadata"))
        assertFalse(f.trace.contains("report"))
        assertTrue(f.qualitativeMode)
        assertTrue(f.trace.contains("dispatch"))
        assertEquals(f.remembered, f.dispatched)
        assertNotSame(f.remembered, f.dispatched)
        val original = f.frame.timeNs
        f.frame.timeNs = 9_000_000_000L; f.frame.rejectTimestamp = true
        f.drainUi()
        assertTrue(f.cameraStatus.contains("Depth 일시 공백"))
        assertEquals(original, f.lastVisualTimestamp)
    }

    @Test fun normalStatusReadsLiveGateTextOnlyAfterItsQueuedCurrentnessFence() {
        val f = Fixture(); f.draw()
        assertEquals(0, f.gateTextReads)
        f.frame.rejectTimestamp = true; f.drainUi()
        assertEquals(1, f.gateTextReads)
        val other = Fixture(); other.draw(); other.current = false; other.drainUi()
        assertEquals(0, other.gateTextReads)
    }

    private class Fixture(private val exactCaptureProximity: Boolean = false) {
        val trace = mutableListOf<String>(); val ui = ArrayDeque<() -> Unit>()
        val epoch = WalkRuntimeEpoch("walk", 7L); val lease = Any(); val receipt = Any(); val lock = Any()
        var current = true; var metric = true; var visual = true; var startup = true; var epochPresent = true
        var cameraVisible = false; var reportAllowed = true; var onMetric: () -> Unit = {}; var onSource: () -> Unit = {}; var onReport: () -> Unit = {}
        val displayCounters = mutableListOf<RecognitionStageReason>()
        val warningEvents = mutableListOf<String>()
        var metadataStaleReason: String? = null
        var dispatchedStale = false
        var dispatchedAction: FeedbackAction? = null
        val displaySink = RecognitionStageDiagnostics { _, reason -> displayCounters += reason }
        var recognitionGeneration: Long? = null
        var recognitionDisplay: kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay.Frame? = null
        var rejectTactile = false
        var gateTextReads = 0; var lastVisualTimestamp: Long? = null
        var unknownNative: Frame? = null; var primaryNative: Frame? = null
        var unknownInput: FrameRecognitionInput? = null; var primaryInput: FrameRecognitionInput? = null
        var unknownSnapshot: DepthFrameSnapshot? = null; var primarySnapshot: DepthFrameSnapshot? = null
        var primaryTimestampMs = 0L; var primaryWallMs = 0L; var primaryReceiptMs = 0L
        var sourceOwner: TactileDotReferenceDeliveryOwner? = null; var dotOwner: TactileDotReferenceDeliveryOwner? = null
        var result: TactileSnapshotFrameResult? = null; var remembered: TactileSnapshotFrameResult? = null
        var dispatched: TactileSnapshotFrameResult? = null; var dispatchedReceipt: Any? = null; var qualitativeMode = false
        var report: FrameReportPublication? = null; var audit: FrameCaptureAudit? = null
        var cameraStatus = ""; var statusLabel = ""; var detail = ""; var statusOwner = Any()
        val frame = FakeFrame()
        val session = object : Session() {
            override fun update(): Frame { trace += "update"; return frame }
            override fun <T: Trackable> getAllTrackables(type: Class<T>): Collection<T> = emptyList()
            override fun createAnchor(pose: Pose): Anchor = object : Anchor() {
                override fun getPose() = pose
                override fun getTrackingState() = TrackingState.TRACKING
                override fun detach() {}
            }
        }
        val provider = ArCoreFrameProvider(session)
        val clock = object : ArFrameClock {
            override fun elapsedRealtimeMs(): Long { trace += "clock"; return 100_000L }
            override fun wallClockMs(): Long { trace += "wall"; return 7_000L }
        }
        val recognition = ArFrameRecognitionCapture(lock, object : FrameRecognitionAuthority {
            override fun obstacleFeatureEnabled() = true
            override fun ownsFrame(generation: Int, epoch: WalkRuntimeEpoch) = current
            override fun detectorAvailable() = true
            override fun geometryVersion() = 0L
            override fun unknownService(): FastSamRuntimeService<UnknownRuntimeAttachment>? = null
            override fun cameraQualityObservation(epoch: WalkRuntimeEpoch, observedAtElapsedRealtimeMs: Long, frameAvailable: Boolean,
                width: Int, height: Int, yPlaneBuffer: ByteBuffer?, yPlaneRowStride: Int?, yPlanePixelStride: Int?) =
                CameraFrameQualityObservation(epoch, observedAtElapsedRealtimeMs, frameAvailable, .5, 0.0, null, null)
        }, false, clock::elapsedRealtimeMs, {})
        val synthesis = FrameSynthesisController(lock, object : FrameSynthesisAuthority {
            override fun ownsFrame(generation: Int, epoch: WalkRuntimeEpoch): Boolean { assertTrue(Thread.holdsLock(lock)); return current }
            override fun userStepLengthM() = .65f
            override fun retireUnstartedFeedback(trackPrefix: String) {}
        }, clock::elapsedRealtimeMs, InterFrameDetectionTracker(VisualTrackingConfig(backend = VisualTrackingBackend.PATCH_DIAGNOSTIC)))
        val runtime = object : FrameRuntimePeer<Any, Boolean> {
            override fun runtimePurpose(purpose: Boolean) = purpose
            override fun startupConfirmed() = startup
            override fun runtimeEpochOrNull() = epoch.takeIf { epochPresent }
            override fun revokeMetricOutput() { trace += "revoke" }
            override fun updateMetricOutput(capture: ScopedArFrameCapture<Any, Boolean>, epoch: WalkRuntimeEpoch) { trace += "metric"; onMetric() }
            override fun ownsFrame(generation: Int, epoch: WalkRuntimeEpoch) = current
            override fun leaseIsCurrent(lease: Any): Boolean { assertSame(this@Fixture.lease, lease); return current }
            override fun metricOutputAllowsWork(arGeneration: Long) = metric
            override fun visualOutputAllowsWork(lease: Any, frameTimestampNs: Long, tracking: Boolean): Boolean {
                assertSame(this@Fixture.lease, lease); lastVisualTimestamp = frameTimestampNs; return visual
            }
            override fun expectedCameraFps(lease: Any): Int { assertSame(this@Fixture.lease, lease); trace += "fps"; return 30 }
            override fun observeRuntimeFrame(expectedFps: Int, tracking: () -> Boolean) { if (metric) tracking(); trace += "observed" }
            override fun recordTrackingLoad(snapshot: DepthFrameSnapshot, frameTimestampNs: () -> Long, depthProcessingMs: Long,
                trackingStartedMs: Long, hasGray: Boolean, trackingBudgetNs: () -> Long) { if (snapshot.cameraImageTimestampNs == null) frameTimestampNs(); trace += "tracking" }
            override fun requestEarlyDetection(atElapsedRealtimeMs: Long) { trace += "early" }
        }
        val coordinator = AndroidTactileFrameCoordinator(AndroidTactileRouteGuidance(),
            if (exactCaptureProximity) WalkSafeFeedbackPolicy(
                FeedbackPolicyConfig(maxObservationAgeMs = DEMO_MEASURED_WARNING_MAX_AGE_MS), proximityOnly = true,
            ) else WalkSafeFeedbackPolicy(), TactileFrameFeedbackActuator {})
        val tactile = object : FrameTactileResultPeer<Any, Any, Any> {
            override fun coordinator(): AndroidTactileFrameCoordinator { trace += "coordinator"; return this@Fixture.coordinator }
            override fun prepareFrozen(snapshot: DetectionSnapshot, wallClockMs: Long, frameTimestampMs: Long, decisionElapsedMs: Long,
                processDepth: (DetectionFrameEvidence, List<DetectionCandidate>) -> List<TrackedObjectDepth>): PreparedTactileFrameDispatch {
                trace += "frozen"
                val frozen = this@Fixture.coordinator.processSnapshot(snapshot, wallClockMs, frameTimestampMs, 800L, 800L,
                    snapshot.sourceAgeMs(wallClockMs), false, false, null, decisionElapsedRealtimeMs = decisionElapsedMs, processDepth = processDepth)
                return object : PreparedTactileFrameDispatch {
                    override val frame = frozen
                    override fun dispatchFeedback(stale: Boolean, deviceGateAllowsAlerts: Boolean, nowMs: Long) =
                        this@Fixture.coordinator.dispatchFeedback(frame, stale, deviceGateAllowsAlerts, nowMs)
                }
            }
            override fun recordFrozen(snapshot: DetectionSnapshot, outputs: List<TrackedObjectDepth>) { trace += "recordFrozen" }
            override fun currentSource(epoch: WalkRuntimeEpoch, generation: Int, arGeneration: Long, frameTimestampNs: () -> Long,
                capturedElapsedMs: Long, cameraTimestampNs: Long?, geometryVersion: () -> Long): FrameTactileSource<Any> {
                assertTrue(Thread.holdsLock(lock))
                val owner = TactileDotReferenceDeliveryOwner(epoch, 1, generation, arGeneration); sourceOwner = owner
                assertEquals(frame.timeNs, frameTimestampNs()); val geometry = geometryVersion(); onSource()
                return FrameTactileSource(Any(), owner, geometry, null, null)
            }
            override fun feedbackLifecycleGeneration() = 1
            override fun consume(source: Any, frame: TactileSnapshotFrameResult, admissionIsCurrent: () -> Boolean,
                accepted: (TactileSnapshotFrameResult, Any) -> Unit): Boolean {
                trace += "consume"; if (!admissionIsCurrent() || rejectTactile) return false
                result = frame; accepted(frame, receipt); return true
            }
            override fun publishReference(frame: TactileSnapshotFrameResult, owner: TactileDotReferenceDeliveryOwner, receipt: Any) = current
            override fun resultIsCurrent(receipt: Any) = current
            override fun consumeCurrent(receipt: Any, block: () -> Unit) { if (current) block() }
            override fun crosswalkReference(owner: TactileDotReferenceDeliveryOwner, lease: Any, current: () -> Boolean) { trace += "crosswalk" }
            override fun dotReference(owner: TactileDotReferenceDeliveryOwner, lease: Any, current: () -> Boolean) { dotOwner = owner; trace += "dot" }
            override fun dispatchFeedback(receipt: Any, frame: TactileSnapshotFrameResult, stale: Boolean, deviceGateAllowsAlerts: Boolean,
                nowMs: Long, actuator: TactileFrameFeedbackActuator, independentOutputs: List<UnknownObjectFeedbackBatch>, warningContext: WarningRegionContext?) {
                dispatched = frame; dispatchedReceipt = receipt; trace += "dispatch"
                dispatchedStale = stale
                if (exactCaptureProximity) dispatchedAction = coordinator().dispatchFeedback(
                    frame, stale, deviceGateAllowsAlerts, nowMs, independentFreshOutputs = independentOutputs,
                    warningContext = warningContext).action
            }
        }
        val risk = object : FrameRiskOutputPeer<Any> {
            override fun freshIndependentOutputs(nowElapsedMs: Long) = emptyList<UnknownObjectFeedbackBatch>()
            override fun deviceGate(bestOutput: TrackedObjectDepth?, staleReason: String?, arGeneration: Long,
                qualitativeOutput: TrackedObjectDepth?, qualitativeRuntimeReady: Boolean): DeviceGateState {
                trace += "gate"
                return if (exactCaptureProximity) DeviceGateState(true, true, true, true, true, true,
                    freshDepthObject = bestOutput != null, staleReason = staleReason) else DeviceGateState()
            }
            override fun currentAlertsAllowed() = true
            override fun gateText(gate: DeviceGateState): String { gateTextReads++; return "gate" }
            override fun qualitativeAlertsAllowed(nowElapsedMs: Long) = true
            override fun emitFeedback(dispatch: TactileFrameFeedbackDispatch, scope: FeedbackRejectionProducerScope,
                startIsCurrent: () -> Boolean, producerIsCurrent: () -> Boolean) { trace += "emit" }
            override fun rememberFrame(frame: TactileSnapshotFrameResult, stale: Boolean, qualitative: Boolean, producerIsCurrent: () -> Boolean,
                alertsAllowed: (Long) -> Boolean, receipt: Any, warningContext: WarningRegionContext?, actuator: TactileFrameFeedbackActuator?,
                delivery: (TactileFrameFeedbackDispatch, () -> Boolean) -> Unit) { remembered = frame; qualitativeMode = qualitative; trace += "remember" }
        }
        val recording = object : FrameRecordingPeer {
            override fun acquisitionFailures(provider: ArCoreFrameProvider, capturedElapsedMs: Long) { trace += "acquisition" }
            override fun buildCaptureEntry(audit: FrameCaptureAudit): MetadataCaptureLogEntry {
                this@Fixture.audit = audit; trace += "entry"
                return MetadataCaptureLogEntry(frameTimestampMs = audit.timestampMs, detectorFrameTimestampMs = null, detectorAgeMs = null,
                    detectionCount = 0, detectionsUsedForDepth = false, staleReason = metadataStaleReason, topDetectionClassName = null,
                    topDetectionConfidence = null, topDetectionBbox = null, bestDepthClassName = null, bestDepthSource = null,
                    bestDepthMedianM = null, bestDepthValidSampleCount = null, bestDepthValidSampleRatio = null, bestDepthBbox = null)
            }
            override fun appendMetadata(entry: MetadataCaptureLogEntry) { assertTrue(Thread.holdsLock(lock)); trace += "metadata" }
            override fun enqueueMetadataIfOriginalUploadAllowed(entry: MetadataCaptureLogEntry) { assertTrue(Thread.holdsLock(lock)); trace += "upload" }
            override fun freshLocation(): TrustedLocation? { trace += "location"; return null }
            override fun frameProduced() { assertTrue(Thread.holdsLock(lock)); trace += "heartbeat" }
            override fun appendTelemetry(entry: MetadataCaptureLogEntry, alertsAllowed: Boolean, reportsAllowed: Boolean,
                freshLocation: TrustedLocation?, locationAgeMs: Long?) { assertTrue(Thread.holdsLock(lock)); trace += "telemetry" }
        }
        val reports = FrameReportPublicationPeer { report = it; trace += "report"; onReport(); reportAllowed }
        val presentation = FramePresentationController(lock, object : FramePresentationSource<Any> {
            override fun ownsFrame(frameGeneration: Int, epoch: WalkRuntimeEpoch) = current
            override fun ownsLease(lease: Any) = current
            override fun metricAllowsWork(arGeneration: Long) = metric
            override fun visualDepthAllowsWork(lease: Any, frameTimestampNs: Long, tracking: Boolean) = runtime.visualOutputAllowsWork(lease, frameTimestampNs, tracking)
        }, object : FramePresentationContext {
            override val cameraVisible get() = this@Fixture.cameraVisible
            override val recognitionDisplayGeneration get() = recognitionGeneration
            override val surfaceWidth = 2; override val surfaceHeight = 2
            override val statusOwner get() = this@Fixture.statusOwner
            override fun captureStatusContext() = FrameStatusUiContext("user", 1L, TrackingState.PAUSED, cameraVisible, 2, 2, 0L)
            override fun isStatusContextCurrent(context: FrameStatusUiContext) = current
            override fun geometryVersion() = 0L
        }, object : FramePresentationView {
            override val overlayWidth = 2; override val overlayHeight = 2
            override var cameraStatus: String
                get() = this@Fixture.cameraStatus
                set(value) { this@Fixture.cameraStatus = value }
            override val statusLabel get() = this@Fixture.statusLabel
            override val detailText get() = detail
            override val statusDescription get() = "WalkSafe 상태. $statusLabel. $detail"
            override fun updateStatus(status: String, detail: String) { this@Fixture.statusLabel = status; this@Fixture.detail = detail; this@Fixture.statusOwner = Any() }
            override fun clearOverlay() { trace += "clearOverlay" }
            override fun updateMapped(boxes: List<FrameMappedDebugBox>, sourceFrameId: Long, sourceCapturedAt: Long) { trace += "boxes" }
            override fun onUi(action: () -> Unit) { ui += action }
            override fun postRecognition(action: () -> Unit) { ui += action }
            override fun postOverlay(delayMs: Long, action: () -> Unit) { ui += action }
            override fun postCameraStatus(delayMs: Long, action: () -> Unit) { ui += action }
            override fun postStatus(delayMs: Long, action: () -> Unit) { ui += action }
            override fun updateDebugUploadButton() {}
            override fun updateRecognition(frame: kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay.Frame, context: FrameStatusUiContext) {
                recognitionDisplay = frame
            }
        }, object : FramePresentationDiagnostics {
            override fun depthSupported() = true
            override fun noDetectionStatus(snapshot: DepthFrameSnapshot) = "none"
            override fun statusParts(gateText: String) = FrameStatusDiagnosticParts(gateText, "motion", "pacing", "visual", "detector", "unknown", "upload", "history")
            override fun gapParts() = FrameGapDiagnosticParts("visual", "unknown")
        }, clock::elapsedRealtimeMs, 100L, 100L, 1_200L, 1_200L, displaySink)
        val render = ArFrameRenderController(lock, object : ArFrameRenderSource<Any, Boolean> {
            override fun foreground() = true
            override fun frameGeneration() = 4
            override fun acquireLease() = FrameArResources(lease, session, provider, true, 5L)
            override fun bindTextureIfReady() {}
            override fun textureBound() = true
            override fun leaseIsCurrent(lease: Any) = true
            override fun currentEpoch() = epoch
            override fun isPreflight(purpose: Boolean) = false
            override fun isRuntime(purpose: Boolean) = true
        }, object : ArFrameRenderDemand {
            override fun normalDetectionDue(nowElapsedRealtimeMs: Long) = false
            override fun unknownCaptureDue(nowElapsedRealtimeMs: Long) = false
            override fun freshVisualSource(nowElapsedRealtimeMs: Long) = false
        }, object : ArFrameGraphics {
            override fun clear() { trace += "clear" }
            override fun drawBackground(frame: Frame) { assertSame(this@Fixture.frame, frame); trace += "background" }
        }, recognition, clock, object : ArFrameRenderObserver<Any, Boolean> {
            override fun onRenderCallback() { trace += "renderHeartbeat" }
            override fun geometryChanged(lease: Any, frameGeneration: Int, epoch: WalkRuntimeEpoch) { error("Unchanged geometry") }
            override fun updateFailed(status: String, detail: String, purpose: Boolean, arGeneration: Long, epoch: WalkRuntimeEpoch,
                diagnosticKind: String, error: Throwable) { throw AssertionError(error) }
            override fun diagnoseRuntimeCapture(capture: ScopedArFrameCapture<Any, Boolean>) {}
            override fun processPreflight(capture: ScopedArFrameCapture<Any, Boolean>) { error("Runtime source") }
        })
        val publication = FramePublicationController(lock, runtime::ownsFrame, runtime::metricOutputAllowsWork,
            runtime::visualOutputAllowsWork, tactile, risk, recording, reports, { presentation }, clock)
        val pipeline = FramePipelineController(lock, render, runtime, object : FrameDetectionSchedulingPeer<Any> {
            override fun scheduleUnknown(input: FrameRecognitionInput?, frame: Frame, snapshot: DepthFrameSnapshot, capturedElapsedMs: Long,
                generation: Int, epoch: WalkRuntimeEpoch, lease: Any) {
                assertEquals(1, this@Fixture.frame.rgb.closes); unknownNative = frame; unknownInput = input; unknownSnapshot = snapshot; trace += "unknown"
            }
            override fun scheduleNamed(input: FrameRecognitionInput?, lease: Any, frame: Frame, timestampMs: Long, wallClockMs: Long,
                capturedElapsedMs: Long, snapshot: DepthFrameSnapshot, generation: Int, epoch: WalkRuntimeEpoch, arGeneration: Long, gray: GrayTrackingFrame?) {
                primaryNative = frame; primaryInput = input; primarySnapshot = snapshot; primaryTimestampMs = timestampMs
                primaryWallMs = wallClockMs; primaryReceiptMs = capturedElapsedMs; trace += "primary"
            }
        }, synthesis, ArFrameGeometryFreezer(clock::elapsedRealtimeMs, { ImageSize(2,2) }, { "percent" }), object : FrameRouteEvidencePeer {
            override fun projectionContext(frame: Frame, capturedElapsedMs: Long): TactileProjectionContext { error("No tracked source") }
            override fun motionContext(capturedElapsedMs: Long): MotionContext { error("No tracked source") }
            override fun navigationActive() = false
            override fun tmapOnRoute() = false
        }, tactile, risk, recording, { presentation }, publication, { "none" }, clock, displaySink,
            exactCaptureProximity = exactCaptureProximity, warningLog = { warningEvents.add(it) })
        fun draw() = pipeline.draw()
        fun publishNamedDetection(capturedAt: Long = 99_900L, geometryVersion: Long = 0L,
            box: RectNorm = RectNorm(.1f, .1f, .4f, .5f), empty: Boolean = false,
            withFullDepth: Boolean = false, wallAge: Long = 100L,
            withRawDepth: Boolean = false, measuredTravel: Vec3? = null,
        ) {
            val frameId = 900_000_000L
            val cameraImageId = 890_000_000L
            val pairedDepth = withFullDepth || withRawDepth
            val depth = DepthFrameSnapshot(frameId,
                if (withRawDepth) DepthImage16(100, 100, IntArray(10_000) { 2_000 }) else null,
                if (withRawDepth) ConfidenceImage8(100, 100, ByteArray(10_000) { -1 }) else null,
                if (withFullDepth) DepthImage16(100, 100, IntArray(10_000) { 2_000 }) else null,
                rawDepthTimestampNs = cameraImageId.takeIf { withRawDepth },
                rawConfidenceTimestampNs = cameraImageId.takeIf { withRawDepth },
                fullDepthTimestampNs = cameraImageId.takeIf { withFullDepth },
                cameraImageTimestampNs = cameraImageId.takeIf { pairedDepth },
                cameraPoseEvidence = if (withRawDepth) CameraPoseEvidence(
                    1L, 900L, 0f, 0f, 0f, 0f, 0f, 1f,
                    CameraImageProjection(100, 100, 100f, 100f, 50f, 50f, 1f, 0f, 0f, 0f, 1f, 0f),
                    gravityUpInAnchor = Vec3(0f, 1f, 0f), measuredTravelVelocityInAnchorMps = measuredTravel,
                ) else null)
            val mapper = if (pairedDepth) {
                val transform = requireNotNull(FrozenImageToDepthTransform.create(frameId,
                    listOf(Point2(0f, 0f), Point2(1f, 0f), Point2(0f, 1f), Point2(1f, 1f)), Point2(.5f, .5f)))
                FrozenImageToTextureCoordinateMapper(frameId, transform, ImageSize(100, 100))
            } else null
            val evidence = DetectionFrameEvidence(frameId, 900L, depth, mapper,
                TactileProjectionContext(frameId, null, null, null, null, null, null, null, capturedAt),
                MotionContext(), false, false, geometryVersion = geometryVersion)
            check(synthesis.publishSourceSnapshot(DetectionSnapshot.empty().copy(
                detections = if (empty) emptyList() else listOf(DetectionCandidate("person", .9f, box)),
                identity = AndroidDetectionSnapshotFrameIdentity(frameId, 900L),
                capturedAtMs = 7_000L - wallAge, completedAtMs = 6_950L, imageWidth = 2, imageHeight = 2,
                frameEvidence = evidence, capturedAtElapsedRealtimeMs = capturedAt), null, null))
        }
        fun drainUi() { var count = 0; while (ui.isNotEmpty()) { check(count++ < 10); ui.removeFirst().invoke() } }
    }

    private class FakeFrame : Frame() {
        var timeNs = 1_000_000_000L; var timestampReads = 0; var rejectTimestamp = false
        var rgb = FramePipelineTestImage(900_000_000L)
        var tracking = false
        private val raw = CameraTimestampTestImage(900_000_000L, 2)
        private val confidence = CameraTimestampTestImage(900_000_000L, 1)
        private val cameraValue = object : Camera() {
            override fun getTrackingState() = if (tracking) TrackingState.TRACKING else TrackingState.PAUSED
            override fun getPose() = Pose.IDENTITY
            override fun getImageIntrinsics(): CameraIntrinsics = object : CameraIntrinsics() {
                override fun getFocalLength() = floatArrayOf(500f,500f)
                override fun getPrincipalPoint() = floatArrayOf(1f,1f)
                override fun getImageDimensions() = intArrayOf(2,2)
            }
        }
        override fun getTimestamp(): Long { check(!rejectTimestamp) { "SDK frame is retired" }; timestampReads++; return timeNs }
        override fun getCamera(): Camera = cameraValue
        override fun hasDisplayGeometryChanged() = false
        override fun acquireCameraImage(): Image = rgb
        override fun acquireRawDepthImage16Bits(): Image = raw
        override fun acquireRawDepthConfidenceImage(): Image = confidence
        override fun acquireDepthImage16Bits(): Image { error("Full depth unavailable") }
        override fun transformCoordinates2d(input: Coordinates2d, values: FloatArray, output: Coordinates2d, destination: FloatArray) { values.copyInto(destination) }
    }
}

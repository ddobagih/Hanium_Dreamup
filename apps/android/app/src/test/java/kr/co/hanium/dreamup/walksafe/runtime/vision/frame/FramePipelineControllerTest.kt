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
import kr.co.hanium.dreamup.walksafe.feedback.PROXIMITY_WARNING_MESSAGE
import kr.co.hanium.dreamup.walksafe.feedback.TactileDotReferenceDeliveryOwner
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.delivery.FeedbackRejectionProducerScope
import kr.co.hanium.dreamup.walksafe.inference.tracking.*
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.inference.unknown.tuning.UnknownRuntimeAttachment
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.runtime.DetectionFrameEvidence
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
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

    @Test fun unavailableTrackingKeepsRecentNamesButCannotProjectAnEarlierPersonsBoxOnTheLiveFrame() {
        val f = Fixture()
        f.publishUnavailablePerson(f.frame.timeNs - 400_000_000L, 99_600L)
        f.draw()
        f.drainUi()
        assertTrue("The camera overlay must clear an earlier capture", f.trace.contains("clearOverlay"))
        assertNull(f.mappedBoxes)
        val recognition = requireNotNull(f.recognitionDisplay)
        val person = recognition.items.single()
        assertEquals(1, recognition.count)
        assertTrue(recognition.note.contains("최근 인식"))
        assertEquals("사람", person.name)
        assertNull(person.distanceM)
        assertNull("An earlier detection has no current image correspondence", person.rect)
        assertFalse(f.trace.contains("dispatch"))
    }

    @Test fun unavailableTrackingCanShowExactCaptureGeometryAndPreservesAnUnprocessedScene() {
        val same = Fixture()
        same.publishUnavailablePerson(same.frame.timeNs, 100_000L)
        same.recognitionGeneration = null
        same.draw()
        same.drainUi()
        assertEquals("person", requireNotNull(same.mappedBoxes).single().className)

        val pending = Fixture().apply { visual = false; cameraVisible = true; recognitionGeneration = 1L }
        pending.draw()
        pending.drainUi()
        val display = requireNotNull(pending.recognitionDisplay)
        assertNull(display.count)
        assertTrue(display.items.isEmpty())
        assertTrue(pending.trace.contains("clearOverlay"))
    }

    @Test fun anExpiredCaptureIsPendingAndAnActuallyCompletedEmptyCaptureShowsZero() {
        val expired = Fixture()
        expired.publishUnavailablePerson(expired.frame.timeNs, 98_799L)
        expired.draw()
        expired.drainUi()
        val stale = requireNotNull(expired.recognitionDisplay)
        assertNull(stale.count)
        assertTrue(stale.items.isEmpty())
        assertTrue(expired.trace.contains("clearOverlay"))

        val completed = Fixture()
        completed.publishUnavailablePerson(completed.frame.timeNs, 100_000L)
        assertTrue(completed.synthesis.publishSourceSnapshot(
            completed.synthesis.detectionSnapshot.copy(detections = emptyList()), null, null))
        completed.draw()
        completed.drainUi()
        val empty = requireNotNull(completed.recognitionDisplay)
        assertEquals(0, empty.count)
        assertTrue(empty.items.isEmpty())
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

    @Test fun exactCaptureWarnsAtTwoSecondsWithoutPromotingReportOrTactileEvidence() {
        val f = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            metadataStaleReason = "source_age>800ms"
            publishExactPerson(capturedAtMs = 98_000L, wallAgeMs = 2_000L)
        }
        f.draw()
        val output = requireNotNull(f.dispatched).guidance.outputs.single()
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, output.source)
        assertEquals(2f, requireNotNull(output.riskDistanceM), .01f)
        assertEquals(20, output.rawYoloClassId)
        assertEquals(98_000L, output.sourceObservedAtElapsedRealtimeMs)
        assertEquals(100_000L, output.sourceValidUntilElapsedRealtimeMs)
        assertEquals(PROXIMITY_WARNING_MESSAGE, output.userFacing.message)
        assertEquals(MessageLevel.WARNING, output.userFacing.messageLevel)
        assertTrue(f.proximityGateRead)
        assertTrue(requireNotNull(f.result).guidance.outputs.isEmpty())
        assertNull(f.report?.automaticOutput)
    }

    @Test fun latePrimaryPublishesOnlyTheOriginalDepthWarningThroughTheTwoSecondBoundary() {
        for ((age, sameCapture, accepted) in listOf(
            Triple(1_400L, true, true), Triple(2_000L, true, true),
            Triple(2_001L, true, false), Triple(1_400L, false, false),
        )) {
            val f = Fixture(exactCaptureProximity = true).apply { frame.tracking = true; navigationActive = true }
            val working = f.synthesis.detectionSnapshot
            assertEquals(accepted, f.publishExactPerson(100_000L - age, age,
                fullTimestampNs = if (sameCapture) 890_000_000L else 889_000_000L, warningOnly = true))
            assertSame(working, f.synthesis.detectionSnapshot)
            f.draw()
            val warnings = requireNotNull(f.dispatched).guidance.outputs
            if (accepted) {
                val warning = warnings.single()
                assertEquals(DepthSource.ARCORE_FULL_DEPTH, warning.source)
                assertEquals(PROXIMITY_WARNING_MESSAGE, warning.userFacing.message)
                assertEquals(100_000L - age, warning.sourceObservedAtElapsedRealtimeMs)
                assertEquals(102_000L - age, warning.sourceValidUntilElapsedRealtimeMs)
            } else assertTrue(warnings.isEmpty())
            assertTrue(requireNotNull(f.result).guidance.outputs.isEmpty())
            assertNull(f.report?.automaticOutput)
        }
    }

    @Test fun auxiliaryBollardWarnsWhenPrimaryMissesWithoutRenewingItsOriginalDepth() {
        for ((captureAt, detectorGeneration) in listOf(99_900L to 4, 97_999L to 4, 99_900L to 3)) {
            val f = Fixture(exactCaptureProximity = true).apply {
                frame.tracking = true
                navigationActive = true
                assertTrue(publishExactPerson(captureAt, 100_000L - captureAt, rawYoloClassId = 16,
                    className = "bollard"))
                val helper = synthesis.detectionSnapshot.copy(originalCaptureOnly = true)
                assertTrue(synthesis.publishSourceSnapshot(DetectionSnapshot.empty(), null, null))
                synthesis.publishAuxiliarySnapshot(helper, detectorGeneration, epoch)
            }
            f.draw()
            val warnings = requireNotNull(f.dispatched).guidance.outputs
            if (captureAt == 99_900L && detectorGeneration == 4) {
                val warning = warnings.single()
                assertEquals("bollard", warning.className)
                assertEquals(PROXIMITY_WARNING_MESSAGE, warning.userFacing.message)
                assertEquals(DepthSource.ARCORE_FULL_DEPTH, warning.source)
                assertEquals(2f, requireNotNull(warning.riskDistanceM), .01f)
                assertEquals(captureAt, warning.sourceObservedAtElapsedRealtimeMs)
                assertTrue(warning.trackId.startsWith("aux-yolo-track-"))
                assertTrue(f.proximityGateRead)
            } else assertTrue(warnings.isEmpty())
            assertTrue(requireNotNull(f.result).guidance.outputs.isEmpty())
            assertNull(f.report?.automaticOutput)
        }
    }

    @Test fun bothOriginalYoloLanesUseTheKakaoOnlyFourMeterMeasuredCorridor() {
        for (auxiliary in listOf(false, true)) {
            fun draw(depthMm: Int = 4_000, enabled: Boolean = true, travel: Vec3? = Vec3(0f, 0f, -1f),
                     cameraMatched: Boolean = true, screenMapped: Boolean = true): Fixture =
                Fixture(exactCaptureProximity = true, earlyYoloProximity = enabled).apply {
                    frame.tracking = true
                    navigationActive = true
                    assertTrue(publishExactPerson(99_900L, 100L, depthMm = depthMm, mapCapture = screenMapped,
                        fullTimestampNs = if (cameraMatched) 890_000_000L else 889_000_000L,
                        box = RectNorm(.35f, .35f, .3f, .3f), travel = travel))
                    if (auxiliary) {
                        val capture = synthesis.detectionSnapshot
                        assertTrue(synthesis.publishSourceSnapshot(DetectionSnapshot.empty(), null, null))
                        synthesis.publishAuxiliarySnapshot(capture, 4, epoch)
                    }
                    this.draw()
                }

            val inRange = draw()
            val warning = requireNotNull(inRange.dispatched).guidance.outputs.single()
            assertEquals(PROXIMITY_WARNING_MESSAGE, warning.userFacing.message)
            assertEquals(4f, requireNotNull(warning.riskDistanceM), .001f)
            assertEquals(101_900L, warning.sourceValidUntilElapsedRealtimeMs)
            assertTrue(warning.inMeasuredEarlyYoloCorridor)
            assertTrue(inRange.proximityGateRead)
            assertTrue(requireNotNull(inRange.result).guidance.outputs.isEmpty())
            assertNull(inRange.report?.automaticOutput)

            for ((rejected, reason) in listOf(
                draw(4_010) to "OUTSIDE_4M",
                draw(enabled = false) to "OUTSIDE_2_5M",
                draw(travel = Vec3(.4f, 0f, -1f)) to "EARLY_YOLO_CORRIDOR_UNPROVEN",
                draw(travel = null) to "EARLY_YOLO_CORRIDOR_UNPROVEN",
                draw(cameraMatched = false) to null,
                draw(screenMapped = false) to "SCREEN_CENTER_DENIED",
            )) {
                assertTrue(reason, requireNotNull(rejected.dispatched).guidance.outputs.isEmpty())
                if (reason != null) assertTrue(reason, rejected.warningLogs.any { it.endsWith("reason=$reason") })
            }
        }
    }

    @Test fun originalCaptureFallbackDoesNotWarnForTheSameObjectMeasuredOutsideTheCorridor() {
        val f = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            publishExactPerson(capturedAtMs = 99_900L, wallAgeMs = 100L)
        }
        val detection = f.synthesis.detectionSnapshot
        val original = f.synthesis.exactCapturedProximity(detection, checkNotNull(detection.frameEvidence),
            99_900L, null, 4, f.epoch).outputs.single()
        val outside = original.copy(outsideMeasuredWalkingCorridor = true)
        fun fallback(current: List<TrackedObjectDepth>) =
            originalCaptureWarningFallback(original, 2, current, 100_000L) { true }
        assertEquals(PROXIMITY_WARNING_MESSAGE, fallback(emptyList())?.userFacing?.message)
        assertEquals(PROXIMITY_WARNING_MESSAGE, fallback(listOf(outside.copy(sourceDetectionIndex = 1)))?.userFacing?.message)
        assertNull(fallback(listOf(outside)))
    }

    @Test fun aRecentReprojectedRawPairCannotHideAgreeingSameCaptureFullFromYolo() {
        val f = Fixture(exactCaptureProximity = true).apply { frame.tracking = true }
        val earlierCpuNs = 790_000_000L
        assertTrue(f.publishExactPerson(99_800L, 200L, depthMm = 1_600, frameId = 800_000_000L,
            cameraImageId = earlierCpuNs, rawTimestampNs = earlierCpuNs, rawDepthMm = 1_600))
        val first = f.synthesis.detectionSnapshot
        assertEquals(DepthSource.ARCORE_RAW_DEPTH, f.synthesis.processFrozenDepth(first, requireNotNull(first.frameEvidence),
            first.detections, 4, f.epoch).single().source)
        assertTrue(f.publishExactPerson(99_900L, 100L, depthMm = 1_500, rawTimestampNs = earlierCpuNs, rawDepthMm = 1_600))
        f.draw()

        val original = f.synthesis.detectionSnapshot
        val exact = requireNotNull(f.dispatched).guidance.outputs.single()
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, exact.source)
        assertEquals(original.captureFrameId, exact.frameId)
        assertEquals(900L, exact.depthObservedAtMs)
        assertEquals(99_900L, exact.sourceObservedAtElapsedRealtimeMs)
        assertEquals(101_900L, exact.sourceValidUntilElapsedRealtimeMs)
        assertEquals(false, exact.depthReprojected)
        assertNull(exact.timeToCollisionMs)
        assertEquals(PROXIMITY_WARNING_MESSAGE, exact.userFacing.message)
        assertTrue(f.warningLogs.any { it.contains("source=ARCORE_FULL_DEPTH reason=PROXIMITY_CANDIDATE") })
        assertTrue(requireNotNull(f.result).guidance.outputs.isEmpty())
        assertNull(f.report?.automaticOutput)
    }

    @Test fun replayedFullMatchingACpuClockCannotRenewItsOriginalYoloCapture() {
        val f = Fixture(exactCaptureProximity = true).apply { frame.tracking = true }
        val repeatedCpuNs = 790_000_000L
        assertTrue(f.publishExactPerson(99_800L, 200L, frameId = 800_000_000L, cameraImageId = repeatedCpuNs))
        val first = f.synthesis.detectionSnapshot
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, f.synthesis.processFrozenDepth(first, requireNotNull(first.frameEvidence),
            first.detections, 4, f.epoch).single().source)
        assertTrue(f.publishExactPerson(99_900L, 100L, cameraImageId = repeatedCpuNs))
        f.draw()

        assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
        assertTrue(f.warningLogs.any { it.endsWith("reason=DEPTH_CAPTURE_MISMATCH") })
    }

    @Test fun nearerReprojectedRawDisagreementRemainsFailClosed() {
        val f = Fixture(exactCaptureProximity = true).apply { frame.tracking = true }
        val earlierCpuNs = 790_000_000L
        assertTrue(f.publishExactPerson(99_800L, 200L, depthMm = 1_300, frameId = 800_000_000L,
            cameraImageId = earlierCpuNs, rawTimestampNs = earlierCpuNs, rawDepthMm = 1_300))
        val first = f.synthesis.detectionSnapshot
        f.synthesis.processFrozenDepth(first, requireNotNull(first.frameEvidence), first.detections, 4, f.epoch)
        assertTrue(f.publishExactPerson(99_900L, 100L, depthMm = 2_100, rawTimestampNs = earlierCpuNs, rawDepthMm = 1_300))
        f.draw()
        assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
        assertTrue(f.warningLogs.any { it.endsWith("reason=RAW_FULL_DISAGREEMENT") })
    }

    @Test fun activeCameraShowsRecentDetectionNameWithoutFakingABoxOrWarning() {
        val f = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            cameraVisible = true
            recognitionGeneration = 1L
            publishExactPerson(capturedAtMs = 99_600L, wallAgeMs = 400L, depthMm = 0)
        }
        f.draw()
        f.drainUi()
        val display = requireNotNull(f.recognitionDisplay)
        assertEquals(1, display.count)
        val person = display.items.single()
        assertEquals("사람", person.name)
        assertNull(person.rect)
        assertNull(person.distanceM)
        assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
    }

    @Test fun successfulOriginalYoloCaptureOutlivesTrackingLeaseWithoutAuthorizingReports() {
        val f = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            cameraVisible = true
            recognitionGeneration = 1L
            assertTrue(publishExactPerson(capturedAtMs = 99_532L, wallAgeMs = 468L, lostVisualSource = true))
        }
        f.draw()
        f.drainUi()
        val person = requireNotNull(f.recognitionDisplay).items.single()
        assertEquals("사람", person.name)
        assertNull(person.rect)
        val warning = requireNotNull(f.dispatched).guidance.outputs.single()
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, warning.source)
        assertEquals(PROXIMITY_WARNING_MESSAGE, warning.userFacing.message)
        assertEquals(99_532L, warning.sourceObservedAtElapsedRealtimeMs)
        assertEquals(101_532L, warning.sourceValidUntilElapsedRealtimeMs)
        assertFalse(f.trace.contains("frozen"))
        assertTrue(requireNotNull(f.result).guidance.outputs.isEmpty())
        assertNull(f.report?.automaticOutput)
    }

    @Test fun expiredOrDifferentGeometryOriginalCaptureCannotReplaceWaitingDisplay() {
        for ((captureAt, version) in listOf(97_999L to 0L, 99_900L to 1L)) {
            val f = Fixture(exactCaptureProximity = true).apply {
                frame.tracking = true
                cameraVisible = true
                recognitionGeneration = 1L
            }
            assertFalse(f.publishExactPerson(captureAt, 100_000L - captureAt, geometryVersion = version,
                lostVisualSource = true))
            f.draw()
            f.drainUi()
            assertNull(requireNotNull(f.recognitionDisplay).count)
            assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
        }
    }

    @Test fun allZeroFullOnTheOriginalYoloCaptureCannotCreateAMeasuredWarning() {
        val f = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            metadataStaleReason = "source_age>800ms"
            publishExactPerson(capturedAtMs = 98_000L, wallAgeMs = 2_000L, depthMm = 0)
        }
        f.draw()
        assertEquals(1, f.synthesis.detectionSnapshot.detections.size)
        assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
        assertFalse(f.proximityGateRead)
        assertTrue(f.warningLogs.any { it.endsWith("reason=FULL_INSUFFICIENT_SAMPLES") })
    }

    @Test fun narrowSameCaptureYoloObstacleCanWarnWithFewerThanFiftyFullDepthPixels() {
        val f = Fixture(exactCaptureProximity = true).apply { frame.tracking = true }
        assertTrue(f.publishExactPerson(99_900L, 100L, rawYoloClassId = 17, depthMm = 1_500,
            box = RectNorm(.46f, .45f, .08f, .07f), className = "utility_or_streetlight_pole"))
        f.draw()
        val warnings = requireNotNull(f.dispatched).guidance.outputs
        assertEquals(f.warningLogs.joinToString("\n"), 1, warnings.size)
        val measured = warnings.single()
        assertEquals(DepthSource.ARCORE_FULL_DEPTH, measured.source)
        assertTrue("samples=${measured.validSampleCount}", measured.validSampleCount in 24..49)
        assertEquals(PROXIMITY_WARNING_MESSAGE, measured.userFacing.message)
        assertNull(measured.timeToCollisionMs)
    }

    @Test fun validFrameWideFullDoesNotOverrideCropOrForegroundVeto() {
        for ((cropOffset, depthMm, reason) in listOf(
            Triple(.8f, 1_500, "DEPTH_POLYGON_UNMAPPABLE"),
            Triple(0f, 100, "FULL_FOREGROUND_AMBIGUOUS"),
        )) {
            val f = Fixture(exactCaptureProximity = true).apply { frame.tracking = true }
            assertTrue(f.publishExactPerson(99_900L, 100L, depthMm = depthMm, depthCropOffset = cropOffset))
            f.draw()
            assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
            assertTrue(f.warningLogs.any { it.endsWith("reason=$reason") })
        }
    }

    @Test fun fullImageWithAnotherCpuTimestampIsNotSameCaptureDepth() {
        val f = Fixture(exactCaptureProximity = true).apply { frame.tracking = true }
        assertTrue(f.publishExactPerson(99_900L, 100L, fullTimestampNs = 889_999_999L))
        f.draw()
        assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
        assertTrue(f.warningLogs.any { it.endsWith("reason=FULL_DEPTH_UNALIGNED") })
    }

    @Test fun expiredAndForeignExactCapturesCannotWarn() {
        for ((captured, geometry) in listOf(97_999L to 0L, 99_900L to 1L)) {
            val f = Fixture(exactCaptureProximity = true).apply {
                frame.tracking = true
                publishExactPerson(capturedAtMs = captured, wallAgeMs = 100_000L - captured, geometryVersion = geometry)
            }
            f.draw()
            assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
            assertFalse(f.proximityGateRead)
        }
    }

    @Test fun exactWarningUsesItsCapturedViewportAndRejectsMissingOrPeripheralGeometry() {
        for ((boxX, mapCapture) in listOf(.01f to true, .25f to false)) {
            val f = Fixture(exactCaptureProximity = true).apply {
                frame.tracking = true
                metadataStaleReason = "source_age>800ms"
                publishExactPerson(capturedAtMs = 98_000L, wallAgeMs = 2_000L, boxX = boxX, mapCapture = mapCapture)
            }
            f.draw()
            assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
            assertFalse(f.proximityGateRead)
            assertTrue(f.warningLogs.any { it.endsWith("reason=SCREEN_CENTER_DENIED") })
            assertEquals(boxX, f.synthesis.detectionSnapshot.detections.single().bboxNorm.x, 0f)
        }
    }

    @Test fun excludedOriginalYoloCandidateRetainsItsDetectionIndexWithoutPublishingAWarnableOutput() {
        val f = Fixture(exactCaptureProximity = true).apply {
            frame.tracking = true
            metadataStaleReason = "source_age>800ms"
            publishExactPerson(capturedAtMs = 98_000L, wallAgeMs = 2_000L, rawYoloClassId = 3)
        }
        f.draw()
        assertEquals(listOf(3), f.synthesis.detectionSnapshot.detections.map { it.rawYoloClassId })
        assertTrue(requireNotNull(f.dispatched).guidance.outputs.isEmpty())
        assertFalse(f.proximityGateRead)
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

    private class Fixture(private val exactCaptureProximity: Boolean = false, earlyYoloProximity: Boolean = false) {
        val trace = mutableListOf<String>(); val ui = ArrayDeque<() -> Unit>()
        val warningLogs = mutableListOf<String>()
        val epoch = WalkRuntimeEpoch("walk", 7L); val lease = Any(); val receipt = Any(); val lock = Any()
        var current = true; var metric = true; var visual = true; var startup = true; var epochPresent = true
        var navigationActive = false
        var cameraVisible = false; var reportAllowed = true; var onMetric: () -> Unit = {}; var onSource: () -> Unit = {}; var onReport: () -> Unit = {}
        var gateTextReads = 0; var lastVisualTimestamp: Long? = null
        var unknownNative: Frame? = null; var primaryNative: Frame? = null
        var unknownInput: FrameRecognitionInput? = null; var primaryInput: FrameRecognitionInput? = null
        var unknownSnapshot: DepthFrameSnapshot? = null; var primarySnapshot: DepthFrameSnapshot? = null
        var primaryTimestampMs = 0L; var primaryWallMs = 0L; var primaryReceiptMs = 0L
        var sourceOwner: TactileDotReferenceDeliveryOwner? = null; var dotOwner: TactileDotReferenceDeliveryOwner? = null
        var result: TactileSnapshotFrameResult? = null; var remembered: TactileSnapshotFrameResult? = null
        var dispatched: TactileSnapshotFrameResult? = null; var dispatchedReceipt: Any? = null; var qualitativeMode = false
        var metadataStaleReason: String? = null
        var proximityGateRead = false
        var report: FrameReportPublication? = null; var audit: FrameCaptureAudit? = null
        var cameraStatus = ""; var statusLabel = ""; var detail = ""; var statusOwner = Any()
        var recognitionGeneration: Long? = null
        var recognitionDisplay: GuidanceRecognitionDisplay.Frame? = null
        var mappedBoxes: List<FrameMappedDebugBox>? = null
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
        }, clock::elapsedRealtimeMs, InterFrameDetectionTracker(VisualTrackingConfig(backend = VisualTrackingBackend.PATCH_DIAGNOSTIC)),
            earlyYoloProximity = earlyYoloProximity)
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
        val coordinator = AndroidTactileFrameCoordinator(AndroidTactileRouteGuidance(), WalkSafeFeedbackPolicy(), TactileFrameFeedbackActuator {})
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
                trace += "consume"; if (!admissionIsCurrent()) return false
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
            }
        }
        val risk = object : FrameRiskOutputPeer<Any> {
            override fun freshIndependentOutputs(nowElapsedMs: Long) = emptyList<UnknownObjectFeedbackBatch>()
            override fun deviceGate(bestOutput: TrackedObjectDepth?, staleReason: String?, arGeneration: Long,
                qualitativeOutput: TrackedObjectDepth?, qualitativeRuntimeReady: Boolean): DeviceGateState { trace += "gate"; return DeviceGateState() }
            override fun measuredProximityDeviceGate(bestOutput: TrackedObjectDepth, arGeneration: Long): DeviceGateState {
                proximityGateRead = true
                return DeviceGateState()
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
            override fun updateMapped(boxes: List<FrameMappedDebugBox>, sourceFrameId: Long, sourceCapturedAt: Long) {
                trace += "boxes"
                mappedBoxes = boxes
            }
            override fun updateRecognition(frame: GuidanceRecognitionDisplay.Frame, context: FrameStatusUiContext) {
                recognitionDisplay = frame
            }
            override fun onUi(action: () -> Unit) { ui += action }
            override fun postOverlay(delayMs: Long, action: () -> Unit) { ui += action }
            override fun postCameraStatus(delayMs: Long, action: () -> Unit) { ui += action }
            override fun postStatus(delayMs: Long, action: () -> Unit) { ui += action }
            override fun updateDebugUploadButton() {}
        }, object : FramePresentationDiagnostics {
            override fun depthSupported() = true
            override fun noDetectionStatus(snapshot: DepthFrameSnapshot) = "none"
            override fun statusParts(gateText: String) = FrameStatusDiagnosticParts(gateText, "motion", "pacing", "visual", "detector", "unknown", "upload", "history")
            override fun gapParts() = FrameGapDiagnosticParts("visual", "unknown")
        }, clock::elapsedRealtimeMs, 100L, 100L, 1_200L, 1_200L)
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
        val geometry = ArFrameGeometryFreezer(clock::elapsedRealtimeMs, { ImageSize(2, 2) }, { "percent" })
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
        }, synthesis, geometry, object : FrameRouteEvidencePeer {
            override fun projectionContext(frame: Frame, capturedElapsedMs: Long): TactileProjectionContext { error("No tracked source") }
            override fun motionContext(capturedElapsedMs: Long): MotionContext { error("No tracked source") }
            override fun navigationActive() = this@Fixture.navigationActive
            override fun tmapOnRoute() = false
        }, tactile, risk, recording, { presentation }, publication, { "none" }, clock,
            exactCaptureProximity = exactCaptureProximity, warningLog = { warningLogs += it })

        fun publishExactPerson(capturedAtMs: Long, wallAgeMs: Long, geometryVersion: Long = 0L,
                               rawYoloClassId: Int = 20, boxX: Float = .25f, mapCapture: Boolean = true,
                               depthMm: Int = 2_000, lostVisualSource: Boolean = false,
                               frameId: Long = 900_000_000L, cameraImageId: Long = 890_000_000L,
                               rawTimestampNs: Long? = null, rawDepthMm: Int = 0,
                               fullTimestampNs: Long = cameraImageId, depthCropOffset: Float = 0f,
                               box: RectNorm = RectNorm(boxX, .1f, .4f, .5f), className: String = "person",
                               warningOnly: Boolean = false, travel: Vec3? = null): Boolean {
            val id = frameId
            if (mapCapture) geometry.captureScreenMapping(FakeFrame().apply { timeNs = id }, id, capturedAtMs, geometryVersion)
            val pose = travel?.let {
                CameraPoseEvidence(7L, id / 1_000_000L, 0f, 1.5f, 0f, 0f, 0f, -1f,
                    CameraImageProjection(100, 100, 100f, 100f, 50f, 50f, 1f, 0f, 0f, 0f, 1f, 0f),
                    gravityUpInAnchor = Vec3(0f, 1f, 0f), measuredTravelVelocityInAnchorMps = it)
            }
            val depth = DepthFrameSnapshot(id, rawTimestampNs?.let { DepthImage16(100, 100, IntArray(10_000) { rawDepthMm }) },
                rawTimestampNs?.let { ConfidenceImage8(100, 100, ByteArray(10_000) { 255.toByte() }) },
                DepthImage16(100, 100, IntArray(10_000) { depthMm }),
                rawDepthTimestampNs = rawTimestampNs, rawConfidenceTimestampNs = rawTimestampNs,
                fullDepthTimestampNs = fullTimestampNs, cameraImageTimestampNs = cameraImageId, cameraPoseEvidence = pose)
            val mapper = FrozenImageToTextureCoordinateMapper(id, requireNotNull(FrozenImageToDepthTransform.create(id,
                listOf(Point2(depthCropOffset, 0f), Point2(1f + depthCropOffset, 0f),
                    Point2(depthCropOffset, 1f), Point2(1f + depthCropOffset, 1f)),
                Point2(.5f + depthCropOffset, .5f))),
                ImageSize(100, 100))
            val key = if (lostVisualSource) VisualFrameKey(1L, id, cameraImageId, capturedAtMs, geometryVersion) else null
            val evidence = DetectionFrameEvidence(id, id / 1_000_000L, depth, mapper,
                TactileProjectionContext(id, null, null, null, null, null, null, null, capturedAtMs),
                MotionContext(), warningOnly, false, visualFrameKey = key, geometryVersion = geometryVersion)
            val snapshot = DetectionSnapshot.empty().copy(
                detections = listOf(DetectionCandidate(className, .9f, box, rawYoloClassId = rawYoloClassId)),
                identity = AndroidDetectionSnapshotFrameIdentity(id, id / 1_000_000L),
                capturedAtMs = 7_000L - wallAgeMs, completedAtMs = 6_950L, imageWidth = 100, imageHeight = 100,
                frameEvidence = evidence, capturedAtElapsedRealtimeMs = capturedAtMs)
            return if (warningOnly) synthesis.publishLatePrimaryWarning(snapshot, 4, epoch) != null
                else synthesis.publishSourceSnapshot(snapshot, key, null, allowOriginalCaptureOnly = lostVisualSource)
        }
        fun publishUnavailablePerson(captureId: Long, capturedAt: Long) {
            visual = false
            cameraVisible = true
            recognitionGeneration = 1L
            val frame = DetectionSnapshot.empty().copy(
                // Source box from a pedestrian crossing a park. In the recording the
                // same person's box moves left by the next manual keyframe (+400 ms).
                detections = listOf(DetectionCandidate("person", .92f, RectNorm(.714206f, .025169f, .285197f, .967022f))),
                identity = AndroidDetectionSnapshotFrameIdentity(captureId, captureId / 1_000_000L),
                imageWidth = 2, imageHeight = 2, completedAtMs = 7_000L,
                capturedAtElapsedRealtimeMs = capturedAt,
            )
            assertTrue(synthesis.publishSourceSnapshot(frame, null, null))
        }

        fun draw() = pipeline.draw()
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
        override fun transformCoordinates2d(input: Coordinates2d, values: FloatArray, output: Coordinates2d, destination: FloatArray) {
            if (input == Coordinates2d.IMAGE_NORMALIZED && output == Coordinates2d.VIEW) {
                for (i in values.indices) destination[i] = values[i] * 2f
            } else values.copyInto(destination)
        }
    }
}

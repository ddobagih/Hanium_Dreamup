package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.feedback.delivery.deliveryRiskOutput
import org.junit.Assert.*
import org.junit.Test

class MeasuredWarningCandidateRestrictionsTest {
    @Test fun screenQuarterAdmissionFiltersActualYoloAndSamDispatchBeforeSelection() {
        for (sam in listOf(false, true)) {
            val coordinator = kr.co.hanium.dreamup.walksafe.navigation.createProductionAndroidTactileFrameCoordinator(
                WalkSafeFeedbackPolicy(proximityOnly = true),
                kr.co.hanium.dreamup.walksafe.navigation.TactileFrameFeedbackActuator { _ -> })
            coordinator.screenCenterAdmission = { false }
            val objectDepth = deliveryRiskOutput().copy(className = if (sam) UnknownObjectFeedbackPolicy.CLASS_NAME else "chair",
                rawYoloClassId = if (sam) null else 4)
            val dispatch = coordinator.dispatchFeedback(
                kr.co.hanium.dreamup.walksafe.feedback.delivery.deliveryFrame(listOf(objectDepth)), false, true, 1000L)
            assertNull("Outer screen-quarter candidate must never reach speech selection; sam=$sam", dispatch.action)
        }
    }

    @Test fun rawYoloIdsAreFilteredOnlyAfterDetectionAndMetricDepth() {
        // Deliberately identical labels: the requested IDs are not reconstructed from names/COCO.
        val parser = kr.co.hanium.dreamup.walksafe.inference.YoloEndToEndOutputParser(640, { "chair" }, { .1f })
        for (id in listOf(0, 1, 2, 3, 11, 12, 4, 10, 13)) {
            val detections = parser.parse(floatArrayOf(.25f, .25f, .75f, .75f, .95f, id.toFloat()), rows = 1)
            assertEquals(1, detections.size)
            val snapshot = DepthFrameSnapshot(frameTimestampNs = 1_000_000_000L, rawDepth = null, rawConfidence = null,
                fullDepth = DepthImage16(40, 40, IntArray(1600) { 1500 }),
                fullDepthTimestampNs = 1_000_000_000L, cameraImageTimestampNs = 1_000_000_000L)
            val output = ObjectDepthRuntimePipeline().processPrealignedForTest(snapshot, 1_000_000_000L, 1_000L,
                detections, capturedAtElapsedRealtimeMs = 1_000L).single()
            assertTrue(output.confidence.finalScore >= .3f)
            assertEquals(id, output.rawYoloClassId)
            assertEquals(id, detections.single().rawYoloClassId)
            val highConfidence = output.copy(confidence = DepthConfidenceBreakdown(.9f, 1f, 1f, 1f, 1f, 1f, 1f, 1f))
            assertEquals("raw YOLO id=$id even at distance confidence .9", id !in setOf(0, 1, 2, 3, 11, 12),
                highConfidence.proximityFeedbackOutput(1_000L) != null)
            assertEquals("raw YOLO id=$id", id !in setOf(0, 1, 2, 3, 11, 12),
                output.proximityFeedbackOutput(1_000L) != null)
            assertEquals(1, detections.size)
            assertEquals(1.5f, output.riskDistanceM!!, .001f)
        }
    }

    @Test fun samHasNoYoloClassIdAndStillRequiresMeasuredDistanceConfidence() {
        val sam = deliveryRiskOutput().copy(className = UnknownObjectFeedbackPolicy.CLASS_NAME,
            rawYoloClassId = null, walkingObstacleCandidate = true)
        for (score in listOf(.299f, .3f, .9f, Float.NaN)) {
            val output = sam.copy(confidence = DepthConfidenceBreakdown(score, 1f, 1f, 1f, 1f, 1f, 1f, 1f))
            assertEquals(score.isFinite() && score >= .3f, output.proximityFeedbackOutput(1_000L) != null)
        }
        assertNull(sam.copy(riskDistanceM = null).proximityFeedbackOutput(1_000L))
        assertNull(sam.copy(walkingObstacleCandidate = false).proximityFeedbackOutput(1_000L))
    }

    @Test fun referenceAnnouncementsRemainUnchangedEvenWhenTheirYoloIdIsExcluded() {
        for (name in listOf("linear_tactile_paving", "traffic_light", "crosswalk")) {
            val reference = deliveryRiskOutput(true).copy(className = name, rawYoloClassId = 0)
            assertSame(reference, reference.proximityFeedbackOutput(1_000L))
        }
    }

    @Test fun demoCaptureAgeRangeAndFullDepthSupportArePreserved() {
        val measured = deliveryRiskOutput().copy(source = DepthSource.ARCORE_FULL_DEPTH,
            sourceValidUntilElapsedRealtimeMs = 3_001L, sourceMaxAgeMs = 2_000L, riskDistanceM = 2.5f)
        assertNotNull(measured.proximityFeedbackOutput(3_000L))
        assertNull(measured.proximityFeedbackOutput(3_001L))
        assertNull(measured.copy(riskDistanceM = 2.501f).proximityFeedbackOutput(1_000L))
        assertNull(measured.copy(validSampleCount = 0).proximityFeedbackOutput(1_000L))
        assertNull(measured.copy(depthObservedAtMs = null).proximityFeedbackOutput(1_000L))
    }

    @Test fun distanceConfidenceThresholdIsInclusiveAndNotObjectScore() {
        val measured = deliveryRiskOutput().copy(source = DepthSource.ARCORE_FULL_DEPTH)
        for (score in listOf(0f, .299f, .3f, .9f, Float.NaN)) {
            val input = measured.copy(detectionConfidence = .99f,
                confidence = DepthConfidenceBreakdown(score, 1f, 1f, 1f, 1f, 1f, 1f, 1f))
            assertEquals("distance confidence=$score", score.isFinite() && score >= .3f,
                input.proximityFeedbackOutput(1_000L) != null)
        }
        assertNotNull(measured.copy(detectionConfidence = .1f).proximityFeedbackOutput(1_000L))
    }

    @Test fun unknownPredictedNonFiniteAndUnleasedDistancesNeverCreateDemoCandidates() {
        val measured = deliveryRiskOutput()
        for (input in listOf(measured.copy(riskDistanceM = null), measured.copy(riskDistanceM = Float.NaN),
            measured.copy(riskDistanceM = Float.POSITIVE_INFINITY), measured.copy(riskDistanceM = 0f),
            measured.copy(riskDistanceM = -1f), measured.copy(depthAvailability = DepthAvailability.PREDICTED),
            measured.copy(source = DepthSource.POLYGON_TREND_PSEUDO_DEPTH, riskDistanceM = null),
            measured.copy(sourceObservedAtElapsedRealtimeMs = null))) {
            assertNull("${input.source}/${input.riskDistanceM}/${input.depthAvailability}", input.proximityFeedbackOutput(1_000L))
        }
    }

    @Test fun depthlessReservationCannotBypassMeasuredCandidatePolicy() {
        assertNull(AndroidNonMetricObstacleAdvisoryPolicy().reserveRecognition(1L, 1_000L, 1_000L))
    }

    @Test fun demoOutputGateCannotBypassDistanceConfidenceOrUseQualitativeFallback() {
        for (score in listOf(.299f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val candidate = FeedbackCandidate("low", PROXIMITY_WARNING_MESSAGE, MessageLevel.WARNING,
                DepthSource.ARCORE_FULL_DEPTH, score, 1_000L, 1, 0L, false,
                validUntilMs = 3_000L, riskDistanceM = 1f, observedAtElapsedRealtimeMs = 1_000L, observationMaxAgeMs = 2_000L)
            assertNull("score=$score", WalkSafeFeedbackPolicy(proximityOnly = true).evaluate(candidate, true, 1_000L))
        }
        val qualitative = requireNotNull(deliveryRiskOutput(true).toFeedbackCandidate())
        assertNull(WalkSafeFeedbackPolicy(proximityOnly = true).evaluate(qualitative, true, 1_000L))
    }
}

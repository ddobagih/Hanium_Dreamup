package kr.co.hanium.dreamup.walksafe.depth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContestedPersonDepthTest {
    private val width = 80
    private val height = 60
    private val sampler = DepthSampler()
    private val other = person(RectNorm(.04f, .15f, .43f, .70f))
    private val target = person(RectNorm(.2f, .2f, .47f, .60f))
    private val mapper = LetterboxCoordinateMapper(
        ModelInputTransform(width, height, width, height, 1f, 0f, 0f), ImageSize(width, height))
    private val depth = DepthImage16(width, height, IntArray(width * height) { i ->
        if (i % width < 34) 1500 else 2400
    })
    private val raw = ConfidenceImage8(width, height, ByteArray(width * height) { (-1).toByte() })
    private val input = ObjectDepthInput(1, 100, target, TrackState("one", "person", 100), mapper,
        rawDepth = depth, rawConfidence = raw, rawDepthMatchesCameraFrame = true, competingPeople = listOf(other))
    private val winning = listOf(sample(17, 28), sample(18, 28), sample(19, 28))
    private val stats = sampler.sampleObjectDepth(depth, raw, target.polygonNorm).copy(
        medianM = 1.5f, p20M = 1.5f, surfaceSamples = winning, supportedUpperDepthM = 2.4f)

    @Test fun bothNamedNumbersLoseOwnershipWhenTheirReturnsContinueInsideTheOtherPersonAlone() {
        assertEquals(PersonDepthConflict.SURFACE_AND_DISPLAY_Z, conflict(input, stats))
    }

    @Test fun aSeparatelySupportedDisplayedStatisticSurvivesAContestedNearestSurface() {
        val targetOnly = listOf(sample(40, 28, 2.4f), sample(41, 28, 2.4f), sample(42, 28, 2.4f))
        assertEquals(PersonDepthConflict.SURFACE, conflict(input, stats.copy(medianM = 2.4f, p20M = 2.35f,
            surfaceSamples = winning + targetOnly)))
    }

    @Test fun aDepthOrConfidenceGapCannotConnectTwoPeopleAtTheSameRange() {
        val separated = depth.millimeters.copyOf()
        val invalid = raw.values.copyOf()
        for (y in 0 until height) {
            separated[y * width + 16] = 0
            invalid[y * width + 16] = 0
        }
        assertNull(conflict(input.copy(rawDepth = DepthImage16(width, height, separated)), stats))
        assertNull(conflict(input.copy(rawConfidence = ConfidenceImage8(width, height, invalid)), stats))
    }

    @Test fun aSharedPlaneOrAnotherCaptureCannotSuppressNumericInformation() {
        assertNull(conflict(input, stats.copy(supportedUpperDepthM = 1.58f)))
        assertNull(conflict(input.copy(rawDepthMatchesCameraFrame = false), stats))
        assertNull(conflict(input.copy(competingPeople = emptyList()), stats))
        assertNull(contestedPersonDepth(input, DepthSource.ARCORE_FULL_DEPTH, stats, winning))
    }

    @Test fun synchronizedFullCanWithholdACrossingSurfaceWithoutOverridingTheIndependentDisplayedStatistic() {
        val full = input.copy(rawDepth = null, rawConfidence = null, rawDepthMatchesCameraFrame = false,
            fullDepth = depth, fullDepthMatchesCameraFrame = true)
        val fullStats = stats.copy(surfaceSamples = winning.map { it.copy(confidence = null) })
        assertEquals(PersonDepthConflict.SURFACE, contestedPersonDepth(full, DepthSource.ARCORE_FULL_DEPTH, fullStats, winning))
        assertNull(contestedPersonDepth(full.copy(fullDepthMatchesCameraFrame = false), DepthSource.ARCORE_FULL_DEPTH, fullStats, winning))
        assertNull(contestedPersonDepth(full, DepthSource.ARCORE_FULL_DEPTH, fullStats, null))
    }

    @Test fun cameraZAndItsTiltedProjectionWithholdOnlyTheContestedDisplayedNumber() {
        for (tilted in listOf(false, true)) {
            val output = estimateInOverlap(tilted = tilted)
            assertEquals(if (tilted) RiskDistanceKind.HORIZONTAL_RANGE else RiskDistanceKind.CAMERA_Z, output.riskDistanceKind)
            assertTrue(output.namedDisplayDepthContested)
            assertNull(output.measuredSurfaceRangeM)
            assertNull(ProximityDepthDisplay.distanceFor(output, output.timestampMs, output.timestampMs))
            assertNotNull(output.riskDistanceM)
        }
    }

    @Test fun aSeparateGroundMeasurementStillDisplaysAlongsideAContestedDepthSurface() {
        val ground = estimateInOverlap(tilted = true, ground = .8f)
        assertEquals(RiskDistanceKind.GROUND_DISTANCE, ground.riskDistanceKind)
        assertFalse(ground.namedDisplayDepthContested)
        assertNull(ground.measuredSurfaceRangeM)
        assertEquals(.8f, requireNotNull(ProximityDepthDisplay.distanceFor(ground, ground.timestampMs, ground.timestampMs)), 0f)
    }

    @Test fun losingTheAnchorCannotReassignTheOtherPersonsRawPixelsOrCreateASpokenRay() {
        val uncontested = estimateInOverlap(tilted = false, withPeer = false, poseAvailable = false)
        assertNotNull(ProximityDepthDisplay.distanceFor(uncontested, uncontested.timestampMs, uncontested.timestampMs))
        val contested = estimateInOverlap(tilted = false, poseAvailable = false)
        assertEquals(RiskDistanceKind.CAMERA_Z, contested.riskDistanceKind)
        assertNotNull(contested.riskDistanceM)
        assertTrue(contested.namedDisplayDepthContested)
        assertNull(ProximityDepthDisplay.distanceFor(contested, contested.timestampMs, contested.timestampMs))
        assertNull(contested.measuredSurfaceRangeM)
    }

    @Test fun theFollowingRawGapCannotPredictTheCompetingPersonsDistance() {
        val control = estimateInOverlap(tilted = false, withPeer = false, missingNext = true)
        assertNotNull("a clear observed surface should seed the control's next prediction", control.prediction)
        val gap = estimateInOverlap(tilted = false, missingNext = true)
        assertNull(gap.prediction)
        assertNull(ProximityDepthDisplay.distanceFor(gap, gap.timestampMs, gap.timestampMs))
    }

    private fun estimateInOverlap(tilted: Boolean, ground: Float? = null, withPeer: Boolean = true,
                                  missingNext: Boolean = false, poseAvailable: Boolean = true): TrackedObjectDepth {
        val tracker = ObjectTracker()
        val estimator = ObjectDepthEstimator(tracker = tracker)
        val scene = DepthImage16(width, height, IntArray(width * height) { if (it % width < 36) 1500 else 2400 })
        val cosine = if (tilted) .8660254f else 1f
        val sine = if (tilted) .5f else 0f
        var output: TrackedObjectDepth? = null
        repeat(if (missingNext) 5 else 4) { frame ->
            val at = 1_000L + frame * 100
            val track = tracker.update(listOf(target), at).single()
            val pose = CameraPoseEvidence(1, at, 0f, 0f, 0f, 0f, -sine, -cosine,
                CameraImageProjection(width, height, 1000f, 1000f, 18f, 28f, 1f, 0f, 0f, 0f, cosine, -sine),
                gravityUpInAnchor = if (tilted) Vec3(0f, 1f, 0f) else null)
            val hasDepth = frame < 4
            output = estimator.estimate(input.copy(frameId = at, timestampMs = at, track = track,
                rawDepth = scene.takeIf { hasDepth }, rawDepthTimestampNs = (at * 1_000_000L).takeIf { hasDepth },
                rawConfidence = raw.takeIf { hasDepth }, competingPeople = if (withPeer) listOf(other) else emptyList(),
                motionContext = MotionContext(cameraPoseEvidence = pose.takeIf { poseAvailable }), groundDistanceM = ground,
                capturedAtElapsedRealtimeMs = at))
        }
        return requireNotNull(output)
    }

    private fun conflict(source: ObjectDepthInput, samples: DepthStats) =
        contestedPersonDepth(source, DepthSource.ARCORE_RAW_DEPTH, samples, winning)

    private fun sample(x: Int, y: Int, z: Float = 1.5f) =
        DepthSurfaceSample(depthPixelCenter(x, y, width, height), z, 1f, y, x, emptyList())

    private fun person(box: RectNorm) = MaskPolygonExtractor().extract(DetectionCandidate("person", .9f, box))
}

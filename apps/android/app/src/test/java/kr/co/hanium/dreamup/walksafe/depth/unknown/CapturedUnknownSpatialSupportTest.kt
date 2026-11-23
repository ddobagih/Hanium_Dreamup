package kr.co.hanium.dreamup.walksafe.depth.unknown

import java.util.BitSet
import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.feedback.MeasuredProximityRejection
import kr.co.hanium.dreamup.walksafe.feedback.measuredProximityRejection
import kr.co.hanium.dreamup.walksafe.feedback.proximityFeedbackOutput
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualFrameKey
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualMaterialPoint
import kr.co.hanium.dreamup.walksafe.inference.tracking.VisualMaterialPointId
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

class CapturedUnknownSpatialSupportTest {
    @Test fun actualDepthCellCentersUseCapturedCropAndRgbIntrinsicsAcrossDifferentGrids() {
        val fixture = UnknownProducerFixture(160, 120, 40, 30)
        val pose = fixture.pose(0L).copy(positionX = 1f, positionY = 1.5f, positionZ = 2f,
            forwardX = -1f, forwardZ = 0f,
            imageProjection = CameraImageProjection(160, 120, 120f, 100f, 80f, 60f,
                0f, 0f, -1f, 0f, 1f, 0f))
        val crop = fixture.matrix().also { it[2] = .1 }
        val frame = fixture.process(0L, pose = pose, matrix = crop,
            mask = fixture.rectangle(56, 32, 104, 88))
        val observation = frame.result.observations.single()
        assertEquals(MaskDepthEstimator.Status.KNOWN, observation.depth.status)
        val points = CapturedUnknownSpatialSupport(frame.capture, null).points(observation.depth)
        assertTrue(points.size >= 8)
        for (point in points) {
            // Captured H is u = x / 160 + .1, v = y / 120. Pixel centers invert to
            // x = 4 * depthX + 2 - 16 and y = 4 * depthY + 2, not RGB-grid indices.
            assertEquals(2, (point.imageX + 16) % 4)
            assertEquals(2, point.imageY % 4)
            assertEquals(-1f, point.pointInAnchor.x, 0.00001f)
            assertEquals(1.5f - (point.imageY - 60f) * 2f / 100f, point.pointInAnchor.y, 0.00001f)
            assertEquals(2f - (point.imageX - 80f) * 2f / 120f, point.pointInAnchor.z, 0.00001f)
        }
        assertTrue(points.all { observation.mask.contains(it.imageX, it.imageY) })
    }

    @Test fun briefingRangeUsesSpatialSurfaceWithoutMedianFallbackForRawAndFull() {
        for (full in listOf(false, true)) {
            val fixture = UnknownProducerFixture()
            val frame = (0..5).map { fixture.process(it * 200L, 1_000, fullOnly = full) }.last()
            val observation = frame.result.observations.single()
            val output = frame.result.objects.single()
            assertNotNull(output.measuredSurfaceRangeM)
            assertEquals(observation.spatialEvidence!!.nearestReliableRangeM!!, output.measuredSurfaceRangeM!!, .00001f)
            assertEquals(if (full) DepthSource.ARCORE_FULL_DEPTH else DepthSource.ARCORE_RAW_DEPTH, output.source)
        }
        val fixture = UnknownProducerFixture()
        val pose = fixture.pose(0L).copy(imageProjection = null)
        val unsupported = fixture.process(0L, pose = pose).result.objects.single()
        assertNull(unsupported.measuredSurfaceRangeM)
    }

    @Test fun offAxisAxialDepthBelowThreeMetersDisplaysWithoutRadiallyDistantWarning() {
        val fixture = UnknownProducerFixture(80, 60)
        val mask = fixture.rectangle(53, 15, 64, 45)
        val far = (0..5).map { fixture.process(it * 200L, 2_950, mask = mask) }.last()
        val observation = far.result.observations.single()
        assertEquals(MaskDepthEstimator.Status.KNOWN, observation.depth.status)
        assertTrue(requireNotNull(observation.depth.axialDepthM) < 3.0)
        // Erosion leaves x >= 54.5; even its closest possible y is > 3 m radially.
        val expectedMinimum = sqrt(2.95f * 2.95f + ((54.5f - 40f) * 2.95f / 64f).let { it * it })
        assertTrue(expectedMinimum > 3f)
        assertTrue(requireNotNull(observation.spatialEvidence?.nearestReliableRangeM) > 3f)
        assertTrue(observation.walkingSelection!!.show)
        assertFalse(observation.walkingSelection!!.warningCandidate)
        assertFalse(far.result.objects.single().walkingObstacleCandidate)
        assertNull(far.result.objects.single().userFacing.message)

        val nearFixture = UnknownProducerFixture(80, 60)
        val near = (0..5).map { nearFixture.process(it * 200L, 2_700, mask = mask) }.last()
        assertTrue(requireNotNull(near.result.observations.single().spatialEvidence?.nearestReliableRangeM) < 3f)
        assertTrue(near.result.observations.single().walkingSelection!!.show)
        assertTrue(near.result.objects.single().walkingObstacleCandidate)
    }

    @Test fun physicalFiveMeterDisplayBoundaryIsInclusiveAndFivePointZeroZeroOneIsExcluded() {
        for ((mm, expectedShow) in listOf(3_000 to true, 3_001 to true, 5_000 to true, 5_001 to false)) {
            val fixture = UnknownProducerFixture()
            val frame = (0..5).map { index ->
                val at = index * 200L
                val pose = fixture.pose(at)
                fixture.process(at, mm, pose = pose.copy(imageProjection = pose.imageProjection!!.copy(fx = 1_000_000f, fy = 1_000_000f)))
            }.last()
            assertEquals(mm / 1_000f, frame.result.observations.single().spatialEvidence!!.nearestReliableRangeM!!, 0.000001f)
            assertEquals("depth=$mm mm", expectedShow, frame.result.observations.single().walkingSelection!!.show)
        }
    }

    @Test fun mismatchedProjectionOrSingularCalibrationCannotProduceSpatialMetricEvidence() {
        for (boundary in listOf("projection", "singular")) {
            val fixture = UnknownProducerFixture()
            val pose = fixture.pose(0L).let {
                if (boundary == "projection") it.copy(imageProjection = it.imageProjection!!.copy(imageWidth = 80)) else it
            }
            val frame = fixture.process(0L, pose = pose,
                matrix = if (boundary == "singular") DoubleArray(9) else fixture.matrix())
            val observation = frame.result.observations.single()
            assertTrue(boundary, CapturedUnknownSpatialSupport(frame.capture, null).points(observation.depth).isEmpty())
            assertNull(boundary, observation.spatialEvidence?.nearestReliableRangeM)
            assertFalse(boundary, observation.walkingSelection!!.show)
        }
    }

    @Test fun mismatchedConfidenceGridAndForeignMaskGeometryAreRejected() {
        val fixture = UnknownProducerFixture()
        val token = fixture.token(0L)
        val snapshot = fixture.snapshot(0L).copy(rawConfidence = ConfidenceImage8(20, 16, ByteArray(320)))
        assertNull(FrozenUnknownDepthCapture.freeze(token, snapshot, fixture.matrix(), token.frameId))
        val foreign = UnknownProducerFixture(80, 60).rectangle(20, 10, 60, 50)
        val rejected = fixture.process(0L, mask = foreign).result
        assertEquals("mask_image_dimensions_mismatch", rejected.rejectionReason)
        assertTrue(rejected.objects.isEmpty())
        assertTrue(rejected.observations.isEmpty())
    }

    @Test fun actualResamplingRetainsTwoCentimeterProtrusionBetweenUniformSamplePositions() {
        val fixture = UnknownProducerFixture(128, 128)
        val mask = fixture.rectangle(34, 40, 94, 80)
        val pose = fixture.pose(0L).copy(positionY = 1.5f, forwardY = -1f, forwardZ = 0f,
            imageProjection = CameraImageProjection(128, 128, 64f, 48f, 64f, 96f,
                1f, 0f, 0f, 0f, 0f, -1f),
            horizontalPlaneCandidates = listOf(CapturedHorizontalPlane(7L, fixture.sourceMs(0L),
                listOf(Vec3(-4f, 0f, -4f), Vec3(4f, 0f, -4f), Vec3(4f, 0f, 4f), Vec3(-4f, 0f, 4f)))))
        val floor = fixture.process(0L, 1_500, mask = mask, pose = pose)
        val observation = floor.result.observations.single()
        assertEquals(MaskDepthEstimator.Status.KNOWN, observation.depth.status)
        val support = CapturedUnknownSpatialSupport(floor.capture, Vec3(0f, 0f, -1f))
        assertEquals(UnknownSpatialDisposition.FLAT_FLOOR,
            support.evaluate(observation.depth, true, observation.mask)!!.disposition)
        val indices = observation.depth.components.single().inlierDepthPixelIndices()
        assertTrue(indices.size > 512)
        val step = ceil(indices.size / 256.0).toInt()
        val bump = indices.withIndex().first { (ordinal, cell) ->
            ordinal % step != 0 && cell % 128 in 60..68 && cell / 128 in 55..65
        }.value
        val raisedFixture = UnknownProducerFixture(128, 128)
        val depths = IntArray(128 * 128) { 1_500 }.also { it[bump] = 1_480 }
        val raised = raisedFixture.process(0L, 1_500, mask = mask, pose = pose, values = depths)
        val raisedObservation = raised.result.observations.single()
        assertTrue("The real robust estimator must still represent this supported low protrusion",
            bump in raisedObservation.depth.components.single().inlierDepthPixelIndices())
        val raisedSupport = CapturedUnknownSpatialSupport(raised.capture, Vec3(0f, 0f, -1f))
        val sampled = raisedSupport.points(raisedObservation.depth, raisedObservation.mask)
        assertTrue("Uniform-only resampling would lose this cell", sampled.any { it.imageX == bump % 128 && it.imageY == bump / 128 })
        assertEquals(.02f, sampled.maxOf { it.pointInAnchor.y }, .001f)
        assertEquals(UnknownSpatialDisposition.CORRIDOR_OBSTACLE,
            raisedSupport.evaluate(raisedObservation.depth, true, raisedObservation.mask)!!.disposition)

        // Also let the producer derive travel direction from same-reference camera displacement.
        // The floor and raised scene use identical poses, masks, calibration and sampling cadence.
        fun movingPose(index: Int): CameraPoseEvidence = pose.copy(timestampMs = fixture.sourceMs(index * 200L),
            positionZ = -index * .06f, horizontalPlaneCandidates = pose.horizontalPlaneCandidates.map {
                it.copy(captureTimestampMs = fixture.sourceMs(index * 200L))
            })
        val floorAfterTravel = (1..5).map { index ->
            fixture.process(index * 200L, 1_500, mask = mask, pose = movingPose(index))
        }.last()
        val raisedAfterTravel = (1..5).map { index ->
            raisedFixture.process(index * 200L, 1_500, mask = mask, pose = movingPose(index), values = depths)
        }.last()
        assertEquals(UnknownSpatialDisposition.FLAT_FLOOR,
            floorAfterTravel.result.observations.single().spatialEvidence!!.disposition)
        assertFalse(floorAfterTravel.result.observations.single().walkingSelection!!.show)
        assertEquals(UnknownSpatialDisposition.CORRIDOR_OBSTACLE,
            raisedAfterTravel.result.observations.single().spatialEvidence!!.disposition)
        assertTrue(raisedAfterTravel.result.observations.single().walkingSelection!!.show)
        assertTrue(raisedAfterTravel.result.observations.single().walkingSelection!!.warningCandidate)
    }

    @Test fun robustRejectedProtrusionStillPreventsFloorExclusionWithoutReplacingMeasuredRange() {
        val fixture = UnknownProducerFixture(128, 128)
        val mask = fixture.rectangle(34, 40, 94, 80)
        val bump = 60 * 128 + 64
        val depths = IntArray(128 * 128) { 1_500 }.also { it[bump] = 1_200 }
        val frame = (0..5).map { index ->
            val at = index * 200L
            val pose = fixture.pose(at).copy(positionY = 1.5f, positionZ = -index * .06f,
                forwardY = -1f, forwardZ = 0f,
                imageProjection = CameraImageProjection(128, 128, 64f, 48f, 64f, 96f,
                    1f, 0f, 0f, 0f, 0f, -1f),
                horizontalPlaneCandidates = listOf(CapturedHorizontalPlane(7L, fixture.sourceMs(at),
                    listOf(Vec3(-4f, 0f, -4f), Vec3(4f, 0f, -4f), Vec3(4f, 0f, 4f), Vec3(-4f, 0f, 4f)))))
            fixture.process(at, 1_500, pose = pose, mask = mask, values = depths)
        }.last()
        val observation = frame.result.observations.single()
        assertEquals(MaskDepthEstimator.Status.KNOWN, observation.depth.status)
        assertFalse(bump in observation.depth.components.single().inlierDepthPixelIndices())
        assertEquals(1.5, observation.depth.axialDepthM!!, 0.00001)
        val support = CapturedUnknownSpatialSupport(frame.capture, Vec3(0f, 0f, -1f))
        val robustPoints = support.points(observation.depth, observation.mask)
        assertTrue(robustPoints.all { kotlin.math.abs(it.pointInAnchor.y) < .001f })
        val robustOnly = UnknownSpatialRelevance.evaluate(robustPoints.map { it.spatial() },
            UnknownSpatialContext(frame.capture.motionContext.cameraPoseEvidence!!, Vec3(0f, 1f, 0f),
                frame.capture.frameTimestampMs, true, true, Vec3(0f, 0f, -1f)))
        assertEquals(robustOnly.nearestReliableRangeM!!, observation.spatialEvidence!!.nearestReliableRangeM!!, .00001f)
        assertEquals(UnknownSpatialDisposition.CORRIDOR_OBSTACLE, observation.spatialEvidence!!.disposition)
        assertTrue(observation.walkingSelection!!.show)
        assertTrue(observation.walkingSelection!!.warningCandidate)
    }

    @Test fun independentWarningRecognizesNarrowGroundWithoutUsingErodedSupportOrFullDepth() {
        val at = 0L
        for (case in listOf("floor", "stale_plane", "full", "edge_protrusion")) {
            val fixture = UnknownProducerFixture(128, 128, frozenProximityOnly = true)
            val pose = floorPose(fixture, at)
            val values = floorDepths().also { depths ->
                // Outside the sampler's eroded interior, yet inside the actual foreground.
                if (case == "edge_protrusion") depths[84 * 128 + 64] -= 28
            }
            val result = fixture.process(at, pose = if (case == "stale_plane") pose.copy(
                horizontalPlaneCandidates = pose.horizontalPlaneCandidates.map {
                    it.copy(captureTimestampMs = it.captureTimestampMs - 1)
                }) else pose, mask = fixture.rectangle(52, 84, 76, 92),
                values = values, fullOnly = case == "full").result
            val observation = result.observations.single()
            assertEquals(case, MaskDepthEstimator.Status.KNOWN, observation.depth.status)
            assertTrue(case, observation.depth.support.robustInlierMaskFraction() < .90)
            assertNotEquals(case, UnknownSpatialDisposition.FLAT_FLOOR, observation.spatialEvidence?.disposition)
            val output = admittedIndependentWarning(result)
            val now = result.token.capturedElapsedNs / 1_000_000L + 50L
            assertEquals(case, case == "floor", output.confirmedFloorOnly)
            assertEquals(case, if (case == "floor") MeasuredProximityRejection.CONFIRMED_FLOOR_ONLY else null,
                output.measuredProximityRejection(now))
            if (case == "floor") assertNull(output.proximityFeedbackOutput(now))
            else assertNotNull(case, output.proximityFeedbackOutput(now))
        }
    }

    @Test fun nearerMeasuredGroundCannotHideTheSeparateRaisedRegionOfTheSameMask() {
        val fixture = UnknownProducerFixture(128, 128, frozenProximityOnly = true)
        val values = floorDepths().also { depths ->
            for (y in 42 until 50) for (x in 52 until 76) depths[y * 128 + x] = 1_900
        }
        val mask = fixture.rectangle(52, 42, 76, 92, foreground = { _, y -> y < 50 || y >= 84 })
        val result = listOf(0L, 350L, 700L).map { at ->
            fixture.process(at, pose = floorPose(fixture, at), mask = mask, values = values)
        }.last().result
        val observation = result.observations.single()
        assertEquals(2, observation.depth.components.size)
        assertTrue(observation.depth.componentDepthConflict)
        assertTrue(observation.depth.components.minOf { requireNotNull(it.axialDepthM) } < 1.65)
        assertTrue(requireNotNull(observation.spatialEvidence?.nearestReliableRangeM) <
            requireNotNull(observation.proximitySpatialEvidence?.nearestReliableRangeM))
        val output = admittedIndependentWarning(result)
        assertEquals(1.9f, output.riskDistanceM!!, .001f)
        assertFalse(output.confirmedFloorOnly)
        assertNotNull(output.proximityFeedbackOutput(result.token.capturedElapsedNs / 1_000_000L + 50L))
    }

    @Test fun raisedNearerLayerInsideConnectedGroundMaskKeepsItsIndependentWarning() {
        val fixture = UnknownProducerFixture(128, 128, frozenProximityOnly = true)
        val at = 0L
        val values = floorDepths().also { depths ->
            for (y in 77 until 86) for (x in 58 until 70) depths[y * 128 + x] = 1_180
        }
        val result = fixture.process(at, pose = floorPose(fixture, at), mask = fixture.rectangle(41, 72, 87, 92),
            values = values).result
        assertEquals(108, result.observations.single().depth.nearerLayers.single().inlierPixels)
        val output = admittedIndependentWarning(result)
        assertEquals(1.18f, output.riskDistanceM!!, .001f)
        assertFalse(output.confirmedFloorOnly)
        assertNotNull(output.proximityFeedbackOutput(result.token.capturedElapsedNs / 1_000_000L + 50L))
    }

    private fun floorPose(fixture: UnknownProducerFixture, at: Long): CameraPoseEvidence {
        val axis = sqrt(.5f)
        return fixture.pose(at).copy(forwardY = -axis, forwardZ = -axis,
            imageProjection = CameraImageProjection(128, 128, 64f, 64f, 64f, 64f,
                1f, 0f, 0f, 0f, axis, -axis),
            horizontalPlaneCandidates = listOf(CapturedHorizontalPlane(7L, fixture.sourceMs(at),
                listOf(Vec3(-4f, 0f, -4f), Vec3(4f, 0f, -4f), Vec3(4f, 0f, 4f), Vec3(-4f, 0f, 4f)))))
    }

    private fun floorDepths(): IntArray = IntArray(128 * 128) { cell ->
        // Intersection of the calibrated pixel-center ray with horizontal ground at y=0.
        (1_500f / (sqrt(.5f) * (1f + (cell / 128 + .5f - 64f) / 64f))).roundToInt().coerceAtMost(15_000)
    }

    private fun admittedIndependentWarning(result: UnknownDepthFrameResult): TrackedObjectDepth {
        val epoch = WalkRuntimeEpoch("ground-warning", 1)
        val token = result.token
        val now = token.capturedElapsedNs / 1_000_000L + 50L
        return requireNotNull(UnknownObjectFeedbackPolicy(frozenProximityOnly = true).admit(
            result.independentWarningObjectsByMaskIndex.values.toList(), token.frameId, token.frameId / 1_000_000L,
            token.capturedElapsedNs, now, epoch, epoch, now)).outputs.single()
    }

    @Test fun smallContiguousNearSurfaceCreatesScopedWarningAfterThreeIndependentFrames() {
        for (fullOnly in listOf(false, true)) {
            val fixture = UnknownProducerFixture(200, 200)
            val values = nearSurfaceDepths { x, y -> x in 94..105 && y in 94..105 }
            val frames = listOf(0L, 350L, 700L).map { at ->
                fixture.process(at, 3_200, mask = fixture.rectangle(40, 60, 160, 140),
                    values = values, fullOnly = fullOnly)
            }
            assertTrue(frames.take(2).all { frame -> frame.result.proximityObjects.none { it.walkingObstacleCandidate } })
            val result = frames.last().result
            val observation = result.observations.single()
            assertEquals("fullOnly=$fullOnly", MaskDepthEstimator.Status.PARTIAL, observation.depth.status)
            assertNull(observation.depth.axialDepthM)
            val layer = observation.depth.nearerLayers.single()
            assertEquals(144, layer.inlierPixels)
            assertTrue(layer.interiorFraction < .10)
            assertEquals(2.5, layer.axialDepthM, 0.0001)
            assertTrue(requireNotNull(observation.spatialEvidence?.nearestReliableRangeM) <= 3f)
            assertTrue(observation.walkingSelection!!.show)
            assertTrue(observation.walkingSelection!!.warningCandidate)
            val region = result.proximityObjects.single()
            assertNotEquals(observation.trackId, region.trackId)
            assertEquals(if (fullOnly) DepthSource.ARCORE_FULL_DEPTH else DepthSource.ARCORE_RAW_DEPTH, region.source)
            assertEquals(3, region.trackAgeFrames)
            assertEquals(700L, region.trackStableMs)
            assertEquals(144, region.validSampleCount)
            assertEquals(2.5f, requireNotNull(region.riskDistanceM), .0001f)
            assertTrue(region.walkingObstacleCandidate)
            assertNotNull(region.userFacing.message)
            assertNull(region.approachSpeedMps)
            assertNull(region.timeToCollisionMs)
            assertTrue(result.objects.all { !it.walkingObstacleCandidate && it.riskDistanceM == null })
        }
    }

    @Test fun scatteredNearNoiseAndSubminimumContiguousRegionsCannotCreateWarnings() {
        val cases: List<Pair<String, (Int, Int) -> Boolean>> = listOf(
            "144 isolated pixels" to { x, y -> x in 76..120 && y in 76..120 && (x - 76) % 4 == 0 && (y - 76) % 4 == 0 },
            "29 contiguous pixels" to { x, y -> (x in 97..101 && y in 97..101) || (x in 97..100 && y == 102) },
        )
        for (fullOnly in listOf(false, true)) for ((name, foreground) in cases) {
            val fixture = UnknownProducerFixture(200, 200)
            val values = nearSurfaceDepths(foreground)
            assertEquals(if (name.startsWith("144")) 144 else 29, values.count { it == 2_500 })
            listOf(0L, 350L, 700L).forEach { at ->
                val result = fixture.process(at, 3_200, mask = fixture.rectangle(40, 60, 160, 140),
                    values = values, fullOnly = fullOnly).result
                assertTrue("$name fullOnly=$fullOnly", result.observations.single().depth.nearerLayers.isEmpty())
                assertTrue(result.proximityObjects.isEmpty())
                if (result.observations.single().walkingSelection!!.show) {
                    assertTrue(requireNotNull(result.observations.single().spatialEvidence?.nearestReliableRangeM) in 3f..5f)
                }
                assertFalse(result.observations.single().walkingSelection!!.warningCandidate)
                assertTrue(result.objects.all { !it.walkingObstacleCandidate && it.userFacing.message == null })
            }
        }
    }

    @Test fun lowConfidenceLocalPatchAndSubminimumFullDepthPatchCannotCreateWarnings() {
        for (fullOnly in listOf(false, true)) {
            val fixture = UnknownProducerFixture(200, 200)
            val foreground: (Int, Int) -> Boolean = if (fullOnly) {
                { x, y -> x in 97..103 && y in 97..103 } // 49 < 50 smoothed-depth cells.
            } else { { x, y -> x in 94..105 && y in 94..105 } }
            val values = nearSurfaceDepths(foreground)
            val confidence = ByteArray(200 * 200) { index ->
                (if (foreground(index % 200, index / 200)) 191 else 255).toByte()
            }
            val result = listOf(0L, 350L, 700L).map { at ->
                fixture.process(at, 3_200, mask = fixture.rectangle(40, 60, 160, 140),
                    values = values, fullOnly = fullOnly, confidenceValues = confidence)
            }.last().result
            assertTrue("fullOnly=$fullOnly", result.observations.single().depth.nearerLayers.isEmpty())
            assertTrue(result.proximityObjects.isEmpty())
            assertTrue(result.observations.single().walkingSelection!!.show)
            assertFalse(result.observations.single().walkingSelection!!.warningCandidate)
            assertTrue(result.objects.all { !it.walkingObstacleCandidate && it.userFacing.message == null })
        }
    }

    @Test fun exactlyThirtyRawAndFiftyFullSupportedCellsReachMeasuredRegionEligibility() {
        for (fullOnly in listOf(false, true)) {
            val fixture = UnknownProducerFixture(200, 200)
            val rows = if (fullOnly) 10 else 6
            val expectedCount = if (fullOnly) 50 else 30
            val foreground: (Int, Int) -> Boolean = { x, y -> x in 97..101 && y in 95 until 95 + rows }
            val values = nearSurfaceDepths(foreground)
            val confidence = ByteArray(200 * 200) { index ->
                (if (foreground(index % 200, index / 200)) 192 else 255).toByte()
            }
            val result = listOf(0L, 350L, 700L).map { at ->
                fixture.process(at, 3_200, mask = fixture.rectangle(40, 60, 160, 140),
                    values = values, fullOnly = fullOnly, confidenceValues = confidence)
            }.last().result
            assertEquals(expectedCount, result.observations.single().depth.nearerLayers.single().inlierPixels)
            val region = result.proximityObjects.single()
            assertEquals(expectedCount, region.validSampleCount)
            assertTrue(UnknownObjectFeedbackPolicy.hasMeasuredDistance(region))
            assertTrue("fullOnly=$fullOnly", result.observations.single().walkingSelection!!.show)
            assertTrue("fullOnly=$fullOnly", region.walkingObstacleCandidate)
            assertNotNull(region.userFacing.message)
        }
    }

    private fun nearSurfaceDepths(foreground: (Int, Int) -> Boolean) =
        IntArray(200 * 200) { if (foreground(it % 200, it / 200)) 2_500 else 3_200 }
}

/** Synthetic raw arrays and camera calibration; all output evidence is produced by production code. */
internal class UnknownProducerFixture(
    val width: Int = 40,
    val height: Int = 32,
    val depthWidth: Int = width,
    val depthHeight: Int = height,
    val knownPhysicalPoint: Boolean = false,
    frozenProximityOnly: Boolean = false,
) {
    private var clock = 100_050L
    private val pipeline = UnknownObjectDepthPipeline(elapsedRealtimeMs = { clock }, frozenProximityOnly = frozenProximityOnly)
    private val pointId = VisualMaterialPointId()
    /** Only fixtures explicitly declaring this fixed uniform-depth scene use this point. */
    fun point(atMs: Long, cpuClockOffsetMs: Long = 0L): UnknownMaterialPointObservation {
        val token = token(atMs, cpuClockOffsetMs)
        val key = VisualFrameKey(token.sessionEpoch, token.frameId, token.cpuImageTimestampNs,
            token.capturedElapsedNs / 1_000_000L, 1L)
        return UnknownMaterialPointObservation(token, 0, VisualMaterialPoint(pointId, key, Point2(.5f, .5f)))
    }
    fun sourceMs(atMs: Long) = 10_000L + atMs
    fun token(atMs: Long, cpuClockOffsetMs: Long = 0L) = FastSamFrameToken(
        FastSamFrameToken.Source.LIVE_CAMERA, 1L, sourceMs(atMs) * 1_000_000L,
        sourceMs(atMs) * 1_000_000L, (sourceMs(atMs) + cpuClockOffsetMs) * 1_000_000L,
        (100_000L + atMs) * 1_000_000L, "producer-calibration", width, height)
    fun matrix() = doubleArrayOf(1.0 / width, 0.0, 0.0, 0.0, 1.0 / height, 0.0, 0.0, 0.0, 1.0)
    fun pose(atMs: Long) = CameraPoseEvidence(7L, sourceMs(atMs), 0f, 1.5f, 0f, 0f, 0f, -1f,
        CameraImageProjection(width, height, width * .8f, height.toFloat(), width / 2f, height / 2f,
            1f, 0f, 0f, 0f, 1f, 0f), gravityUpInAnchor = Vec3(0f, 1f, 0f))
    fun snapshot(atMs: Long, millimeters: Int? = 2_000, pose: CameraPoseEvidence = pose(atMs),
                 values: IntArray? = null, cpuClockOffsetMs: Long = 0L): DepthFrameSnapshot {
        val token = token(atMs, cpuClockOffsetMs)
        return DepthFrameSnapshot(token.cameraTimestampNs,
            millimeters?.let { mm -> DepthImage16(depthWidth, depthHeight, values ?: IntArray(depthWidth * depthHeight) { mm }) },
            millimeters?.let { ConfidenceImage8(depthWidth, depthHeight, ByteArray(depthWidth * depthHeight) { 255.toByte() }) },
            fullDepth = null, rawDepthTimestampNs = token.cpuImageTimestampNs.takeIf { millimeters != null },
            cameraPoseEvidence = pose, cameraImageTimestampNs = token.cpuImageTimestampNs,
            rawConfidenceTimestampNs = token.cpuImageTimestampNs.takeIf { millimeters != null })
    }
    fun rectangle(left: Int = width / 4, top: Int = height / 4,
                  right: Int = width * 3 / 4, bottom: Int = height * 3 / 4,
                  foreground: ((Int, Int) -> Boolean)? = null): InstanceMask {
        val bits = BitSet((right - left) * (bottom - top))
        if (foreground == null) bits.set(0, (right - left) * (bottom - top))
        else for (y in top until bottom) for (x in left until right) {
            if (foreground(x, y)) bits.set((y - top) * (right - left) + x - left)
        }
        return InstanceMask::class.java.declaredConstructors.single().also { it.isAccessible = true }
            .newInstance(width, height, left, top, right, bottom, bits.cardinality(), 17,
                left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), .99f, bits) as InstanceMask
    }
    data class Frame(val capture: FrozenUnknownDepthCapture, val result: UnknownDepthFrameResult)
    fun process(atMs: Long, millimeters: Int? = 2_000, pose: CameraPoseEvidence = pose(atMs),
                matrix: DoubleArray? = matrix(), mask: InstanceMask = rectangle(), values: IntArray? = null,
                cpuClockOffsetMs: Long = 0L, deliveryDelayMs: Long = 50L, fullOnly: Boolean = false,
                confidenceValues: ByteArray? = null,
                pointEvidence: UnknownMaterialPointObservation? =
                    if (knownPhysicalPoint) point(atMs, cpuClockOffsetMs) else null): Frame {
        val token = token(atMs, cpuClockOffsetMs)
        var snapshot = snapshot(atMs, millimeters, pose, values, cpuClockOffsetMs)
        if (confidenceValues != null) snapshot = snapshot.copy(rawConfidence = ConfidenceImage8(depthWidth, depthHeight, confidenceValues))
        if (fullOnly) snapshot = snapshot.copy(rawDepth = null, rawConfidence = null,
            fullDepth = snapshot.rawDepth, fullDepthTimestampNs = token.cpuImageTimestampNs,
            rawDepthTimestampNs = null, rawConfidenceTimestampNs = null)
        val capture = requireNotNull(FrozenUnknownDepthCapture.freeze(token,
            snapshot, matrix, token.frameId))
        clock = token.capturedElapsedNs / 1_000_000L + deliveryDelayMs
        return Frame(capture, pipeline.process(capture, token, listOf(mask), clock,
            materialPointsByMaskIndex = pointEvidence?.let { mapOf(0 to it) } ?: emptyMap()))
    }
}

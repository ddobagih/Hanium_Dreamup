package kr.co.hanium.dreamup.walksafe.depth.unknown

import kr.co.hanium.dreamup.walksafe.depth.*
import org.junit.Assert.*
import org.junit.Test

class UnknownMeasuredFiveMeterTest {
    private fun frame(mm: Int?, full: Boolean = false, delay: Long = 50L): UnknownProducerFixture.Frame {
        val f = UnknownProducerFixture()
        return (0..5).map { index ->
            val at = index * 200L
            val pose = f.pose(at)
            f.process(at, mm, fullOnly = full, deliveryDelayMs = delay,
                pose = pose.copy(imageProjection = pose.imageProjection!!.copy(fx = 1_000_000f, fy = 1_000_000f)))
        }.last()
    }
    @Test fun measuredRawAndFullDisplayThroughFiveInclusiveWithoutExtendingWarningAuthority() {
        for (full in listOf(false, true)) for (mm in listOf(3000, 3010, 4990, 5000, 5010)) {
            val result = frame(mm, full).result
            val observation = result.observations.single()
            val output = result.objects.single()
            assertEquals(DepthAvailability.MEASURED, output.depthAvailability)
            assertEquals(if (full) DepthSource.ARCORE_FULL_DEPTH else DepthSource.ARCORE_RAW_DEPTH, output.source)
            assertEquals(mm / 1000f, observation.spatialEvidence!!.nearestReliableRangeM!!, .000001f)
            assertEquals("full=$full mm=$mm", mm <= 5000, observation.walkingSelection!!.show)
            if (mm > 3000) {
                assertFalse(observation.walkingSelection!!.warningCandidate)
                assertFalse(output.walkingObstacleCandidate)
                assertNull(output.userFacing.message)
            }
            assertEquals(result.token.frameId, output.frameId)
            assertEquals(result.token.cameraTimestampNs / 1_000_000L, output.timestampMs)
        }
    }
    @Test fun supportedPartialRegionBetweenThreeAndFiveMetersSurvivesActualPipeline() {
        for (full in listOf(false, true)) {
            val f = UnknownProducerFixture(200, 200)
            val values = IntArray(200 * 200) { i -> if (i % 200 in 94..105 && i / 200 in 94..105) 4500 else 6000 }
            val frame = listOf(0L, 350L, 700L).map { at ->
                val pose = f.pose(at)
                f.process(at, 6000, values = values, fullOnly = full, mask = f.rectangle(40, 60, 160, 140),
                    pose = pose.copy(imageProjection = pose.imageProjection!!.copy(fx = 1_000_000f, fy = 1_000_000f)))
            }.last()
            assertTrue(frame.result.proximityObjects.isNotEmpty())
            assertTrue(frame.result.observations.single().walkingSelection!!.show)
            assertFalse(frame.result.observations.single().walkingSelection!!.warningCandidate)
            assertTrue(frame.result.proximityObjects.all { !it.walkingObstacleCandidate && it.userFacing.message == null })
        }
    }
    @Test fun qualifiedNormalDisplayBatchKeepsOriginalCaptureAndCannotEmitWarnings() {
        val frame = frame(4990)
        val output = frame.result.objects.single()
        val token = frame.result.token
        val epoch = kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch("five-meter-test", 1L)
        val now = token.capturedElapsedNs / 1_000_000L + 50L
        fun admit(candidate: TrackedObjectDepth = output, current: kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch? = epoch,
                  at: Long = now, ids: Set<String> = setOf(output.trackId)) = UnknownObjectFeedbackPolicy().admit(
            listOf(candidate), token.frameId, token.cameraTimestampNs / 1_000_000L, token.capturedElapsedNs,
            now, epoch, current, at, qualifiedDisplayTrackIds = ids)
        val batch = requireNotNull(admit())
        assertEquals(token.frameId, batch.sourceFrameId)
        assertEquals(token.capturedElapsedNs, batch.sourceCapturedAtElapsedRealtimeNs)
        assertFalse(batch.outputs.single().walkingObstacleCandidate)
        assertNull(batch.outputs.single().userFacing.message)
        assertNull(admit(ids = emptySet()))
        assertNull(admit(current = null))
        assertNull(admit(at = now + 801L))
        assertNull(admit(output.copy(frameId = token.frameId + 1L)))
        assertNull(admit(output.copy(validSampleCount = 0)))
        assertNull(admit(output.copy(source = DepthSource.UNKNOWN)))
        assertNull(admit(output.copy(rayDistanceM = 5.01f)))
    }
    @Test fun missingZeroAndExpiredDepthDoNotGainDisplayAuthority() {
        for (mm in listOf(null, 0)) {
            val result = frame(mm).result
            assertTrue(result.observations.all { it.walkingSelection?.show != true })
            assertTrue(result.objects.all { !it.walkingObstacleCandidate })
        }
        val stale = frame(4990, delay = 1001L).result
        assertEquals("source_frame_expired", stale.rejectionReason)
        assertTrue(stale.objects.isEmpty())
    }
    @Test fun nonMetricInvalidRangeAndPartialCoverageStayClosed() {
        val result = frame(4990).result
        val observation = result.observations.single()
        val output = result.objects.single()
        for (range in listOf(null, 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, 5.01f)) {
            assertFalse(UnknownWalkingObstaclePolicy.select(observation.mask, output.copy(rayDistanceM = range), 0).show)
        }
        for (source in DepthSource.entries.filter { !it.metric }) {
            assertFalse(UnknownWalkingObstaclePolicy.select(observation.mask, output.copy(source = source), 0).show)
        }
        assertFalse(UnknownWalkingObstaclePolicy.select(observation.mask, output, 0,
            suppressionReason = "mask_outside_calibrated_depth_coverage").show)
    }
    @Test fun foreignCaptureTokenCannotProduceMetricResults() {
        val f = UnknownProducerFixture()
        val frame = f.process(0L, 4990)
        val pipeline = UnknownObjectDepthPipeline({ 100_050L })
        val result = pipeline.process(frame.capture, f.token(200L), listOf(f.rectangle()), 100_050L)
        assertEquals("capture_token_mismatch", result.rejectionReason)
        assertTrue(result.objects.isEmpty())
    }
}

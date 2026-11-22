package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.depth.*
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownProducerFixture
import org.junit.Assert.*
import org.junit.Test

class ObstacleDistanceBriefingTest {
    private fun observed(): TrackedObjectDepth {
        val fixture = UnknownProducerFixture()
        val frame = (0..5).map { fixture.process(it * 200L, 1_000) }.last()
        val token = frame.capture.token
        val epoch = kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch("test", 1L)
        return requireNotNull(UnknownObjectFeedbackPolicy().admit(frame.result.objects,
            token.frameId, token.cameraTimestampNs / 1_000_000L, token.capturedElapsedNs,
            101_050L, epoch, epoch, 101_050L)).outputs.single()
    }

    @Test fun actualMeasuredSurfaceReachesBriefingWithoutChangingRiskIdentity() {
        val output = observed()
        val policy = WalkSafeFeedbackPolicy()
        val action = requireNotNull(policy.evaluate(output.toFeedbackCandidate(), true, 101_050L))
        assertTrue(action.message.startsWith("멈추세요."))
        assertEquals("카메라 기준 약 1점0미터, 감지된 표면까지입니다.", output.distanceBriefingFor(action, 101_050L))
        val updated = output.copy(measuredSurfaceRangeM = 1.25f)
        assertEquals(output.toFeedbackCandidate()!!.deliveryKey, updated.toFeedbackCandidate()!!.deliveryKey)
        assertEquals(output.riskDistanceM, updated.riskDistanceM)
        assertEquals(output.timeToCollisionMs, updated.timeToCollisionMs)
        assertTrue(updated.distanceBriefingFor(action, 101_050L)!!.contains("1점3미터"))
        assertNull(policy.evaluate(updated.toFeedbackCandidate(), true, 101_051L))
    }

    @Test fun unavailableSurfaceNeverBorrowsAnotherDistanceAndExpiredOrForeignEvidenceCannotBeUsed() {
        val output = observed()
        val action = requireNotNull(WalkSafeFeedbackPolicy().evaluate(output.toFeedbackCandidate(), true, 101_050L))
        assertNotNull(output.riskDistanceM)
        assertNotNull(output.rayDistanceM)
        assertNull(output.copy(measuredSurfaceRangeM = null).distanceBriefingFor(action, 101_050L))
        assertNull(output.copy(measuredSurfaceRangeM = Float.NaN).distanceBriefingFor(action, 101_050L))
        assertNull(output.copy(trackId = "other").distanceBriefingFor(action, 101_050L))
        assertNull(output.copy(depthAvailability = DepthAvailability.PREDICTED).distanceBriefingFor(action, 101_050L))
        assertNull(output.copy(source = DepthSource.POLYGON_TREND_PSEUDO_DEPTH).distanceBriefingFor(action, 101_050L))
        assertNull(output.distanceBriefingFor(action, 101_801L))
        assertNotNull(output.distanceBriefingFor(action, 101_800L))
        // Original warning still exists when there is no numeric evidence.
        assertEquals(action.message, output.copy(measuredSurfaceRangeM = null).toFeedbackCandidate()!!.message)
    }

    @Test fun sharedSurfaceRuleIgnoresIsolatedNearOutlierButDoesNotUseMedian() {
        assertEquals(1.8f, nearestCoherentMeasuredRange(listOf(.4f, 1.8f, 1.82f, 1.85f, 3f, 3f, 3f))!!, .00001f)
        assertNull(nearestCoherentMeasuredRange(listOf(1f, 2f, 3f, Float.NaN)))
    }

    @Test fun separatedReturnsAtTheSameRangeCannotBecomeASpokenSurface() {
        assertEquals(2f, namedSurfaceRange(setOf(4 to 4, 11 to 11, 17 to 17))!!, .001f)
    }

    @Test fun contiguousNearReturnsKeepTheNearerSpokenSurface() {
        assertEquals(1.8f, namedSurfaceRange(setOf(9 to 10, 10 to 10, 11 to 10))!!, .001f)
    }

    private fun namedSurfaceRange(nearPixels: Set<Pair<Int, Int>>): Float? {
        val side = 20
        val depth = DepthImage16(side, side, IntArray(side * side) {
            if (it % side to it / side in nearPixels) 1800 else 2000
        })
        val stats = DepthSampler().sampleObjectDepth(depth, null,
            bboxPolygon(RectNorm(0f, 0f, 1f, 1f), 0f), DepthSampleOptions(minConfidence = null))
        val mapper = LetterboxCoordinateMapper(
            ModelInputTransform(side, side, side, side, 1f, 0f, 0f), ImageSize(side, side),
        )
        val pose = CameraPoseEvidence(1, 1, 0f, 0f, 0f, 0f, 0f, -1f,
            CameraImageProjection(side, side, 10_000f, 10_000f, 10f, 10f, 1f, 0f, 0f, 0f, 1f, 0f))
        return measuredSurfaceRange(stats, mapper, pose)
    }
}

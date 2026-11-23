package kr.co.hanium.dreamup.walksafe.inference.tracking

import kr.co.hanium.dreamup.walksafe.depth.*
import org.junit.Assert.*
import org.junit.Test

class VehicleBoundaryDisplayTest {
    private val left = DetectionCandidate("truck", .83f, RectNorm(0f, .25f, .25f, .5f))
    private val dx = .5f / 128
    private val dy = .5f / 64
    private fun key(i: Int) = VisualFrameKey(1L, 1_000_000_000L + i * 50_000_000L,
        2_000_000_000L + i * 50_000_000L, 1_000L + i * 50L, 1L)

    private class Flow(val move: (DetectionCandidate) -> VisualAffineTransform) : VisualMotionEstimator {
        override val supportsMaterialPointTracking = true
        var advances = 0
        override fun seed(frame: GrayTrackingFrame, detection: DetectionCandidate, budget: TrackingWorkBudget) =
            List(9) { VisualMotionFeature(3 + it, 22 + it) }
        override fun advance(source: GrayTrackingFrame, previous: GrayTrackingFrame, target: GrayTrackingFrame,
            detection: DetectionCandidate, features: List<VisualMotionFeature>, originalFeatureCount: Int,
            budget: TrackingWorkBudget, materialPoint: VisualMotionPoint?): VisualMotionEstimate {
            advances++
            return VisualMotionEstimate(features, move(detection), .9f, .1f, materialPoint = materialPoint)
        }
    }
    private fun tracker(flow: Flow, slots: Int = 3) =
        InterFrameDetectionTracker(VisualTrackingConfig(maxTrackedObjects = slots), { 0L }, flow)
    private fun offer(t: InterFrameDetectionTracker, i: Int) {
        assertTrue(t.offerFrame(GrayTrackingFrame.copyOf(key(i), 128, 64, ByteArray(128 * 64))).accepted)
    }
    private fun row(det: DetectionCandidate, transform: VisualAffineTransform,
        completed: Boolean = true): VisualTrackingObservation {
        val t = tracker(Flow { transform })
        offer(t, 0); offer(t, 1)
        return t.trackFrom(key(0), listOf(det), key(1), completed = completed).observations.single()
    }
    @Test fun halfAGrayCellOnEachSourceBoundaryPublishesOnlyTheVisiblePart() {
        val right = left.copy(className = "passenger_car", bboxNorm = left.bboxNorm.copy(x = .75f))
        val upper = left.copy(bboxNorm = left.bboxNorm.copy(x=.25f, y=0f))
        val lower = upper.copy(bboxNorm = upper.bboxNorm.copy(y=.5f))
        val cases = listOf(
            Triple(left, VisualAffineTransform(tx=-dx), RectNorm(0f,.25f,.25f-dx,.5f)),
            Triple(right, VisualAffineTransform(tx=dx), RectNorm(.75f+dx,.25f,.25f-dx,.5f)),
            Triple(upper, VisualAffineTransform(ty=-dy), RectNorm(.25f,0f,.25f,.5f-dy)),
            Triple(lower, VisualAffineTransform(ty=dy), RectNorm(.25f,.5f+dy,.25f,.5f-dy)),
        )
        for ((det, fit, expected) in cases) {
            val r = row(det, fit)
            assertEquals(VisualTrackingFailure.OUT_OF_FRAME, r.failure)
            assertEquals(VisualTrackingStatus.LOST, r.status)
            assertEquals(det.copy(bboxNorm=expected), r.displayGeometry)
            assertNull(r.geometry); assertNull(r.materialPoint); assertNull(r.materialPointHandoff)
            assertNull(r.transformNorm); assertNull(r.copy().displayGeometry)
        }
        assertNotNull(row(left, VisualAffineTransform(tx=-Math.nextDown(dx))).displayGeometry)
        assertNull(row(left, VisualAffineTransform(tx=-Math.nextUp(dx))).displayGeometry)
        assertNull(row(upper, VisualAffineTransform(ty=-Math.nextUp(dy))).displayGeometry)
    }

    @Test fun otherClassesMasksWrongEdgesNonvisibleAndInvalidFitsStayClosed() {
        for (c in listOf("bus","person","car","bicycle")) assertNull(row(left.copy(className=c),VisualAffineTransform(tx=-dx)).displayGeometry)
        val polygon = listOf(Point2(0f,.25f),Point2(.25f,.25f),Point2(.25f,.75f))
        assertNull(row(left.copy(polygonNorm=polygon),VisualAffineTransform(tx=-dx)).displayGeometry)
        assertNull(row(left.copy(maskAreaNorm=.1f),VisualAffineTransform(tx=-dx)).displayGeometry)
        assertNull(row(left.copy(bboxNorm=RectNorm(.001f,.25f,.25f,.5f)),VisualAffineTransform(tx=-dx)).displayGeometry)
        assertNull(row(left.copy(bboxNorm=RectNorm(0f,0f,.25f,.5f)),VisualAffineTransform(tx=-dx,ty=-dy)).displayGeometry)
        assertNull(row(left.copy(bboxNorm=left.bboxNorm.copy(width=dx/2)),VisualAffineTransform(tx=-dx)).displayGeometry)
        assertNull(row(left,VisualAffineTransform(tx=Float.NaN)).displayGeometry)
        assertNull(row(left,VisualAffineTransform(a=-1f, tx=.25f-dx)).displayGeometry)
        assertNull(row(left,VisualAffineTransform(tx=-dx),completed=false).displayGeometry)
        assertNull(row(left.copy(detectionConfidence=Float.NaN),VisualAffineTransform(tx=-dx)).displayGeometry)
    }

    @Test fun onlyTheAdditionalEdgeDisplayRequiresAStrongSourceClass() {
        val outward = VisualAffineTransform(tx = -dx)
        val weakTruck = left.copy(detectionConfidence = .18f)
        assertNull(row(weakTruck, outward).displayGeometry)
        assertNull(row(left.copy(detectionConfidence = Math.nextDown(.50f)), outward).displayGeometry)
        val boundary = row(left.copy(detectionConfidence = .50f), outward)
        assertEquals(VisualTrackingFailure.OUT_OF_FRAME, boundary.failure)
        assertNotNull(boundary.displayGeometry)
        val ordinary = row(weakTruck, VisualAffineTransform())
        assertEquals(VisualTrackingStatus.TRACKED, ordinary.status)
        assertEquals(weakTruck, ordinary.geometry)
    }

    @Test fun currentDisplayDoesNotConsumeTheReleasedSlotOrCreateDepthAndCannotAdvance() {
        val regular = left.copy(className="passenger_car",bboxNorm=RectNorm(.55f,.3f,.25f,.25f))
        val ds = listOf(left, regular)
        val flow = Flow { if (it == left) VisualAffineTransform(tx=-dx) else VisualAffineTransform() }
        val t = tracker(flow, slots=1)
        offer(t,0); offer(t,1)
        fun now(target: Int, elapsed: Long = key(target).capturedAtElapsedRealtimeMs) =
            t.trackFrom(key(0),ds,key(target),observedAtElapsedRealtimeMs=elapsed,prioritySourceIndices=listOf(0,1))
        val first = now(1)
        val frame = requireNotNull(CurrentTrackedFrameObservation.fromTrackingResult(first,ds,true,1050))
        assertEquals(listOf(1),frame.trackedObservations.map { it.sourceIndex })
        assertEquals(listOf(first.observations[0].displayGeometry),frame.displayOnlyDetections)
        assertEquals(listOf(first.observations[0].displayGeometry,regular),frame.overlayDetections)
        assertNull(frame.measuredGeometry(0,MaskPolygonExtractor(),0))
        assertTrue(VisualRedetectReason.TRACK_LOST in first.redetectReasons)
        assertEquals(2,flow.advances)
        assertEquals(frame.overlayDetections,requireNotNull(CurrentTrackedFrameObservation.fromTrackingResult(now(1),ds,true,1050)).overlayDetections)
        assertEquals(2,flow.advances)
        assertNull(now(1,1801).observations[0].displayGeometry)
        offer(t,2)
        assertNull(now(2).observations[0].displayGeometry)
        assertEquals(3,flow.advances)
        assertNull(now(1).observations[0].displayGeometry)
        t.clear()
        assertNull(now(2).observations[0].displayGeometry)
    }

    @Test fun competingDisplayIsHiddenWithoutDemotingNormalObservations() {
        val peer = left.copy(className="passenger_car",bboxNorm=RectNorm(.001f,.25f,.25f,.5f))
        val t = tracker(Flow { if (it==left) VisualAffineTransform(tx=-dx) else VisualAffineTransform() })
        offer(t,0); offer(t,1)
        val rows=t.trackFrom(key(0),listOf(left,peer),key(1)).observations
        assertNull(rows[0].displayGeometry)
        assertEquals(VisualTrackingStatus.TRACKED,rows[1].status)
        assertEquals(peer,rows[1].geometry)
        val otherEdge=left.copy(className="passenger_car")
        val both=tracker(Flow { VisualAffineTransform(tx=-dx) })
        offer(both,0); offer(both,1)
        assertTrue(both.trackFrom(key(0),listOf(left,otherEdge),key(1)).observations.all { it.displayGeometry==null })
    }
}

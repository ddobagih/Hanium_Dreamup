package kr.co.hanium.dreamup.walksafe.depth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnassignedMaskReacquisitionTest {
    private fun input(index: Int, ms: Long, left: Int, right: Int): IndexedObjectGeometry {
        val width = right - left
        val height = 8
        val mask = BinaryImageMask.fromPackedRoi(100, height, left, 0, width, height,
            ByteArray(width * height / 8) { 0xff.toByte() })
        val bbox = RectNorm(left / 100f, 0f, width / 100f, 1f)
        val geometry = ObjectGeometry(UNNAMED_OBSTACLE_CLASS, .95f, bbox, bboxPolygon(bbox, 0f),
            bbox.area, bbox.center, null)
        return IndexedObjectGeometry(index, geometry, MaskAssociationEvidence(ms, ms * 1_000_000L, mask))
    }

    private fun halves(ms: Long) = listOf(input(3, ms, 0, 50), input(1, ms, 50, 100))

    @Test
    fun persistentlySeparateSilhouettesStartNewTracksWithoutTheContestedHistory() {
        val tracker = ObjectTracker()
        val old = tracker.updateMaskAwareWithAssignments(listOf(input(8, 1000, 10, 90)), 1000).single().track!!
        assertTrue(tracker.recordDistance(old, 1.1f, DepthSource.ARCORE_RAW_DEPTH, .9f, 1000))
        assertEquals(1, old.distanceHistory.size)
        assertTrue(tracker.updateMaskAwareWithAssignments(halves(1067), 1067).all { it.track == null })
        val recovered = tracker.updateMaskAwareWithAssignments(halves(1133).reversed(), 1133)
        assertEquals(2, recovered.map { it.track!!.trackId }.toSet().size)
        for (assignment in recovered) {
            val track = assignment.track!!
            assertEquals(MaskAssociationStatus.NEW, assignment.status)
            assertNotEquals(old.trackId, track.trackId)
            assertEquals(1133L, track.createdAtMs)
            assertEquals(1, track.ageFrames)
            assertTrue(track.distanceHistory.isEmpty())
            assertTrue(track.visualTrendHistory.size <= 1)
        }
        val continued = tracker.updateMaskAwareWithAssignments(halves(1200), 1200)
        assertEquals(recovered.associate { it.sourceDetectionIndex to it.track!!.trackId },
            continued.associate { it.sourceDetectionIndex to it.track!!.trackId })
    }

    @Test
    fun coincidentCompetingMasksAndOutOfOrderOrSeparatedCapturesStayUnassigned() {
        val cases = listOf("same previous silhouette", "same current silhouette", "out of order", "gap", "outside budget", "camera gap", "duplicate index")
        for (case in cases) {
            val tracker = ObjectTracker()
            tracker.updateMaskAwareWithAssignments(listOf(input(8, 1000, 10, 90)), 1000)
            val previous = if (case == "same previous silhouette") {
                listOf(input(3, 1067, 0, 50), input(1, 1067, 0, 50))
            } else halves(1067)
            assertTrue(tracker.updateMaskAwareWithAssignments(previous, 1067).all { it.track == null })
            if (case == "out of order") tracker.updateMaskAwareWithAssignments(halves(1050), 1050)
            if (case == "gap") tracker.predictOnly()
            val now = if (case == "outside budget") 1400L else 1133L
            val current = if (case == "same current silhouette") {
                listOf(input(3, now, 0, 50), input(1, now, 0, 50))
            } else if (case == "camera gap") halves(now).map {
                it.copy(association = it.association!!.copy(cameraTimestampNs = (now + 500) * 1_000_000L))
            } else if (case == "duplicate index") halves(now) + input(12, now, 0, 50) + input(12, now, 50, 100)
            else halves(now)
            val assignments = tracker.updateMaskAwareWithAssignments(current, now)
            if (case == "same previous silhouette") {
                assertNull(case, assignments.single { it.sourceDetectionIndex == 3 }.track)
            } else assertTrue(case, assignments.all { it.track == null })
        }
    }
}

package kr.co.hanium.dreamup.walksafe.depth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MeasuredDepthCellTest {
    private val polygon = listOf(Point2(0f, 0f), Point2(1f, 0f), Point2(1f, 1f), Point2(0f, 1f))
    private val sampler = DepthSampler()

    @Test fun materialPointUsesTheSameCalibratedCellAsBodyClearance() {
        val d = DepthImage16(10, 10, IntArray(100) { if (it % 10 == 1) 1000 else 1080 })
        assertEquals(1.0f, requireNotNull(sampler.sampleMaterialPointDepth(d, null, polygon, Point2(.18f, .55f), null)), .0001f)
        assertEquals(1.08f, requireNotNull(sampler.sampleMaterialPointDepth(d, null, polygon, Point2(.21f, .55f), null)), .0001f)
    }

    @Test fun aMissingOrUntrustedCenterCannotBorrowItsNeighbors() {
        val uv = Point2(.18f, .55f)
        val missing = DepthImage16(10, 10, IntArray(100) { if (it == 51) 0 else 1000 })
        assertNull(sampler.sampleMaterialPointDepth(missing, null, polygon, uv, null))
        val d = DepthImage16(10, 10, IntArray(100) { 1000 })
        val conf = ConfidenceImage8(10, 10, ByteArray(100) { if (it == 51) 0 else -1 })
        assertNull(sampler.sampleMaterialPointDepth(d, conf, polygon, uv, .55f))
        assertNull(sampler.sampleMaterialPointDepth(d, null, polygon, Point2(1f, .55f), null))
    }
}

package kr.co.hanium.dreamup.walksafe.depth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPolygonPixelCenterTest {
    @Test fun excludesReturnsWhoseCalibratedCentersFallJustOutsideTheObject() {
        // Cell 15 is centered at .775. Its front surface is outside the mask starting at .78.
        val depth = DepthImage16(20, 100, IntArray(2_000) { if (it % 20 == 15) 1_800 else 2_000 })
        val polygon = bboxPolygon(RectNorm(.78f, .1f, .09f, .8f), 0f)
        val stats = sample(depth, polygon)
        assertEquals(2f, requireNotNull(stats.p20M), .00001f)
        assertTrue(stats.surfaceSamples.all { pointInPolygon(it.depthUv, polygon) })
    }

    @Test fun includesLastColumnWhenItsCenterIsInsideTheObject() {
        val depth = DepthImage16(100, 100, IntArray(10_000) { if (it % 100 == 99) 1_100 else 0 })
        val polygon = bboxPolygon(RectNorm(.99f, .1f, .01f, .8f), 0f)
        assertEquals(1.1f, requireNotNull(sample(depth, polygon).medianM), .00001f)
    }

    @Test fun aMaskBetweenPixelCentersCannotBorrowANeighboringSurface() {
        val depth = DepthImage16(20, 100, IntArray(2_000) { 1_800 })
        val polygon = bboxPolygon(RectNorm(.78f, .1f, .02f, .8f), 0f)
        assertNull(sample(depth, polygon).medianM)
    }

    @Test fun equallyRepresentedSeparatedSurfacesCannotProduceAnUnmeasuredMidpoint() {
        val polygon = bboxPolygon(RectNorm(0f, 0f, 1f, 1f), 0f)
        val split = DepthImage16(10, 10, IntArray(100) { if (it % 10 < 5) 1_000 else 3_000 })
        val stats = sample(split, polygon)
        assertTrue(stats.foregroundAmbiguous)
        assertNull(stats.medianM)

        val gradual = DepthImage16(10, 10, IntArray(100) { 1_000 + it })
        assertEquals(1.0495f, requireNotNull(sample(gradual, polygon).medianM), .0001f)
    }

    private fun sample(depth: DepthImage16, polygon: List<Point2>) =
        DepthSampler().sampleObjectDepth(depth, null, polygon, DepthSampleOptions(minConfidence = null, polygonErosionRatio = 0f))
}

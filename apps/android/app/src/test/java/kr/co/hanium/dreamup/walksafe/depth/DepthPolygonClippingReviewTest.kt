package kr.co.hanium.dreamup.walksafe.depth

import kr.co.hanium.dreamup.walksafe.navigation.FrozenImageToDepthTransform
import org.junit.Assert.*
import org.junit.Test

class DepthPolygonClippingReviewTest {
    private val transform = requireNotNull(FrozenImageToDepthTransform.create(1L,
        listOf(Point2(-.3f, 0f), Point2(.7f, 0f), Point2(-.3f, 1f), Point2(.7f, 1f)), Point2(.2f, .5f)))
    private val mapper = FrozenImageToTextureCoordinateMapper(1L, transform, ImageSize(20, 20))

    @Test fun partiallyVisiblePolygonKeepsItsMeasuredIntersection() {
        val original = bboxPolygon(RectNorm(.1f, .2f, .7f, .6f), 0f)
        assertNull(mapper.imageToDepth(original.first()))
        val polygon = mapper.imagePolygonToDepthPolygon(original)
        assertEquals(4, polygon.size)
        assertEquals(.3f, mappedPolygonArea(polygon), .0001f)
        assertTrue(polygon.all { it.x in 0f..1f && it.y in 0f..1f })
        val stats = DepthSampler().sampleObjectDepth(DepthImage16(20, 20, IntArray(400) { 1_000 }),
            ConfidenceImage8(20, 20, ByteArray(400) { -1 }), polygon)
        assertEquals(1f, stats.medianM!!, .001f)
    }
    @Test fun fullyOutsideOrMismatchedFrameDoesNotProduceDepth() {
        assertTrue(mapper.imagePolygonToDepthPolygon(bboxPolygon(RectNorm(0f, .1f, .1f, .8f), 0f)).isEmpty())
        assertTrue(FrozenImageToTextureCoordinateMapper(2L, transform, ImageSize(20, 20))
            .imagePolygonToDepthPolygon(bboxPolygon(RectNorm(0f, 0f, 1f, 1f), 0f)).isEmpty())
    }
    @Test fun crossingPolygonWithAllVerticesOutsideStillIntersectsTexture() {
        val h = doubleArrayOf(3.0, 0.0, -1.0, 0.0, 3.0, -1.0, 0.0, 0.0, 1.0)
        val clipped = mapAndClipDepthPolygon(bboxPolygon(RectNorm(0f, 0f, 1f, 1f), 0f), h)
        assertEquals(1f, mappedPolygonArea(clipped), .0001f)
    }
    @Test fun nonfiniteAndSingularProjectiveGeometryAreRejected() {
        val polygon = bboxPolygon(RectNorm(0f, 0f, 1f, 1f), 0f)
        assertTrue(mapAndClipDepthPolygon(polygon, DoubleArray(9)).isEmpty())
        assertTrue(mapAndClipDepthPolygon(polygon, DoubleArray(9) { Double.NaN }).isEmpty())
    }
}

package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import org.junit.Assert.*
import org.junit.Test

class GroupedSamDisplayTest {
    @Test fun clockwiseHalfOpenRotationOnNonSquareCapture() {
        val b = SamBox(10, 20, 31, 47)
        assertEquals(b, rotateSamBox(b, 321, 197, 0))
        assertEquals(SamBox(150, 10, 177, 31), rotateSamBox(b, 321, 197, 1))
        assertEquals(SamBox(290, 150, 311, 177), rotateSamBox(b, 321, 197, 2))
        assertEquals(SamBox(20, 290, 47, 311), rotateSamBox(b, 321, 197, 3))
    }
    @Test fun rangeNeedsThreeMutuallyCloseDistinctSamples() {
        val a = SamSurfacePoint(0f, 0f, 1f)
        val b = SamSurfacePoint(.09f, 0f, 1f)
        val c = SamSurfacePoint(.18f, 0f, 1f)
        assertNull(samSurfaceRange(listOf(a, b, c)) { true })
        assertNull(samSurfaceRange(listOf(a, a, b)) { true })
        assertEquals(1f, samSurfaceRange(listOf(a, b, SamSurfacePoint(.04f, .04f, 1f))) { true })
        assertNull(samSurfaceRange(listOf(a, b, SamSurfacePoint(.04f, .04f, 1f))) { false })
    }
}

package kr.co.hanium.dreamup.walksafe.runtime.camera

import android.graphics.Matrix
import androidx.test.ext.junit.runners.AndroidJUnit4
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CameraFallbackBoxProjectionAndroidTest {
    @Test fun correctlyMapsRotatedAnalysisIntoCroppedPreview() {
        val sensorToBuffer = Matrix().apply {
            setValues(floatArrayOf(0f, -1f, 200f, 1f, 0f, 0f, 0f, 0f, 1f))
        }
        val sensorToPreview = Matrix().apply {
            setValues(floatArrayOf(2f, 0f, -80f, 0f, 2f, 20f, 0f, 0f, 1f))
        }
        val preview = requireNotNull(CameraFallbackBoxProjection.capture(sensorToBuffer, 200, 100))
            .forPreview(sensorToPreview, 80, 200)!!
        assertNull(preview.map(RectNorm(.25f, .2f, .2f, .4f)))
        // The visible box crosses the left edge; its remaining right edge does not move.
        val clipped = requireNotNull(preview.map(RectNorm(.65f, .2f, .2f, .4f)))
        assertEquals(0f, clipped.x, .01f)
        assertEquals(80f, clipped.y, .01f)
        assertEquals(40f, clipped.width, .01f)
        assertEquals(80f, clipped.height, .01f)
        assertNull(preview.map(RectNorm(.65f, .01f, .1f, .1f)))
    }

    @Test fun missingOrInvalidGeometryDoesNotInventABox() {
        assertNull(CameraFallbackBoxProjection.capture(Matrix().apply { setScale(0f, 2f) }, 640, 480))
        val projection = requireNotNull(CameraFallbackBoxProjection.capture(Matrix(), 640, 480))
        assertNull(projection.forPreview(Matrix(), 0, 480))
        val valid = requireNotNull(projection.forPreview(Matrix(), 640, 480))
        assertNull(valid.map(RectNorm(Float.NaN, .1f, .3f, .3f)))
    }
}

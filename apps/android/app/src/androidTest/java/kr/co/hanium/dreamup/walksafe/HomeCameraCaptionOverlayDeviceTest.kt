package kr.co.hanium.dreamup.walksafe

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HomeCameraCaptionOverlayDeviceTest {
    @Test fun anAgedHomeBoxDropsTheDistanceWithoutAddingDiagnosticText() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val recorded = mutableListOf<String>()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            fun render(view: DebugBboxOverlayView, label: String, ageMs: Long) {
                view.layout(0, 0, 640, 480)
                view.updateMapped(listOf(DebugBboxOverlayView.DebugOverlayBox(RectF(24f, 120f, 224f, 300f),
                    label, false)), 1L, SystemClock.elapsedRealtime() - ageMs, animate = false)
                val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(object : Canvas(bitmap) {
                        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                            recorded.add(text)
                            super.drawText(text, x, y, paint)
                        }
                    })
                } finally {
                    bitmap.recycle()
                }
            }
            render(DebugBboxOverlayView.homeCamera(context), "사람 · 1.24m", 0L)
            render(DebugBboxOverlayView.homeCamera(context), "사람 · 1.24m", 900L)
            render(DebugBboxOverlayView.homeCamera(context, 2_000L), "FastSAM 영역 · 약 1.24m (추정)", 0L)
            render(DebugBboxOverlayView.homeCamera(context, 2_000L), "FastSAM 영역 · 약 1.24m (추정)", 1_200L)
        }
        assertEquals(listOf("사람 · 1.24m", "사람", "FastSAM 영역 · 약 1.24m (추정)", "FastSAM 영역"), recorded)
    }
}

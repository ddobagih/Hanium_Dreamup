package kr.co.hanium.dreamup.walksafe.ui

import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.co.hanium.dreamup.walksafe.device.RuntimeCalibrationTestHostActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLoadingPanelAndroidTest {
    @Test(timeout = 30_000L)
    fun verificationBlocksOldChecksAndGuidanceLoadingCanBeCancelled() {
        ActivityScenario.launch(RuntimeCalibrationTestHostActivity::class.java).use { scenario ->
            var starts = 0
            var cancels = 0
            lateinit var content: FrameLayout
            lateinit var panel: NativeLoadingPanel
            lateinit var oldAction: Button
            scenario.onActivity { host ->
                oldAction = Button(host).apply {
                    text = "기기 점검 시작"
                    setOnClickListener { starts++ }
                }
                content = FrameLayout(host).apply {
                    addView(oldAction, FrameLayout.LayoutParams(240, 100, Gravity.TOP or Gravity.START))
                }
                panel = NativeLoadingPanel(host, WalkSafeViewStyle(host), content) { cancels++ }
                host.setContentView(panel.root)
                panel.render(NativeLoadingPanel.Kind.DEVICE_CHECK)
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertTrue(panel.root.visibleLabels().contains("기기점검 확인 중"))
                assertFalse(panel.root.visibleLabels().contains("준비 취소"))
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, content.importantForAccessibility)
                assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, content.descendantFocusability)
                tap(panel.root, oldAction.width / 2f, oldAction.height / 2f)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertEquals(0, starts)
                panel.render(NativeLoadingPanel.Kind.GUIDANCE, "휴대전화 방향을 확인해 주세요.")
                assertTrue(panel.root.visibleLabels().contains("길안내 준비 중"))
                assertTrue(panel.root.visibleLabels().contains("휴대전화 방향을 확인해 주세요."))
                assertTrue(panel.root.visibleLabels().contains("준비 취소"))
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val cancel = panel.root.visibleTextViews().single { it.text == "준비 취소" }
                val button = IntArray(2).also(cancel::getLocationInWindow)
                val root = IntArray(2).also(panel.root::getLocationInWindow)
                tap(panel.root, button[0] - root[0] + cancel.width / 2f, button[1] - root[1] + cancel.height / 2f)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertEquals(1, cancels)
                panel.render(null)
                assertFalse(panel.root.visibleLabels().contains("길안내 준비 중"))
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, content.importantForAccessibility)
                tap(panel.root, oldAction.width / 2f, oldAction.height / 2f)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertEquals(1, starts)
            }
        }
    }

    private fun View.visibleLabels() = visibleTextViews().map { it.text.toString() }.toList()

    private fun View.visibleTextViews(): Sequence<TextView> = sequence {
        if (!isShown) return@sequence
        if (this@visibleTextViews is TextView) yield(this@visibleTextViews)
        if (this@visibleTextViews is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).visibleTextViews())
        }
    }

    private fun tap(root: View, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, x, y, 0)
            try { root.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }
}

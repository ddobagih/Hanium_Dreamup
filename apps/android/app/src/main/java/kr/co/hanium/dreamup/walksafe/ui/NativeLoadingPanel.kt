package kr.co.hanium.dreamup.walksafe.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import kr.co.hanium.dreamup.walksafe.ui.WalkSafeViewStyle.Companion.WS_COLOR_EMPHASIS
import kr.co.hanium.dreamup.walksafe.ui.WalkSafeViewStyle.Companion.WS_COLOR_GROUND
import kr.co.hanium.dreamup.walksafe.ui.WalkSafeViewStyle.Companion.WS_COLOR_NOTICE_TEXT
import kotlin.math.roundToInt

/** Covers the current native content without changing its runtime owner or visibility. */
internal class NativeLoadingPanel(
    context: Context,
    style: WalkSafeViewStyle,
    private val content: FrameLayout,
    onCancelPreparation: () -> Unit,
) {
    enum class Kind(val title: String, val detail: String) {
        DEVICE_CHECK("기기점검 확인 중", "저장된 기기점검 결과와 인식 모델을 확인하고 있습니다."),
        GUIDANCE("길안내 준비 중", "현재 위치와 휴대전화 방향을 확인하고 있습니다."),
    }

    var kind: Kind? = null
        private set
    private val contentAccessibility = content.importantForAccessibility
    private val contentFocusability = content.descendantFocusability
    private fun dp(value: Int) = (value * content.resources.displayMetrics.density).roundToInt()
    private val title = TextView(context).apply {
        textSize = 28f
        gravity = Gravity.CENTER
        typeface = style.wsTypeface(Typeface.BOLD)
        setTextColor(WS_COLOR_EMPHASIS)
        isFocusableInTouchMode = true
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val detail = TextView(context).apply {
        textSize = 18f
        gravity = Gravity.CENTER
        setTextColor(WS_COLOR_NOTICE_TEXT)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val cancel = style.accessiblePriorityUserButton("준비 취소", onClick = onCancelPreparation)
    private val layer = ScrollView(context).apply {
        visibility = View.GONE
        isClickable = true
        isFillViewport = true
        setBackgroundColor(WS_COLOR_GROUND)
        val stack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(ProgressBar(context).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(WS_COLOR_EMPHASIS)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            fun addRow(view: View) = addView(view, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(20) })
            addRow(title)
            addRow(detail)
            addRow(cancel)
        }
        addView(stack)
    }
    val root = FrameLayout(context).apply {
        addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(layer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    fun render(next: Kind?, status: String? = null) {
        val changed = kind != next
        kind = next
        if (next == null) {
            if (!changed) return
            layer.visibility = View.GONE
            content.importantForAccessibility = contentAccessibility
            content.descendantFocusability = contentFocusability
            return
        }
        if (changed) {
            title.text = next.title
            ViewCompat.setAccessibilityPaneTitle(layer, next.title)
            cancel.visibility = if (next == Kind.GUIDANCE) View.VISIBLE else View.GONE
            content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            content.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            layer.visibility = View.VISIBLE
            title.requestFocus()
        }
        val message = status ?: next.detail
        if (detail.text.toString() != message) detail.text = message
    }
}

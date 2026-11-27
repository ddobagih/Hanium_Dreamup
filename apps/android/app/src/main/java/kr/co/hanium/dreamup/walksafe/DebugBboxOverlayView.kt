package kr.co.hanium.dreamup.walksafe

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning
import kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningBox
import kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningHold

/**
 * Detection and recognition-warning overlay. [DebugOverlayBox.rectPx] is mapped into this View's pixel space;
 * this class deliberately performs no camera, texture or display-rotation transform. Short screen
 * interpolation smooths detector updates; it is not camera-motion compensation or new evidence.
 */
class DebugBboxOverlayView private constructor(
    context: Context,
    private val continuity: DebugOverlayContinuity,
    private val homeFastSam: Boolean,
    private val compactHomeCaptions: Boolean = false,
) : View(context) {
    constructor(context: Context) : this(context, DebugOverlayContinuity(), false)

    private val detectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff00e676.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    // The wider orange border stays visible beneath a coincident green warning.
    private val samWarningPaint = Paint(detectionPaint).apply {
        color = 0xffff9800.toInt()
        strokeWidth = 8f
    }
    private val groupedSamPaint = Paint(samWarningPaint).apply {
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val bestPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffffd54f.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val heldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff40c4ff.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val interpolatedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff40c4ff.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffff5252.toInt()
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffffffff.toInt()
        textSize = 28f
    }
    private val textBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xaa000000.toInt()
        style = Paint.Style.FILL
    }
    private var recognitionWarning: RecognitionWarningHold? = null
    private val drawingRect = RectF()
    private val expireOverlay = Runnable { invalidate() }
    private var legacySequence = 0L
    private var groupedSamBoxes: List<RectNorm> = emptyList()
    private var groupedSamUntilMs = -1L

    init {
        setWillNotDraw(false)
    }

    /** Compatibility for diagnostic callers without capture metadata: bounded, without animation. */
    fun updateMapped(boxes: List<DebugOverlayBox>) {
        val nowMs = SystemClock.elapsedRealtime()
        continuity.clear()
        continuity.update(
            boxes = boxes.map { it.toPresentationBox() },
            sourceFrameId = ++legacySequence,
            sourceCapturedAtElapsedRealtimeMs = nowMs,
            nowElapsedRealtimeMs = nowMs,
            animate = false,
        )
        removeCallbacks(expireOverlay)
        postInvalidateOnAnimation()
    }

    fun updateMapped(
        boxes: List<DebugOverlayBox>,
        sourceFrameId: Long,
        sourceCapturedAtElapsedRealtimeMs: Long,
        sourceComplete: Boolean = true,
        animate: Boolean = true,
    ) {
        continuity.update(
            boxes = boxes.map { it.toPresentationBox() },
            sourceFrameId = sourceFrameId,
            sourceCapturedAtElapsedRealtimeMs = sourceCapturedAtElapsedRealtimeMs,
            nowElapsedRealtimeMs = SystemClock.elapsedRealtime(),
            sourceComplete = sourceComplete,
            animate = animate,
        )
        removeCallbacks(expireOverlay)
        postInvalidateOnAnimation()
    }

    internal fun showRecognitionWarning(box: RecognitionWarningBox, ownerIsCurrent: () -> Boolean): Boolean {
        val hold = recognitionWarning ?: RecognitionWarningHold().also { recognitionWarning = it }
        if (!hold.admit(box, ownerIsCurrent)) return false
        removeCallbacks(expireOverlay)
        postInvalidateOnAnimation()
        return true
    }

    internal fun showGroupedSam(boxes: List<RectNorm>, validUntilMs: Long?) {
        groupedSamBoxes = boxes
        groupedSamUntilMs = validUntilMs ?: -1L
    }

    fun clear() {
        continuity.clear()
        recognitionWarning?.clear()
        showGroupedSam(emptyList(), null)
        removeCallbacks(expireOverlay)
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) clear()
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs <= groupedSamUntilMs) {
            for (box in groupedSamBoxes) {
                val rect = drawingRect
                rect.set(box.x, box.y, box.x + box.width, box.y + box.height)
                canvas.drawRect(rect, groupedSamPaint)
                drawLabel(canvas, "SAM 묶음 · 원본 촬영 영역 (경고 아님)", rect.left, rect.bottom)
            }
        }
        recognitionWarning?.let { warning ->
            removeCallbacks(expireOverlay)
            val nextExpiry = warning.paint(nowMs) { box ->
                val bounds = box.rect
                val rect = drawingRect
                rect.set(bounds.x, bounds.y, bounds.x + bounds.width, bounds.y + bounds.height)
                val isSam = box.model == SelectedMeasuredWarning.Model.FASTSAM
                canvas.drawRect(rect, if (isSam) samWarningPaint else detectionPaint)
                drawLabel(canvas, box.label, rect.left, if (isSam) rect.bottom else rect.top)
            }
            // Lifetime changes need not be accompanied by another detector frame.
            if (nextExpiry != null) postInvalidateOnAnimation()
            return
        }
        val rendered = continuity.render(nowMs)
        for (presentation in rendered.boxes) {
            val box = presentation.box
            val rect = drawingRect
            rect.set(box.rect.left, box.rect.top, box.rect.right, box.rect.bottom)
            val paint = when {
                homeFastSam -> samWarningPaint
                presentation.interpolated -> interpolatedPaint
                presentation.stale -> heldPaint
                box.best -> bestPaint
                box.held -> heldPaint
                else -> detectionPaint
            }
            canvas.drawRect(rect, paint)
            canvas.drawCircle(rect.centerX(), rect.centerY(), CENTER_RADIUS, centerPaint)
            val label = when {
                compactHomeCaptions -> if (presentation.stale) HomeCameraCaptions.withoutDistance(box.label) else box.label
                presentation.interpolated -> "${box.label} · interp"
                // A smooth display is not a current observation: show how old its source is.
                presentation.stale -> "${box.label} · stale ${presentation.sourceAgeMs}ms"
                else -> box.label
            }
            drawLabel(canvas, label, rect.left, rect.top)
        }
        removeCallbacks(expireOverlay)
        rendered.nextRedrawDelayMs?.let { delayMs ->
            if (delayMs == 0L) {
                postInvalidateOnAnimation()
            } else {
                // Expire even when detector/camera callbacks stop arriving.
                postDelayed(expireOverlay, delayMs)
            }
        }
    }

    private fun drawLabel(canvas: Canvas, label: String, left: Float, top: Float) {
        val safeLeft = left.coerceIn(0f, width.toFloat())
        val baseline = (top - LABEL_MARGIN).takeIf { it > textPaint.textSize } ?: (top + textPaint.textSize + LABEL_MARGIN)
        val textWidth = textPaint.measureText(label)
        canvas.drawRect(
            safeLeft,
            baseline - textPaint.textSize - LABEL_PADDING,
            (safeLeft + textWidth + LABEL_PADDING * 2).coerceAtMost(width.toFloat()),
            baseline + LABEL_PADDING,
            textBackgroundPaint,
        )
        canvas.drawText(label, safeLeft + LABEL_PADDING, baseline, textPaint)
    }

    private fun DebugOverlayBox.toPresentationBox(): DebugOverlayContinuity.Box = DebugOverlayContinuity.Box(
        rect = DebugOverlayContinuity.Rect(rectPx.left, rectPx.top, rectPx.right, rectPx.bottom),
        label = displayLabel(),
        best = best,
        className = className,
        held = held,
        smoothed = smoothed,
        trackKey = trackKey,
    )

    data class DebugOverlayBox(
        val rectPx: RectF,
        val label: String,
        val best: Boolean,
        val className: String? = null,
        val held: Boolean = false,
        val smoothed: Boolean = false,
        val ageMs: Long? = null,
        val trackKey: String? = null,
    ) {
        fun displayLabel(): String {
            val age = ageMs
            return when {
                held && age != null -> "$label · hold ${age}ms"
                held -> "$label · hold"
                smoothed -> "$label · smooth"
                else -> label
            }
        }
    }

    companion object {
        internal fun homeCamera(context: Context, samDisplayMaxAgeMs: Long? = null): DebugBboxOverlayView {
            val continuity = if (samDisplayMaxAgeMs == null) DebugOverlayContinuity()
            else DebugOverlayContinuity(maxSourceAgeMs = samDisplayMaxAgeMs + 1L)
            return DebugBboxOverlayView(context, continuity, samDisplayMaxAgeMs != null, compactHomeCaptions = true)
        }

        private const val LABEL_MARGIN = 8f
        private const val LABEL_PADDING = 6f
        private const val CENTER_RADIUS = 8f
    }
}

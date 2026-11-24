package kr.co.hanium.dreamup.walksafe

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kr.co.hanium.dreamup.walksafe.feedback.SelectedMeasuredWarning
import kr.co.hanium.dreamup.walksafe.runtime.vision.advisory.GroupedSamLane
import kr.co.hanium.dreamup.walksafe.runtime.vision.advisory.ProcessedSamOverlay
import kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningBox
import kr.co.hanium.dreamup.walksafe.ui.RecognitionWarningHold

/**
 * Debug-only overlay. [DebugOverlayBox.rectPx] must already be mapped into this View's pixel space;
 * this class deliberately performs no camera, texture or display-rotation transform. Short screen
 * interpolation smooths detector updates; it is not camera-motion compensation or new evidence.
 */
class DebugBboxOverlayView private constructor(
    context: Context,
    private val continuity: DebugOverlayContinuity,
) : View(context) {
    constructor(context: Context) : this(context, DebugOverlayContinuity())

    internal constructor(context: Context, maxSourceAgeMs: Long) :
        this(context, DebugOverlayContinuity(maxSourceAgeMs = maxSourceAgeMs))
    private val detectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff00e676.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val samPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ProcessedSamOverlay.ORANGE_ARGB
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    // An orange border remains visible if the green warning has exactly the same bounds.
    private val samWarningPaint = Paint(samPaint).apply { strokeWidth = 8f }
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
    // Unlike detector boxes, these are explicitly historical and have their own capture clock.
    private val samContinuity by lazy {
        DebugOverlayContinuity(maxSourceAgeMs = GroupedSamLane.MAX_CAPTURE_AGE_MS + 1)
    }
    private var recognitionWarning: RecognitionWarningHold? = null
    private val drawingRect = RectF()
    private val expireOverlay = Runnable { invalidate() }
    private var legacySequence = 0L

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

    internal fun updateRecognition(
        boxes: List<DebugOverlayBox>, capturedAtMs: Long?,
        samBoxes: List<DebugOverlayBox>, samCapturedAtMs: Long?,
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        fun update(layer: DebugOverlayContinuity, items: List<DebugOverlayBox>, captured: Long?) {
            if (items.isEmpty() || captured == null) layer.clear()
            else layer.update(items.map { it.toPresentationBox() }, captured, captured, nowMs, animate = false)
        }
        update(continuity, boxes, capturedAtMs)
        update(samContinuity, samBoxes, samCapturedAtMs)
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

    fun clear() {
        continuity.clear()
        samContinuity.clear()
        recognitionWarning?.clear()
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
        recognitionWarning?.let { warning ->
            removeCallbacks(expireOverlay)
            warning.paint(nowMs) { box ->
                val bounds = box.rect
                val rect = drawingRect
                rect.set(bounds.x, bounds.y, bounds.x + bounds.width, bounds.y + bounds.height)
                val isSam = box.model == SelectedMeasuredWarning.Model.FASTSAM
                canvas.drawRect(rect, if (isSam) samWarningPaint else detectionPaint)
                drawLabel(canvas, box.label, rect.left, if (isSam) rect.bottom else rect.top)
            }?.let { postDelayed(expireOverlay, it) }
            return
        }
        val rendered = continuity.render(nowMs)
        val sam = samContinuity.render(nowMs)
        drawBoxes(canvas, rendered)
        drawBoxes(canvas, sam)
        removeCallbacks(expireOverlay)
        val primaryDelay = rendered.nextRedrawDelayMs
        val samDelay = sam.nextRedrawDelayMs
        val delayMs = if (primaryDelay != null && samDelay != null) minOf(primaryDelay, samDelay)
            else primaryDelay ?: samDelay
        if (delayMs == 0L) postInvalidateOnAnimation()
        else if (delayMs != null) postDelayed(expireOverlay, delayMs)
    }

    private fun drawBoxes(canvas: Canvas, rendered: DebugOverlayContinuity.RenderedFrame) {
        for (presentation in rendered.boxes) {
            val box = presentation.box
            val rect = drawingRect
            rect.set(box.rect.left, box.rect.top, box.rect.right, box.rect.bottom)
            val paint = when {
                ProcessedSamOverlay.isSam(box.className) -> samPaint
                presentation.interpolated -> interpolatedPaint
                presentation.stale -> heldPaint
                box.best -> bestPaint
                box.held -> heldPaint
                else -> detectionPaint
            }
            canvas.drawRect(rect, paint)
            canvas.drawCircle(rect.centerX(), rect.centerY(), CENTER_RADIUS, centerPaint)
            val label = when {
                presentation.interpolated -> "${box.label} · interp"
                // A smooth display is not a current observation: show how old its source is.
                presentation.stale -> "${box.label} · stale ${presentation.sourceAgeMs}ms"
                else -> box.label
            }
            drawLabel(canvas, label, rect.left, rect.top)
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

    private companion object {
        const val LABEL_MARGIN = 8f
        const val LABEL_PADDING = 6f
        const val CENTER_RADIUS = 8f
    }
}

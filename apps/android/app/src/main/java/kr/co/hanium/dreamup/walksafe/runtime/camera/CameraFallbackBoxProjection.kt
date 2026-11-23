package kr.co.hanium.dreamup.walksafe.runtime.camera

import android.graphics.Matrix
import android.graphics.RectF
import kr.co.hanium.dreamup.walksafe.depth.RectNorm

/** Copies geometry only. The detector reports coordinates normalized to the entire analysis buffer. */
internal class CameraFallbackBoxProjection private constructor(
    private val bufferToSensor: Matrix,
    private val width: Int,
    private val height: Int,
) {
    fun forPreview(sensorToView: Matrix, viewWidth: Int, viewHeight: Int): Preview? {
        if (viewWidth <= 0 || viewHeight <= 0) return null
        val bufferToView = Matrix().apply { setConcat(sensorToView, bufferToSensor) }
        return Preview(bufferToView, width, height, viewWidth.toFloat(), viewHeight.toFloat())
    }

    class Preview internal constructor(
        private val bufferToView: Matrix,
        private val width: Int,
        private val height: Int,
        private val viewWidth: Float,
        private val viewHeight: Float,
    ) {
        private val box = RectF()

        fun map(rect: RectNorm): RectNorm? {
            if (rect.width <= 0f || rect.height <= 0f) return null
            box.set(rect.x * width, rect.y * height,
                (rect.x + rect.width) * width, (rect.y + rect.height) * height)
            bufferToView.mapRect(box)
            if (!box.left.isFinite() || !box.top.isFinite() || !box.right.isFinite() || !box.bottom.isFinite() ||
                !box.intersect(0f, 0f, viewWidth, viewHeight)) return null
            return RectNorm(box.left, box.top, box.width(), box.height())
        }
    }

    companion object {
        fun capture(sensorToBuffer: Matrix, width: Int, height: Int): CameraFallbackBoxProjection? {
            if (width <= 0 || height <= 0) return null
            val bufferToSensor = Matrix()
            if (!sensorToBuffer.invert(bufferToSensor)) return null
            return CameraFallbackBoxProjection(bufferToSensor, width, height)
        }
    }
}

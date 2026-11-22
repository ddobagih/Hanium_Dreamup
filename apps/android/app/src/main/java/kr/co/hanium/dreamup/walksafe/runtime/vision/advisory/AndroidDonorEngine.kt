package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kr.co.hanium.dreamup.walksafe.inference.ArgbImage
import kr.co.hanium.dreamup.walksafe.runtime.vision.advisory.AdvisoryFit.Companion.SIZE

/** Accessed only by the advisory worker. Does not use the primary or FastSAM executors. */
internal class AndroidDonorEngine(private val context: Context) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val input = ByteBuffer.allocateDirect(3 * SIZE * SIZE * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val pixels = IntArray(SIZE * SIZE)
    private var session: OrtSession? = null

    private fun model(): OrtSession {
        session?.let { return it }
        val copy = File.createTempFile("e7-bollard-", ".onnx", context.codeCacheDir)
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            context.assets.open(ASSET).use { asset -> copy.outputStream().use { out ->
                val block = ByteArray(64 * 1024)
                while (true) {
                    val count = asset.read(block)
                    if (count < 0) break
                    sha.update(block, 0, count)
                    out.write(block, 0, count)
                }
            } }
            check(sha.digest().joinToString("") { "%02x".format(it) } == SHA256)
            val loaded = OrtSession.SessionOptions().use {
                it.setIntraOpNumThreads(2)
                it.setInterOpNumThreads(1)
                it.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                it.addConfigEntry("mlas.disable_kleidiai", "1")
                it.setCPUArenaAllocator(false)
                it.setMemoryPatternOptimization(false)
                env.createSession(copy.absolutePath, it)
            }
            try {
                fun checkType(info: Any, shape: LongArray) = check(info is TensorInfo &&
                    info.type == OnnxJavaType.FLOAT && info.shape.contentEquals(shape))
                checkType(loaded.inputInfo.values.single().info, INPUT_SHAPE)
                checkType(loaded.outputInfo.values.single().info, longArrayOf(1, 300, 6))
            } catch (failure: Exception) {
                loaded.close()
                throw failure
            }
            session = loaded
            return loaded
        } finally { copy.delete() }
    }

    fun infer(rgb: ArgbImage, stillCurrent: () -> Boolean): List<AdvisoryBox> {
        val model = model()
        if (!stillCurrent()) return emptyList()
        val fit = AdvisoryFit(rgb.width, rgb.height)
        val source = Bitmap.createBitmap(rgb.pixels, rgb.width, rgb.height, Bitmap.Config.ARGB_8888)
        try {
            val padded = Bitmap.createBitmap(fit.paddedWidth, fit.paddedHeight, Bitmap.Config.ARGB_8888)
            try {
                Canvas(padded).apply { drawColor(PAD_COLOR); drawBitmap(source, fit.padX.toFloat(), fit.padY.toFloat(), null) }
                val letterbox = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(letterbox).apply {
                        drawColor(PAD_COLOR)
                        drawBitmap(padded, null, Rect(fit.x, fit.y, fit.x + fit.width, fit.y + fit.height), Paint(Paint.FILTER_BITMAP_FLAG))
                    }
                    letterbox.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
                } finally { letterbox.recycle() }
            } finally { padded.recycle() }
        } finally { source.recycle() }
        input.rewind()
        for (shift in intArrayOf(16, 8, 0)) for (pixel in pixels) input.put(((pixel shr shift) and 255) / 255f)
        input.rewind()
        if (!stillCurrent()) return emptyList()
        return OnnxTensor.createTensor(env, input, INPUT_SHAPE).use { tensor ->
            model.run(mapOf(model.inputNames.single() to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val rows = (result[0].value as Array<Array<FloatArray>>).single()
                rows.mapNotNull(fit::decode)
            }
        }
    }

    override fun close() { session?.close(); session = null }

    companion object {
        const val ASSET = "models/advisory/near_candidate.onnx"
        const val SHA256 = "c715e8537680add56d37306512a1ee19627ecc94b6af637446eb5d4df6aa0ef3"
        private val INPUT_SHAPE = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
        private val PAD_COLOR = Color.rgb(114, 114, 114)
    }
}

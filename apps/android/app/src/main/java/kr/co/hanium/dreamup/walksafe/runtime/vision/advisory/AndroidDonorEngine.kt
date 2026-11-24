package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.inference.ArgbImage
import kr.co.hanium.dreamup.walksafe.inference.DelegateFallbackRuntime
import kr.co.hanium.dreamup.walksafe.inference.DetectorAssetIntegrityFailure
import kr.co.hanium.dreamup.walksafe.inference.DetectorLoadFailureCode
import kr.co.hanium.dreamup.walksafe.inference.DetectorNativeCleanupFailure
import kr.co.hanium.dreamup.walksafe.inference.DetectorTensorContractViolation
import kr.co.hanium.dreamup.walksafe.inference.ModelRuntimeOptions
import kr.co.hanium.dreamup.walksafe.runtime.vision.advisory.AdvisoryFit.Companion.SIZE

/** Accessed only by the advisory worker. Does not use the primary or FastSAM executors. */
internal class AndroidDonorEngine(
    private val context: Context,
    private val preferGpu: Boolean = BuildConfig.NO_DEVICE_CHECK,
    private val profilingPrefix: String? = null,
) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val input = ByteBuffer.allocateDirect(3 * SIZE * SIZE * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val pixels = IntArray(SIZE * SIZE)
    private var runtime: DelegateFallbackRuntime<DonorSession>? = null
    private var loggedDelegate: String? = null

    private fun model(): DelegateFallbackRuntime<DonorSession> = runtime
        ?: DelegateFallbackRuntime(
            ModelRuntimeOptions(if (preferGpu) "gpu" else "cpu", numThreads = 2, fallbackToCpu = preferGpu),
            ::openSession,
        ).also { runtime = it }

    private fun openSession(delegate: String): DonorSession {
        if (delegate == "gpu") {
            check(OrtProvider.WEBGPU in OrtEnvironment.getAvailableProviders()) { "Android WebGPU provider unavailable" }
        }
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
            if (sha.digest().joinToString("") { "%02x".format(it) } != SHA256) {
                throw DetectorAssetIntegrityFailure(DetectorLoadFailureCode.HASH_MISMATCH, "advisory model hash differs")
            }
            val loaded = ortCall(delegate, "initialize") {
                OrtSession.SessionOptions().use {
                    it.setIntraOpNumThreads(2)
                    it.setInterOpNumThreads(1)
                    it.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    it.addConfigEntry("mlas.disable_kleidiai", "1")
                    it.setCPUArenaAllocator(false)
                    it.setMemoryPatternOptimization(false)
                    // Keep the exact ONNX model and original CPU operator fallback, not NNAPI.
                    if (delegate == "gpu") it.addWebGPU(emptyMap())
                    profilingPrefix?.let(it::enableProfiling)
                    env.createSession(copy.absolutePath, it)
                }
            }
            try {
                fun requireTensor(info: Any?, shape: LongArray, code: DetectorLoadFailureCode) {
                    if (info !is TensorInfo || info.type != OnnxJavaType.FLOAT || !info.shape.contentEquals(shape)) {
                        throw DetectorTensorContractViolation(code, "advisory tensor contract differs")
                    }
                }
                requireTensor(loaded.inputInfo.values.singleOrNull()?.info, INPUT_SHAPE,
                    DetectorLoadFailureCode.INPUT_CONTRACT_MISMATCH)
                requireTensor(loaded.outputInfo.values.singleOrNull()?.info, OUTPUT_SHAPE,
                    DetectorLoadFailureCode.OUTPUT_CONTRACT_MISMATCH)
                return DonorSession(loaded, loaded.inputNames.single())
            } catch (failure: Throwable) {
                try { loaded.close() } catch (cleanup: Throwable) {
                    failure.addSuppressed(cleanup)
                    throw DetectorNativeCleanupFailure(failure)
                }
                throw failure
            }
        } finally { copy.delete() }
    }

    fun infer(rgb: ArgbImage, stillCurrent: () -> Boolean): List<AdvisoryBox> {
        if (!stillCurrent()) return emptyList()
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
        val started = System.nanoTime()
        val rows = model.run { owner ->
            if (!stillCurrent()) return@run null
            input.rewind()
            ortCall(model.runtime.activeDelegate, "invoke") {
                OnnxTensor.createTensor(env, input, INPUT_SHAPE).use { tensor ->
                    owner.session.run(mapOf(owner.inputName to tensor)).use { result ->
                        @Suppress("UNCHECKED_CAST")
                        (result[0].value as Array<Array<FloatArray>>).single()
                    }
                }
            }
        } ?: return emptyList()
        val active = model.runtime
        if (loggedDelegate != active.activeDelegate) {
            loggedDelegate = active.activeDelegate
            val gpu = active.activeDelegate == "gpu"
            val provider = if (gpu) "WebGPU+CPU" else "CPU"
            val coverage = if (gpu) "unverified" else "not_applicable"
            Log.i("WalkSafeVisionBackend", "model=advisory_yolo requested=${active.requestedDelegate} " +
                "provider=$provider elapsedMs=${(System.nanoTime() - started) / 1_000_000} " +
                "gpuCoverage=$coverage fallback=${active.fallbackReason}")
        }
        return rows.mapNotNull(fit::decode)
    }

    internal fun observedRuntime() = runtime?.runtime
    internal fun endProfiling(): String? = runtime?.run { it.session.endProfiling() }

    override fun close() {
        val active = runtime
        runtime = null
        active?.close()
    }

    private class DonorSession(val session: OrtSession, val inputName: String) : Closeable {
        override fun close() = session.close()
    }

    private inline fun <T> ortCall(delegate: String, phase: String, block: () -> T): T = try { block() }
        catch (error: OrtException) {
            if (delegate == "gpu") {
                val detail = error.message?.replace('\n', ' ')?.take(320)
                Log.w("WalkSafeVisionBackend", "model=advisory_yolo provider=WebGPU phase=$phase code=${error.code} detail=$detail")
            }
            throw IllegalStateException("advisory ONNX runtime: ${error.code}", error)
        }

    companion object {
        const val ASSET = "models/advisory/near_candidate.onnx"
        const val SHA256 = "c715e8537680add56d37306512a1ee19627ecc94b6af637446eb5d4df6aa0ef3"
        private val INPUT_SHAPE = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
        private val OUTPUT_SHAPE = longArrayOf(1, 300, 6)
        private val PAD_COLOR = Color.rgb(114, 114, 114)
    }
}

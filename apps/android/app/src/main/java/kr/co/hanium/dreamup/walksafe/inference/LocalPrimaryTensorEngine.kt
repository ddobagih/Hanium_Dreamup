package kr.co.hanium.dreamup.walksafe.inference

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import kr.co.hanium.dreamup.walksafe.BuildConfig
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionInvokeResult
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionModelSpec
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionNativeEngine
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionRuntimeCodec
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.TensorFlowLite
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory

/** Created only on the primary model's dedicated native owner. */
internal class LocalPrimaryTensorEngine(context: Context, private val spec: VisionModelSpec) : VisionNativeEngine {
    init { PrimaryTensorEngines.requireLocalAuthority(context) }
    private val ownerThread = Thread.currentThread()
    private val startedNs = System.nanoTime()
    private val nativeRuntimeVersion = requireNotNull(TensorFlowLite.runtimeVersion()).also { require(it.isNotBlank()) }
    private val recorder = DetectorLoadTimingRecorder()
    private val options = VisionRuntimeCodec.decodeOptions(spec.runtimeJson)
    private val directNoCheck = BuildConfig.NO_DEVICE_CHECK && Application.getProcessName() == context.packageName
    private val inputSize = spec.inputShape[1]
    private val outputShape = spec.outputShapes.single()
    private val model = recorder.measure(AndroidDetectorLoadPhase.ASSET_INTEGRITY, spec.modelKey) {
        ModelAssetIntegrity.check(spec.assetSha256) { context.assets.open(spec.assetPath) }?.let {
            throw DetectorAssetIntegrityFailure(it, "primary model asset ${it.name.lowercase()}")
        }
        recorder.measure(AndroidDetectorLoadPhase.ASSET_MAP, spec.modelKey) { loadMappedAsset(context, spec.assetPath) }
    }
    private val cache = if (options.delegate == "gpu") {
        GpuSerializationCache.prepare(options.gpuSerializationCacheEnabled) {
            recorder.measure(AndroidDetectorLoadPhase.GPU_CACHE_PREPARE, spec.modelKey, "gpu") {
                val contract = GpuSerializationContract(inputSize, options.numThreads, options.gpuPrecisionLossAllowed,
                    nativeRuntimeVersion, Build.FINGERPRINT, Build.SUPPORTED_ABIS.toList(), Build.VERSION.SDK_INT)
                GpuSerializationParameters(GpuSerializationCache.privateDirectory(context.noBackupFilesDir), contract.modelToken(model))
            }
        }
    } else null
    private val handle: PrimaryInterpreterHandle = if (options.delegate == "gpu" && cache != null) {
        // For direct use, applying the delegate to the pinned model is the actual compatibility test.
        if (!directNoCheck) {
            recorder.measure(AndroidDetectorLoadPhase.GPU_COMPATIBILITY, spec.modelKey, options.delegate) {
                CompatibilityList().use {
                    check(it.isDelegateSupportedOnThisDevice) { "GPU delegate unsupported on this device" }
                }
            }
        }
        cache.create(::createInterpreter)
    } else createInterpreter(null)
    private val loadMs = (System.nanoTime() - startedNs) / 1_000_000.0
    private var closed = false
    private var loggedFirstSuccessfulInvoke = false

    override val runtimeJson: String
        get() = PrimaryTensorRuntime.encodeObserved(AndroidDetectorRuntime(options.delegate, options.delegate,
            options.numThreads, gpuPrecisionLossAllowed = options.gpuPrecisionLossAllowed.takeIf { handle.gpuDelegateAttached },
            gpuSerializationCacheStatus = cache?.status, gpuSerializationCacheToken = cache?.modelToken,
            gpuSerializationCacheFailureReason = cache?.failureReason, modelOwnerPid = Process.myPid(),
            modelOwnerThreadId = ownerThread.id, nativeRuntimeVersion = nativeRuntimeVersion, nativeLoadMs = loadMs),
            options, handle.gpuDelegateAttached)

    override fun invoke(input: ByteBuffer, outputs: Array<ByteBuffer>, width: Int, height: Int): VisionInvokeResult {
        check(Thread.currentThread() === ownerThread) { "primary invoke must remain on its native owner" }
        check(!closed) { "primary native model is closed" }
        if (outputs.size != 1) throw DetectorTensorContractViolation(DetectorLoadFailureCode.OUTPUT_CONTRACT_MISMATCH,
            "primary requires exactly one output tensor")
        PrimaryTensorContract.requireBuffers(input, outputs[0], inputSize, outputShape, width, height)
        val started = System.nanoTime()
        handle.interpreter.run(input, outputs[0])
        val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
        if (directNoCheck && !loggedFirstSuccessfulInvoke) {
            loggedFirstSuccessfulInvoke = true
            val coverage = if (handle.gpuDelegateAttached) "may_include_cpu" else "not_applicable"
            Log.i("WalkSafeVisionBackend",
                "Primary invoke succeeded: model=${spec.modelKey} delegate=${options.delegate} elapsedMs=$elapsedMs gpuCoverage=$coverage")
        }
        return VisionInvokeResult(runtimeJson, 0.0, elapsedMs, 0.0)
    }

    override fun close() {
        check(Thread.currentThread() === ownerThread) { "primary close must remain on its native owner" }
        if (closed) return
        closed = true
        recorder.measure(AndroidDetectorLoadPhase.NATIVE_CLOSE, spec.modelKey, options.delegate) { handle.close() }
    }

    private fun createInterpreter(serialization: GpuSerializationParameters?): PrimaryInterpreterHandle {
        var gpu: GpuDelegate? = null
        var interpreter: Interpreter? = null
        try {
            @Suppress("DEPRECATION")
            val nativeOptions = Interpreter.Options().setNumThreads(options.numThreads).setUseNNAPI(options.delegate == "nnapi")
            if (options.delegate == "gpu") {
                val gpuOptions = GpuDelegateFactory.Options()
                    .setPrecisionLossAllowed(options.gpuPrecisionLossAllowed)
                    .setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED)
                    .setQuantizedModelsAllowed(true)
                serialization?.let { gpuOptions.setSerializationParams(it.directory.absolutePath, it.modelToken) }
                gpu = recorder.measure(AndroidDetectorLoadPhase.DELEGATE_INIT, spec.modelKey, options.delegate) { GpuDelegate(gpuOptions) }
                nativeOptions.addDelegate(gpu)
            }
            val created = recorder.measure(AndroidDetectorLoadPhase.INTERPRETER_INIT, spec.modelKey, options.delegate) {
                Interpreter(model, nativeOptions)
            }
            interpreter = created
            recorder.measure(AndroidDetectorLoadPhase.TENSOR_CHECK, spec.modelKey, options.delegate) {
                val input = if (created.inputTensorCount == 1) created.getInputTensor(0) else null
                val output = if (created.outputTensorCount == 1) created.getOutputTensor(0) else null
                DetectorTensorContract.requireInterpreterContract(created.inputTensorCount, created.outputTensorCount,
                    input?.dataType() == DataType.FLOAT32, output?.dataType() == DataType.FLOAT32,
                    input?.shape() ?: IntArray(0), output?.shape() ?: IntArray(0), inputSize, outputShape)
            }
            return PrimaryInterpreterHandle(created, gpu)
        } catch (failure: Throwable) {
            var cleanupFailed = false
            try { interpreter?.close() } catch (release: Throwable) {
                cleanupFailed = true; failure.addSuppressed(release)
            }
            try { gpu?.close() } catch (release: Throwable) {
                cleanupFailed = true; failure.addSuppressed(release)
            }
            if (cleanupFailed) throw DetectorNativeCleanupFailure(failure)
            throw failure
        }
    }

    private fun loadMappedAsset(context: Context, path: String): MappedByteBuffer = context.assets.openFd(path).use { descriptor ->
        descriptor.createInputStream().channel.use { channel ->
            channel.map(FileChannel.MapMode.READ_ONLY, descriptor.startOffset, descriptor.length)
        }
    }
}

private class PrimaryInterpreterHandle(val interpreter: Interpreter, private val gpu: GpuDelegate?) : Closeable {
    val gpuDelegateAttached get() = gpu != null
    override fun close() {
        try { interpreter.close() } finally { gpu?.close() }
    }
}

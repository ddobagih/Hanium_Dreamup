package kr.co.hanium.dreamup.walksafe.inference

import java.io.Closeable
import java.util.concurrent.CompletionStage
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionRuntimeFailures

/** Native cleanup failed, so opening a replacement could retain two live native runtimes. */
internal class DetectorNativeCleanupFailure(cause: Throwable, actualReleasedFuture: CompletionStage<*>? = null) :
    RuntimeException("native runtime cleanup failed", cause) {
    val actualReleasedFuture: CompletionStage<Unit>? = actualReleasedFuture?.thenApply { Unit }
}

/** Owns one native runtime at a time; callers serialize creation, use and close on their owner. */
internal class DelegateFallbackRuntime<T : Closeable>(
    private val options: ModelRuntimeOptions,
    private val create: (delegate: String) -> T,
) : Closeable {
    /** Metadata only; one snapshot is safe to read without entering the native owner. */
    @Volatile var runtime = AndroidDetectorRuntime(
        requestedDelegate = options.delegate,
        activeDelegate = options.delegate,
        numThreads = options.numThreads,
        gpuPrecisionLossAllowed = options.gpuPrecisionLossAllowed.takeIf { options.delegate == "gpu" },
    )
        private set
    private var closed = false
    private var resource: T = try {
        create(options.delegate)
    } catch (error: Throwable) {
        if (!canFallback(error)) throw error
        activateCpu("initialization", error)
    }

    fun <R> run(block: (T) -> R): R {
        check(!closed) { "detector runtime is closed" }
        return try {
            block(resource)
        } catch (error: Throwable) {
            if (!canFallback(error)) throw error
            // The failed delegate must not retain native buffers when the CPU replacement starts.
            try {
                resource.close()
            } catch (closeError: Throwable) {
                error.addSuppressed(closeError)
                closed = true
                throw error
            }
            closed = true
            resource = activateCpu("invoke", error)
            closed = false
            block(resource)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        resource.close()
    }

    // Delegate/native failures stay broad (TFLite reports delegate application as runtime errors),
    // but changing delegates cannot repair an asset or tensor contract failure.
    private fun canFallback(error: Throwable): Boolean =
        runtime.activeDelegate != "cpu" && options.fallbackToCpu &&
            error !is DetectorNativeCleanupFailure &&
            error !is DetectorCohortRetired &&
            error !is DetectorAttachmentInactive &&
            VisionRuntimeFailures.busy(error) == null &&
            error !is DetectorAssetIntegrityFailure &&
            error !is DetectorTensorContractViolation &&
            (error is RuntimeException || error is LinkageError)

    private fun activateCpu(phase: String, cause: Throwable): T {
        val cpu = try {
            create("cpu")
        } catch (cpuError: Throwable) {
            cpuError.addSuppressed(cause)
            throw cpuError
        }
        runtime = runtime.copy(
            activeDelegate = "cpu",
            fallbackUsed = true,
            fallbackReason = "${options.delegate}_${phase}_${cause.javaClass.simpleName}",
            gpuPrecisionLossAllowed = null,
        )
        return cpu
    }
}

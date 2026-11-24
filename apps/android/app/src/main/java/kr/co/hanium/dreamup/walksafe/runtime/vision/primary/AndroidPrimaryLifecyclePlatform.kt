package kr.co.hanium.dreamup.walksafe.runtime.vision.primary

import android.content.Context
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.inference.*
import kr.co.hanium.dreamup.walksafe.inference.composite.AndroidJointRuntimeLoader
import kr.co.hanium.dreamup.walksafe.inference.composite.JointRuntimeReleaseFence
import kr.co.hanium.dreamup.walksafe.inference.composite.ValidatedJointRuntimeChoice
import java.util.WeakHashMap

/** SDK operations at their original native/tuning call sites; obtaining Context remains lazy. */
internal class AndroidPrimaryLifecyclePlatform(
    private val context: () -> Context,
    private val restoreJoint: (TwoModelRuntimeConfig, () -> Boolean) -> AndroidJointRuntimeLoader.Prepared?,
    private val createInitial: (TwoModelRuntimeConfig?, ModelRuntimeOptions) -> AndroidDetectorLoadResult,
    private val processorCount: () -> Int,
    private val releaseFence: JointRuntimeReleaseFence = AndroidJointRuntimeLoader.releaseFence,
    private val prepareJoint: (TwoModelRuntimeConfig, ValidatedJointRuntimeChoice, () -> Boolean) -> AndroidJointRuntimeLoader.Prepared =
        { config, choice, current -> AndroidJointRuntimeLoader.prepare(context(), config, choice, current) },
) : PrimaryLifecyclePlatform {
    constructor(context: () -> Context) : this(context,
        { config, current -> AndroidJointRuntimeLoader.restore(context(), config, current) },
        { config, options ->
            if (BuildConfig.NO_DEVICE_CHECK) TfliteAndroidFrameDetector.createWithStatusLocal(context(),
                requireNotNull(config) { "Direct runtime requires its validated model configuration" }
                    .copy(fallbackModelKey = null, customTactile = null, cocoGeneral = null), options,
                YuvPreprocessingStrategy.FUSED_YUV_TO_TENSOR)
            else if (config == null) TfliteAndroidFrameDetector.createWithStatus(context(), options,
                YuvPreprocessingStrategy.FUSED_YUV_TO_TENSOR)
            else TfliteAndroidFrameDetector.createWithStatus(context(),
                config.copy(fallbackModelKey = null, customTactile = null, cocoGeneral = null), options,
                YuvPreprocessingStrategy.FUSED_YUV_TO_TENSOR)
        }, { Runtime.getRuntime().availableProcessors() })
    private data class PreparedSetting(val candidate: RuntimeCandidate, val intervalMs: Long?)
    private val prepared = WeakHashMap<TfliteAndroidFrameDetector, PreparedSetting>()
    override fun loadDefault() = prepareInitial(null, direct = false)
    override fun select(config: TwoModelRuntimeConfig, allowComparison: Boolean, current: () -> Boolean,
        progress: (String) -> Unit): AndroidDetectorLoadResult {
        releaseFence.ensureConfirmed()
        if (BuildConfig.NO_DEVICE_CHECK) {
            if (!current()) throw java.util.concurrent.CancellationException("Direct runtime preparation retired")
            progress("객체 모델 초기 준비 중")
            return prepareInitial(config, direct = true)
        }
        // Explicit rechecks must reach the isolated checker without retrying a previous GPU load
        // in the parent process. Ordinary/final application still restores the measured choice.
        val joint = if (allowComparison) null else restoreJoint(config, current)
        if (joint != null) {
            joint.load.detector?.let { synchronized(prepared) {
                prepared[it] = PreparedSetting(joint.choice.candidate.primary, joint.choice.candidate.primaryIntervalMs)
            } }
            return joint.load
        }
        if (!current()) throw java.util.concurrent.CancellationException("CPU preparation retired")
        // Cold GPU trials belong exclusively to the isolated two-model fixture worker, even when
        // an older caller requests comparison. A legacy single-model GPU cache is not that result.
        progress("객체 모델 초기 준비 중 · 샘플 이미지 성능 점검 전")
        return prepareInitial(config, direct = false)
    }

    private fun prepareInitial(config: TwoModelRuntimeConfig?, direct: Boolean): AndroidDetectorLoadResult {
        releaseFence.ensureConfirmed()
        val candidate = RuntimeSelectionPolicy.initialCpuCandidate(processorCount(), defaultThreads = 2)
        val options = if (direct) noCheckGpuOptions(candidate.numThreads)
        else ModelRuntimeOptions(delegate = "cpu", numThreads = candidate.numThreads,
            fallbackToCpu = false, gpuPrecisionLossAllowed = false, gpuSerializationCacheEnabled = false)
        val load = try { createInitial(config, options) }
        catch (error: DetectorNativeCleanupFailure) { releaseFence.retain(error); throw error }
        releaseFence.requireCleanResult(load)
        if (direct) {
            if (!load.detectorAvailable || !load.configLoaded || load.fallbackUsed) return load
            val reason = when (load.detector?.unifiedRuntimeSelection()?.activeDelegate) {
                "gpu" -> "DirectRuntimeGpuInitialized"
                "cpu" -> "DirectRuntimeCpuFallbackInitialized"
                else -> return load
            }
            return load.copy(reason = reason)
        }
        load.detector?.let { synchronized(prepared) { prepared[it] = PreparedSetting(candidate, null) } }
        return if (load.detectorAvailable && load.configLoaded && !load.fallbackUsed)
            load.copy(reason = SAFE_CPU_PREPARATION_REASON) else load
    }

    override fun prepareMeasuredChoice(config: TwoModelRuntimeConfig, choice: ValidatedJointRuntimeChoice,
        current: () -> Boolean): AndroidDetectorLoadResult {
        releaseFence.ensureConfirmed()
        if (!current()) throw java.util.concurrent.CancellationException("Measured preparation retired")
        val result = try { prepareJoint(config, choice, current) }
        catch (error: DetectorNativeCleanupFailure) { releaseFence.retain(error); throw error }
        releaseFence.requireCleanResult(result.load)
        result.load.detector?.let { synchronized(prepared) {
            prepared[it] = PreparedSetting(choice.candidate.primary, choice.candidate.primaryIntervalMs)
        } }
        return result.load
    }
    override fun logPreparationFailure(error: Throwable) {
        android.util.Log.w("WalkSafeRuntimeChoice", "Model preparation failed", error)
    }
    override fun close(detector: TfliteAndroidFrameDetector) {
        detector.close()
        synchronized(prepared) { prepared.remove(detector) }
    }
    override fun observedCandidate(detector: TfliteAndroidFrameDetector) =
        synchronized(prepared) { prepared[detector]?.candidate }
            ?: if (BuildConfig.NO_DEVICE_CHECK) {
                detector.unifiedRuntimeSelection()?.let { runtime ->
                    RuntimeBackend.entries.firstOrNull { it.delegate == runtime.activeDelegate }
                        ?.let { RuntimeCandidate(it, runtime.numThreads) }
                }
            } else null
    override fun measuredPrimaryIntervalMs(detector: TfliteAndroidFrameDetector) =
        synchronized(prepared) { prepared[detector]?.intervalMs }
    override fun firstSuccessfulDelegate(detector: TfliteAndroidFrameDetector) = detector.lifecycleTiming().phases.lastOrNull {
        it.phase == AndroidDetectorLoadPhase.FIRST_INFERENCE && it.outcome == AndroidDetectorPhaseOutcome.SUCCEEDED
    }?.delegate
    override fun availableProcessors() = processorCount()
    override fun sample(detector: TfliteAndroidFrameDetector): AndroidDetectionResult {
        val fixtures = RuntimeCalibrationFixtures(context())
        return detector.detectCalibrationImage(fixtures.loadArgb(fixtures.loadManifest().fixtures.first { it.required }))
    }
    override fun performance(detector: TfliteAndroidFrameDetector): PrimaryFixedFixtureResult {
        val fixtures = RuntimeCalibrationFixtures(context())
        val required = fixtures.loadManifest().fixtures.filter { it.required }
        return runPrimaryFixedFixtureBenchmark(required) { fixture ->
            detector.detectCalibrationImage(fixtures.loadArgb(fixture))
        }
    }

    companion object {
        const val SAFE_CPU_PREPARATION_REASON = "SafeCpuPreparationAwaitingSampleCheck"

        internal fun noCheckGpuOptions(numThreads: Int): ModelRuntimeOptions = ModelRuntimeOptions(
            delegate = "gpu", numThreads = numThreads, fallbackToCpu = true,
            gpuPrecisionLossAllowed = false, gpuSerializationCacheEnabled = true,
        )
    }
}


/** Original warm-up, three measured rounds, then an unmeasured delegate observation. */
internal fun <F> runPrimaryFixedFixtureBenchmark(required: List<F>, detect: (F) -> AndroidDetectionResult): PrimaryFixedFixtureResult {
    check(required.isNotEmpty())
    detect(required.first())
    val totalMs = mutableListOf<Long>(); val inferenceMs = mutableListOf<Long>(); val detectedObjects = mutableListOf<Int>()
    repeat(3) {
        required.forEach { fixture ->
            val detection = detect(fixture)
            totalMs += requireNotNull(detection.timing.totalMs)
            inferenceMs += requireNotNull(detection.timing.modelInferenceMs)
            detectedObjects += detection.detections.size
        }
    }
    return PrimaryFixedFixtureResult(required.size, totalMs.size, totalMs.sorted()[totalMs.size / 2],
        inferenceMs.sorted()[inferenceMs.size / 2], detect(required.first()).timing.modelRuntime?.activeDelegate ?: "unknown",
        detectedObjects.sum())
}

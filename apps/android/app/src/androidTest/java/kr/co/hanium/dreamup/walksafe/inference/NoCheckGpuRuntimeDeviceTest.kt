package kr.co.hanium.dreamup.walksafe.inference

import ai.onnxruntime.OrtEnvironment
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamModelContract
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeOptions
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.runtime.vision.advisory.AndroidDonorEngine
import kr.co.hanium.dreamup.walksafe.runtime.vision.primary.AndroidPrimaryLifecyclePlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Runs packaged models on a fixed public fixture without opening the camera or starting guidance. */
@RunWith(AndroidJUnit4::class)
class NoCheckGpuRuntimeDeviceTest {
    @Test(timeout = 150_000L)
    fun directYoloRunsWithGpuRequestedAndReportsActualBackend() {
        assumeTrue(BuildConfig.NO_DEVICE_CHECK)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "ONNX_ANDROID providers=${OrtEnvironment.getAvailableProviders()}\n")
        })
        val context = instrumentation.targetContext
        val load = TfliteAndroidFrameDetector.createWithStatusLocal(
            context,
            TwoModelRuntimeConfig.load(context).copy(fallbackModelKey = null, customTactile = null, cocoGeneral = null),
            AndroidPrimaryLifecyclePlatform.noCheckGpuOptions(numThreads = 2),
            YuvPreprocessingStrategy.FUSED_YUV_TO_TENSOR,
        )
        requireNotNull(load.detector) { load.reason }.use { detector ->
            val result = detector.detectCalibrationImage(positiveFixture())
            val runtime = requireNotNull(result.timing.modelRuntime)
            assertEquals("gpu", runtime.requestedDelegate)
            report("unified_yolo", runtime.activeDelegate, runtime.fallbackReason, result.timing.modelInferenceMs)
            assertDelegate(runtime.activeDelegate, runtime.fallbackUsed, runtime.fallbackReason)
            assertTrue(result.detections.any { it.bboxNorm.width > 0.01f && it.bboxNorm.height > 0.01f })
        }
    }

    @Test(timeout = 150_000L)
    fun directHomeFastSamRunsWithGpuRequestedAndReportsActualBackend() {
        assumeTrue(BuildConfig.NO_DEVICE_CHECK)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = positiveFixture()
        val epoch = SystemClock.elapsedRealtimeNanos()
        val deadline = epoch + TimeUnit.SECONDS.toNanos(90)
        val options = FastSamRuntimeOptions.forCameraTest(deadline, 2_000L)
        val received = CompletableFuture<FastSamResult<Unit>>()
        val service = FastSamRuntimeService(context, epoch, options, object : FastSamRuntimeService.Listener<Unit> {
            override fun onResult(result: FastSamResult<Unit>) { received.complete(result) }
            override fun onError(error: Throwable) { received.completeExceptionally(error) }
            override fun onDiscard(token: FastSamFrameToken, reason: String) {
                received.completeExceptionally(IllegalStateException("Model fixture discarded: $reason"))
            }
        })
        try {
            service.start().get(95, TimeUnit.SECONDS)
            val token = FastSamFrameToken(FastSamFrameToken.Source.CALIBRATION_FIXTURE, epoch, 1L, 0L, 0L,
                SystemClock.elapsedRealtimeNanos(), "nocheck-gpu-public-fixture", fixture.width, fixture.height)
            assertEquals(FastSamRuntimeService.Admission.ACCEPTED,
                service.submitArgb(fixture.width, fixture.height, fixture.pixels, token, Unit))
            val result = received.get(40, TimeUnit.SECONDS)
            assertEquals(token, result.token)
            assertEquals(FastSamModelContract.SHA256, result.runtime.modelSha256)
            assertEquals(FastSamRuntimeOptions.Backend.GPU, result.runtime.requestedBackend)
            val backend = result.runtime.actualBackend.name.lowercase()
            report("fastsam", backend, result.runtime.fallbackReason, result.inferenceMs)
            assertDelegate(backend, result.runtime.fallbackUsed, result.runtime.fallbackReason)
            assertEquals(backend == "gpu", result.runtime.gpuDelegateAttached)
        } finally {
            service.closeAsync().get(10, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 150_000L)
    fun donorPreservesDecodedBoxesAndProvesWebGpuNodeExecutionWhenSelected() {
        assumeTrue(BuildConfig.NO_DEVICE_CHECK)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtures = RuntimeCalibrationFixtures(context)
        val photos = fixtures.loadManifest().fixtures.filter { it.kind == RuntimeCalibrationFixtureKind.JPEG }
        val scratch = File(context.cacheDir, "donor-profile-${SystemClock.elapsedRealtimeNanos()}")
        check(scratch.mkdir())
        try {
            val expected = AndroidDonorEngine(context, preferGpu = false).use { cpu ->
                photos.map { cpu.infer(fixtures.loadArgb(it)) { true } }
            }
            assertTrue("No positive advisory fixture", expected.any { it.isNotEmpty() })
            AndroidDonorEngine(context, profilingPrefix = File(scratch, "nodes").absolutePath).use { candidate ->
                for ((i, photo) in photos.withIndex()) {
                    val actual = candidate.infer(fixtures.loadArgb(photo)) { true }.toMutableList()
                    assertEquals(expected[i].size, actual.size)
                    for (box in expected[i]) {
                        val index = actual.indexOfFirst {
                            it.id == box.id && kotlin.math.abs(it.score - box.score) < 0.002f && it.iou(box) > 0.98f
                        }
                        assertTrue("Advisory box diverged in ${photo.id}", index >= 0)
                        actual.removeAt(index)
                    }
                }
                val runtime = requireNotNull(candidate.observedRuntime())
                assertEquals("gpu", runtime.requestedDelegate)
                assertDelegate(runtime.activeDelegate, runtime.fallbackUsed, runtime.fallbackReason)
                report("advisory_yolo", runtime.activeDelegate, runtime.fallbackReason, null)
                val profile = JSONArray(File(requireNotNull(candidate.endProfiling())).readText())
                val counts = (0 until profile.length()).mapNotNull { index ->
                    profile.getJSONObject(index).optJSONObject("args")?.optString("provider")?.takeIf { it.isNotBlank() }
                }.groupingBy { it }.eachCount()
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                    putString("stream", "ADVISORY_NODES provider_events=$counts\n")
                })
                if (runtime.activeDelegate == "gpu") assertTrue(counts.any { (name, count) ->
                    name.equals("WebGpuExecutionProvider", ignoreCase = true) && count > 0
                })
            }
        } finally {
            scratch.deleteRecursively()
        }
    }

    private fun positiveFixture(): ArgbImage {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtures = RuntimeCalibrationFixtures(context)
        return fixtures.loadArgb(fixtures.loadManifest().fixtures.first {
            it.required && RuntimeCalibrationFixtureRole.POSITIVE in it.roles
        })
    }

    private fun assertDelegate(backend: String, fallback: Boolean, reason: String?) {
        assertTrue("Unexpected runtime: $backend fallback=$fallback reason=$reason",
            (backend == "gpu" && !fallback && reason == null) || (backend == "cpu" && fallback && !reason.isNullOrBlank()))
    }

    private fun report(model: String, backend: String, fallback: String?, ms: Number?) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("stream", "NO_CHECK_VISION model=$model requested=gpu actual=$backend inference_ms=$ms fallback=$fallback\n")
        })
    }
}

package kr.co.hanium.dreamup.walksafe.depth

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.toFeedbackCandidate
import kr.co.hanium.dreamup.walksafe.inference.ArgbImage
import kr.co.hanium.dreamup.walksafe.inference.ModelRuntimeOptions
import kr.co.hanium.dreamup.walksafe.inference.TfliteAndroidFrameDetector
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeOptions
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionDiagnosticScope
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs the Android detector and distance pipeline on frozen, aligned RGB and sparse depth. */
@RunWith(AndroidJUnit4::class)
class RecordedDepthReplayAndroidTest {
    @Test
    fun replaysRecordedFramesThroughTheDetectorAndDistancePipeline() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("allowRecordedDepthReplay") == "true")
        val context = instrumentation.targetContext
        val input = File(context.cacheDir, "recorded-depth-replay")
        val recordRecognitionRows = InstrumentationRegistry.getArguments().getString("recordRecognitionRows") == "true"
        val recordAttribution = InstrumentationRegistry.getArguments().getString("recordDistanceAttribution") == "true"
        val fullDepthOnly = InstrumentationRegistry.getArguments().getString("recordFullDepthOnly") == "true"
        val withoutPose = InstrumentationRegistry.getArguments().getString("recordWithoutPose") == "true"
        val frames = JSONArray(File(input, "manifest.json").readText())
        assertTrue("The replay manifest must have frames", frames.length() > 0)
        val results = JSONArray()
        var previousDrive = ""
        var previousFrame = -2
        var pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        var policy = WalkSafeFeedbackPolicy()
        createRecordedDetector(context).use { detector ->
            for (index in 0 until frames.length()) {
                val frame = frames.getJSONObject(index)
                val drive = frame.getString("drive")
                val frameNumber = frame.getInt("frameNumber")
                if (drive != previousDrive || frameNumber != previousFrame + 1) {
                    pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
                    policy = WalkSafeFeedbackPolicy()
                }
                val id = frame.getString("id")
                val image = readReplayImage(File(input, "$id.png"))
                val depth = readReplayDepth(frame, File(input, "$id.u16"))
                assertEquals(image.width, frame.getInt("width"))
                assertEquals(image.height, frame.getInt("height"))
                val result = detector.detectCalibrationImage(image)
                assertTrue(result.inferenceCompleted)
                val cameraAtMs = if (fullDepthOnly) 1_000L + frame.getLong("captureOffsetMs") else (frameNumber + 1) * 100L
                val nowMs = cameraAtMs + 10_000L
                val frameId = cameraAtMs * 1_000_000L
                val snapshot = DepthFrameSnapshot(
                    frameTimestampNs = frameId, rawDepth = depth.takeUnless { fullDepthOnly },
                    rawConfidence = if (fullDepthOnly) null else ConfidenceImage8(depth.width, depth.height,
                        ByteArray(depth.width * depth.height) { pixel ->
                            if (depth.depthMetersAt(pixel % depth.width, pixel / depth.width) != null) -1 else 0
                        }),
                    fullDepth = depth.takeIf { fullDepthOnly }, fullDepthTimestampNs = frameId.takeIf { fullDepthOnly },
                    rawDepthTimestampNs = frameId.takeUnless { fullDepthOnly },
                    cameraImageTimestampNs = frameId, rawConfidenceTimestampNs = frameId.takeUnless { fullDepthOnly },
                    cameraPoseEvidence = if (withoutPose) null else CameraPoseEvidence(
                        1L, cameraAtMs, 0f, 0f, 0f, 0f, 0f, -1f,
                        imageProjection = CameraImageProjection(image.width, image.height, frame.getDouble("fx").toFloat(),
                            frame.getDouble("fy").toFloat(), frame.getDouble("cx").toFloat(),
                            frame.getDouble("cy").toFloat(), 1f, 0f, 0f, 0f, 1f, 0f),
                    ),
                )
                val outputs = pipeline.processPrealignedForTest(
                    snapshot, frameId, cameraAtMs, result.detections, capturedAtElapsedRealtimeMs = nowMs,
                )
                val byIndex = outputs.filter { it.sourceDetectionIndex != null }
                    .associateBy { requireNotNull(it.sourceDetectionIndex) }
                val predictions = JSONArray()
                for ((detectionIndex, detection) in result.detections.withIndex()) {
                    val output = byIndex[detectionIndex]
                    val box = detection.bboxNorm
                    val item = GuidanceRecognitionDisplay.item(
                        detection.className, detection.detectionConfidence, box, nowMs, output,
                    )
                    predictions.put(JSONObject().apply {
                        put("className", detection.className)
                        put("score", detection.detectionConfidence)
                        put("bbox", JSONArray(listOf(box.x, box.y, box.x + box.width, box.y + box.height)))
                        put("source", output?.source?.name)
                        put("sampleCount", output?.validSampleCount)
                        put("displayM", item.distanceM)
                        put("displayKind", output?.riskDistanceKind?.name)
                        put("measuredSurfaceRangeM", output?.measuredSurfaceRangeM?.takeIf { item.distanceM != null })
                        if (recordAttribution) {
                            put("riskDistanceM", output?.riskDistanceM)
                            put("surfaceBeforeDisplayM", output?.measuredSurfaceRangeM)
                            put("namedDisplayDepthContested", output?.namedDisplayDepthContested)
                        }
                        put("level", output?.userFacing?.messageLevel?.name)
                    })
                }
                val offered = policy.evaluateCandidates(outputs.mapNotNull { it.toFeedbackCandidate() }, true, nowMs)
                if (offered != null && policy.claimFeedbackDelivery(offered, nowMs, nowMs)) {
                    policy.confirmFeedbackDelivery(offered, nowMs)
                }
                results.put(JSONObject().apply {
                    put("id", id)
                    put("inferenceMs", result.timing.modelInferenceMs)
                    put("predictions", predictions)
                    put("offeredWarning", offered?.level?.name)
                    if (recordRecognitionRows) put("screenRows", recordedRecognitionRows(
                        frameId, nowMs, image.width, image.height, result.detections, outputs))
                })
                previousDrive = drive
                previousFrame = frameNumber
            }
        }
        File(context.cacheDir, "recorded-depth-results.json").writeText(results.toString())
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "Recorded-depth replay completed for " + results.length() + " frames\n")
        })
    }

    @Test
    fun replaysLabeledModelFixturesThroughTheAndroidDetector() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("allowLabeledModelReplay") == "true")
        val context = instrumentation.targetContext
        val input = File(context.cacheDir, "labeled-model-replay")
        val frames = JSONArray(File(input, "manifest.json").readText())
        assertTrue("The replay manifest must have frames", frames.length() > 0)
        val results = JSONArray()
        createRecordedDetector(context).use { detector ->
            for (index in 0 until frames.length()) {
                val id = frames.getJSONObject(index).getString("id")
                val result = detector.detectCalibrationImage(readReplayImage(File(input, "$id.png")))
                assertTrue("Incomplete inference for $id", result.inferenceCompleted)
                val predictions = result.detections.map { detection ->
                    val box = detection.bboxNorm
                    JSONObject().apply {
                        put("className", detection.className)
                        put("score", detection.detectionConfidence)
                        put("bbox", JSONArray(listOf(box.x, box.y, box.x + box.width, box.y + box.height)))
                    }
                }
                results.put(JSONObject().apply {
                    put("id", id)
                    put("inferenceMs", result.timing.modelInferenceMs)
                    put("predictions", JSONArray(predictions))
                })
            }
        }
        File(context.cacheDir, "labeled-model-results.json").writeText(results.toString())
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "Labeled-model replay completed for " + results.length() + " frames\n")
        })
    }

    @Test
    fun replaysCocoFixturesThroughTheAndroidFastSamDecoder() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("allowLabeledModelReplay") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val input = File(context.cacheDir, "labeled-model-replay")
        val manifest = JSONArray(File(input, "manifest.json").readText())
        val frames = (0 until manifest.length()).map { manifest.getJSONObject(it) }
            .filter { it.getString("variant") == "coco" }
        assertTrue("The replay manifest must have COCO frames", frames.isNotEmpty())
        val completions = LinkedBlockingQueue<Result<FastSamResult<String>>>()
        val listener = object : FastSamRuntimeService.Listener<String> {
            override fun onResult(result: FastSamResult<String>) { completions.add(Result.success(result)) }
            override fun onError(error: Throwable) { completions.add(Result.failure(error)) }
        }
        val deadlineNs = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(90)
        val options = FastSamRuntimeOptions(FastSamRuntimeOptions.Backend.CPU, 1, false, deadlineNs,
            800, true, false, true, deadlineNs)
        val scope = VisionDiagnosticScope(context)
        val service = FastSamRuntimeService(scope.context("recorded-fastsam"), 1L, options, listener)
        val results = JSONArray()
        try {
            service.start().get(25, TimeUnit.SECONDS)
            for ((index, frame) in frames.withIndex()) {
                val id = frame.getString("id")
                val image = readReplayImage(File(input, "$id.png"))
                val token = FastSamFrameToken(FastSamFrameToken.Source.CALIBRATION_FIXTURE, service.sessionEpoch,
                    index + 1L, 0, 0, SystemClock.elapsedRealtimeNanos(), id, image.width, image.height)
                assertEquals(FastSamRuntimeService.Admission.ACCEPTED,
                    service.submitArgb(image.width, image.height, image.pixels, token, id))
                val result = requireNotNull(completions.poll(20, TimeUnit.SECONDS)) { "No FastSAM result for $id" }
                    .getOrThrow()
                assertEquals(id, result.attachment)
                val boxes = result.masks.map { mask ->
                    JSONArray(listOf(mask.bboxLeft() / image.width, mask.bboxTop() / image.height,
                        mask.bboxRight() / image.width, mask.bboxBottom() / image.height))
                }
                results.put(JSONObject().put("id", id).put("inferenceMs", result.inferenceMs)
                    .put("boxes", JSONArray(boxes)))
                service.consumerIdleFuture().get(10, TimeUnit.SECONDS)
            }
        } finally {
            service.closeAsync().get(10, TimeUnit.SECONDS)
        }
        File(context.cacheDir, "labeled-fastsam-results.json").writeText(results.toString())
    }
}

internal fun createRecordedDetector(context: Context, ownerContext: Context? = null): TfliteAndroidFrameDetector {
    val diagnostic = ownerContext ?: VisionDiagnosticScope(context).context("recorded-replay")
    val runtime = ModelRuntimeOptions(delegate = "cpu", numThreads = 4)
    val load = TfliteAndroidFrameDetector.createWithStatus(diagnostic, runtimeOverride = runtime)
    return requireNotNull(load.detector) { load.reason }
}

internal fun readReplayImage(file: File): ArgbImage {
    val bitmap = requireNotNull(BitmapFactory.decodeFile(file.path))
    return try {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        ArgbImage(bitmap.width, bitmap.height, pixels)
    } finally {
        bitmap.recycle()
    }
}

internal fun readReplayDepth(frame: JSONObject, file: File): DepthImage16 {
    val width = frame.getInt("depthWidth")
    val height = frame.getInt("depthHeight")
    val bytes = file.readBytes()
    assertEquals(width * height * 2, bytes.size)
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return DepthImage16(width, height, IntArray(width * height) { data.get().toInt() and 0xffff })
}

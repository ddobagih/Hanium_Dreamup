package kr.co.hanium.dreamup.walksafe.depth

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.content.Context
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.RemoteVisionClient
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionDiagnosticScope
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.toFeedbackCandidate
import kr.co.hanium.dreamup.walksafe.inference.ArgbImage
import kr.co.hanium.dreamup.walksafe.inference.ModelRuntimeOptions
import kr.co.hanium.dreamup.walksafe.inference.TfliteAndroidFrameDetector
import kr.co.hanium.dreamup.walksafe.inference.tracking.*
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Optional calibrated capture replay. Score independent references outside the Android process. */
@RunWith(AndroidJUnit4::class)
class RecordedRangeReplayAndroidTest {
    @Test fun replayPhysicalCaptures() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        assumeTrue(assets.list("recorded_ranges")?.contains("recordings.json") == true)
        val manifest = JSONObject(assets.open("recorded_ranges/recordings.json").bufferedReader().use { it.readText() })
        val frames = manifest.getJSONArray("frames")
        val app = instrumentation.targetContext
        val scope = VisionDiagnosticScope(app)
        val owner = "recorded-" + UUID.randomUUID()
        val client = RemoteVisionClient.forMainProcess(app)
        val lease = client.acquireForDiagnostics(scope.owner(owner), SystemClock.elapsedRealtime() + 10_000L, scope.authority)
        val released = client.actualReleasedFuture(lease.cohortId)
        try {
            replay(frames, assets, scope.context(owner), File(app.filesDir, "recorded_results.jsonl"))
        } finally {
            client.requestExit(lease, "recording_replay_finished")
            released.toCompletableFuture().get(20, TimeUnit.SECONDS)
        }
    }

    private fun replay(frames: JSONArray, assets: AssetManager, context: Context, resultFile: File) {
        val load = TfliteAndroidFrameDetector.createWithStatus(context,
            runtimeOverride = ModelRuntimeOptions(delegate = "cpu", numThreads = 4, fallbackToCpu = false))
        val detector = requireNotNull(load.detector) { load.reason }
        detector.use {
            resultFile.bufferedWriter().use { writer ->
                var lastClip = ""
                var modelPipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
                var policy = WalkSafeFeedbackPolicy()
                val knownPipelines = mutableMapOf<String, ObjectDepthRuntimePipeline>()
                for (i in 0 until frames.length()) {
                    val f = frames.getJSONObject(i)
                    val clip = f.getString("clip")
                    if (clip != lastClip) {
                        lastClip = clip
                        modelPipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
                        policy = WalkSafeFeedbackPolicy()
                        knownPipelines.clear()
                    }
                    val input = Input(f, assets)
                    val record = JSONObject().put("id", f.getString("id"))
                    val started = SystemClock.elapsedRealtimeNanos()
                    val detections = if (f.has("rgb")) {
                        val bitmap = assets.open("recorded_ranges/" + f.getString("rgb")).use { BitmapFactory.decodeStream(it) }
                        val pixels = IntArray(bitmap.width * bitmap.height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        val image = ArgbImage(bitmap.width, bitmap.height, pixels)
                        bitmap.recycle()
                        detector.detectCalibrationImage(image).also { assertEquals("cpu", it.timing.modelRuntime!!.activeDelegate) }.detections
                    } else emptyList()
                    val detected = SystemClock.elapsedRealtimeNanos()
                    val measured = input.measure(modelPipeline, detections)
                    val byIndex = measured.associateBy { it.sourceDetectionIndex }
                    val action = policy.evaluateCandidates(measured.mapNotNull { it.toFeedbackCandidate() }, true, input.now)
                    record.put("decision_ms", (SystemClock.elapsedRealtimeNanos() - started) / 1e6)
                    record.put("rgb_to_detections_ms", (detected - started) / 1e6)
                    if (action != null) {
                        record.put("warning", JSONObject().put("level", action.level.name).put("track", action.trackId)
                            .put("message", action.message))
                        // Isolate policy replay from the wall-clock speech engine and its scheduling.
                        if (policy.claimFeedbackDelivery(action, input.now, input.now)) policy.confirmFeedbackDelivery(action, input.now)
                    }
                    val predictions = JSONArray()
                    val optical = input.opticalRanges(detections)
                    detections.forEachIndexed { index, d ->
                        predictions.put(input.result(d, byIndex[index]).put("optical_surface_m", optical[index] ?: JSONObject.NULL))
                    }
                    record.put("detections", predictions)
                    // Reference boxes only enter this independent diagnostic path after model inference.
                    val known = JSONArray()
                    val refs = f.getJSONArray("refs")
                    for (j in 0 until refs.length()) {
                        val r = refs.getJSONObject(j)
                        val box = r.getJSONArray("bbox")
                        val id = r.getString("id")
                        val d = DetectionCandidate(r.getString("cls"), 1f, RectNorm(
                            box.getDouble(0).toFloat(), box.getDouble(1).toFloat(),
                            box.getDouble(2).toFloat(), box.getDouble(3).toFloat()))
                        val p = knownPipelines.getOrPut(id) { ObjectDepthRuntimePipeline(rawDepthMotionOnly = true) }
                        val output = input.measure(p, listOf(d)).singleOrNull()
                        known.put(input.result(d, output).put("id", id)
                            .put("optical_surface_m", input.opticalRanges(listOf(d))[0] ?: JSONObject.NULL))
                    }
                    record.put("known", known)
                    writer.appendLine(record.toString())
                }
            }
        }
    }

    private class Input(private val frame: JSONObject, assets: AssetManager) {
        val now = frame.getLong("time_ms")
        private val width = frame.getInt("width")
        private val height = frame.getInt("height")
        private val dw = frame.getInt("depth_width")
        private val dh = frame.getInt("depth_height")
        private val key = VisualFrameKey(7L, now * 1_000_000L, now * 1_000_000L, now, 3L)
        private val mapper = LetterboxCoordinateMapper(ModelInputTransform(width, height, width, height, 1f, 0f, 0f), ImageSize(dw, dh))
        private val snapshot: DepthFrameSnapshot
        init {
            fun bytes(field: String) = assets.open("recorded_ranges/" + frame.getString(field)).use { it.readBytes() }
            val raw = bytes("raw")
            val conf = bytes("confidence")
            require(raw.size == dw * dh * 2 && conf.size == dw * dh)
            val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val depth = DepthImage16(dw, dh, IntArray(dw * dh) { buffer.get().toInt() and 65535 })
            snapshot = DepthFrameSnapshot(key.frameId, depth, ConfidenceImage8(dw, dh, conf), null,
                rawDepthTimestampNs = key.cameraTimestampNs, rawConfidenceTimestampNs = key.cameraTimestampNs,
                cameraImageTimestampNs = key.cameraTimestampNs)
        }

        // A per-frame optical coordinate basis leaves Euclidean range invariant. No inter-frame
        // ego motion or body pose is available. Never use this separate path for warning decisions.
        fun opticalRanges(detections: List<DetectionCandidate>): Map<Int?, Float?> {
            val k = frame.optJSONArray("intrinsics") ?: return emptyMap()
            if (detections.isEmpty()) return emptyMap()
            val projection = CameraImageProjection(width, height, k.getDouble(0).toFloat(), k.getDouble(1).toFloat(),
                k.getDouble(2).toFloat(), k.getDouble(3).toFloat(), 1f, 0f, 0f, 0f, 1f, 0f)
            val opticalPose = CameraPoseEvidence(1L, now, 0f, 0f, 0f, 0f, 0f, -1f, projection)
            val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
            return measure(pipeline, detections, snapshot.copy(cameraPoseEvidence = opticalPose))
                .associate { it.sourceDetectionIndex to it.measuredSurfaceRangeM }
        }

        fun measure(pipeline: ObjectDepthRuntimePipeline, detections: List<DetectionCandidate>,
            source: DepthFrameSnapshot = snapshot): List<TrackedObjectDepth> {
            if (detections.isEmpty()) return emptyList()
            val observations = detections.mapIndexed { index, d ->
                VisualTrackingObservation(index, key, key, VisualTrackingStatus.TRACKED, d, 1f, null, Point2(0f, 0f), 8, 8, 0f, false)
            }
            val tracking = VisualTrackingResult(key, key, observations, VisualTrackingMetrics(0L, observations.size, 0L, false, 2, 0))
            val input = requireNotNull(CurrentTrackedFrameObservation.fromTrackingResult(tracking, detections, true, now))
            return pipeline.processTrackedObservation(source, input, mapper, key.frameId, now)
        }

        fun result(d: DetectionCandidate, output: TrackedObjectDepth?): JSONObject {
            val item = GuidanceRecognitionDisplay.item(d.className, d.detectionConfidence, d.bboxNorm, now, output)
            val b = d.bboxNorm
            return JSONObject().put("cls", d.className).put("score", d.detectionConfidence.toDouble())
                .put("bbox", JSONArray(listOf(b.x, b.y, b.width, b.height)))
                .put("range", item.distanceM ?: JSONObject.NULL).put("kind", output?.riskDistanceKind?.name ?: JSONObject.NULL)
                .put("track", output?.trackId ?: JSONObject.NULL).put("source", output?.source?.name ?: JSONObject.NULL)
                .put("level", output?.userFacing?.messageLevel?.name ?: JSONObject.NULL)
        }
    }
}

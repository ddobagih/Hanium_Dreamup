package kr.co.hanium.dreamup.walksafe.depth

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kr.co.hanium.dreamup.walksafe.ForegroundAudioTestHost
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.ArgbImage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The oracle stays on the host. The APK receives only dated RGB and aligned stereo depth. */
@RunWith(AndroidJUnit4::class)
class WalkingWarningReplayAndroidTest {
    @Test
    fun playsRecordedWalksThroughTheWarningPolicyAndNativeKoreanSpeech() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("allowWalkingWarningReplay") == "true")
        val mode = arguments.getString("walkingInference") ?: "cached"
        val model = arguments.getString("walkingModel") ?: "active"
        require(mode == "cached" || mode == "live")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val cache = instrumentation.targetContext.cacheDir
        val input = File(cache, "walking-replay")
        val manifest = JSONArray(File(input, "manifest.json").readText())
        require(manifest.length() > 0)
        val groups = (0 until manifest.length()).map(manifest::getJSONObject).groupBy { it.getString("drive") }
        val results = JSONArray()
        ForegroundAudioTestHost.open(instrumentation).use {
            withRecordedWalkingDetector(instrumentation.targetContext, model) { detect ->
                for ((drive, frames) in groups) {
                    val session = replayDrive(detect, input, frames, mode)
                    results.put(session.put("drive", drive).put("inference", mode).put("model", model))
                    File(cache, "walking-warning-$mode.json").writeText(results.toString())
                }
            }
        }
    }

    private fun replayDrive(
        detect: (ArgbImage) -> AndroidDetectionResult,
        input: File,
        frames: List<JSONObject>,
        mode: String,
    ): JSONObject {
        val startOffset = frames.first().getLong("captureOffsetMs")
        val offsets = frames.map { it.getLong("captureOffsetMs") - startOffset }
        require(offsets.zipWithNext().all { (one, two) -> two > one })
        fun infer(frame: JSONObject): AndroidDetectionResult {
            val image = readReplayImage(File(input, frame.getString("id") + ".png"))
            require(image.width == frame.getInt("width") && image.height == frame.getInt("height"))
            return detect(image).also { assertTrue(it.inferenceCompleted) }
        }
        // Cached mode isolates policy and native delivery timing. Live mode includes image I/O
        // and CPU inference and takes the newest due frame when the consumer is behind capture.
        val cached = if (mode == "cached") frames.map(::infer) else emptyList()
        val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        val rows = JSONArray()
        val output = JSONObject().put("frames", rows)
        RecordedWalkingSpeech(InstrumentationRegistry.getInstrumentation()).use { speech ->
            val origin = SystemClock.elapsedRealtime() + 150L
            output.put("originElapsedMs", origin).put("firstCaptureOffsetMs", startOffset)
            var next = 0
            while (next < frames.size) {
                val remaining = origin + offsets[next] - SystemClock.elapsedRealtime()
                if (remaining > 0) SystemClock.sleep(remaining)
                val due = SystemClock.elapsedRealtime() - origin
                if (mode == "live") {
                    while (next + 1 < frames.size && offsets[next + 1] <= due) {
                        rows.put(JSONObject().put("id", frames[next].getString("id"))
                            .put("captureOffsetMs", offsets[next]).put("skippedByReplay", true))
                        next++
                    }
                }
                val frame = frames[next]
                val id = frame.getString("id")
                val capture = origin + offsets[next]
                val result = if (mode == "cached") cached[next] else infer(frame)
                val cameraMs = 1_000L + frame.getLong("captureOffsetMs")
                val frameId = cameraMs * 1_000_000L
                val depth = readReplayDepth(frame, File(input, "$id.u16"))
                // Stereo provides no ARCore Raw-confidence image. Only use the Full input.
                val snapshot = DepthFrameSnapshot(frameId, null, null, depth,
                    fullDepthTimestampNs = frameId, cameraImageTimestampNs = frameId,
                    cameraPoseEvidence = captureLocalPose(frame, cameraMs, frameId))
                val outputs = pipeline.processPrealignedForTest(snapshot, frameId, cameraMs, result.detections,
                    capturedAtElapsedRealtimeMs = capture)
                val row = speech.publish(id, result.detections, outputs)
                row.put("captureOffsetMs", offsets[next]).put("inferenceMs", result.timing.modelInferenceMs)
                    .put("personSupplementInferenceMs", result.timing.personSupplementInferenceMs)
                row.put("detections", JSONArray(result.detections.map { detection ->
                    JSONObject().put("class", detection.className).put("score", detection.detectionConfidence)
                        .put("box", detection.bboxNorm.xyxy())
                }))
                row.put("outputs", JSONArray(outputs.map { target ->
                    JSONObject().put("track", target.trackId).put("class", target.className)
                        .put("box", target.bboxNorm.xyxy()).put("level", target.userFacing.messageLevel.name)
                        .put("source", target.source.name).put("riskM", target.riskDistanceM)
                        .put("surfaceM", target.measuredSurfaceRangeM).put("ageFrames", target.trackAgeFrames)
                        .put("stableMs", target.trackStableMs).put("confidence", target.confidence.finalScore)
                }))
                rows.put(row)
                next++
            }
            speech.drain()
            output.put("events", speech.events)
        }
        return output
    }

    /** A distinct camera-local anchor per frame permits projection, but supplies no common
     * world frame, gravity, user direction, or body-to-camera offset. */
    private fun captureLocalPose(frame: JSONObject, cameraMs: Long, frameId: Long): CameraPoseEvidence =
        CameraPoseEvidence(frameId, cameraMs, 0f, 0f, 0f, 0f, 0f, -1f, CameraImageProjection(
            frame.getInt("width"), frame.getInt("height"),
            frame.getDouble("fx").toFloat(), frame.getDouble("fy").toFloat(),
            frame.getDouble("cx").toFloat(), frame.getDouble("cy").toFloat(),
            1f, 0f, 0f, 0f, 1f, 0f,
        ))

    private fun RectNorm.xyxy() = JSONArray(listOf(x, y, x + width, y + height))
}

package kr.co.hanium.dreamup.walksafe.depth

import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kr.co.hanium.dreamup.walksafe.ForegroundAudioTestHost
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Isolate a named person's distance continuation from detector/instance competition. Only
 * source boxes are supplied. Tracking, stereo sampling, selection and native speech stay live. */
@RunWith(AndroidJUnit4::class)
class WalkingDistanceAfterWarningAndroidTest {
    @Test(timeout = 180_000L)
    fun replaysOneAnnotatedPersonThroughTheDistanceAndSpeechOwners() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("allowWalkingDistanceOracle") == "true")
        require(args.getString("walkingReceiptGuards") == "true")
        val fixture = requireNotNull(args.getString("walkingDistanceSource"))
        require(fixture == "recorded" || fixture == "flat")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val cache = instrumentation.targetContext.cacheDir
        val input = File(cache, if (fixture == "recorded") "walking-distance-voice" else "distance-oracle-flat")
        val boxes = JSONObject(File(cache, "distance-oracle-$fixture-boxes.json").readText())
        val frames = JSONArray(File(input, "manifest.json").readText())
        val groups = (0 until frames.length()).map(frames::getJSONObject).groupBy { it.getString("drive") }
        require(frames.length() == boxes.length() && groups.isNotEmpty())
        val clips = JSONArray()
        ForegroundAudioTestHost.open(instrumentation).use {
            for ((drive, sources) in groups) {
                val pipeline = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
                val rows = JSONArray()
                RecordedWalkingSpeech(instrumentation).use { speech ->
                    val origin = SystemClock.elapsedRealtime() + 150L
                    for (frame in sources) {
                        val id = frame.getString("id")
                        require(boxes.has(id))
                        val offset = frame.getLong("captureOffsetMs")
                        val capture = origin + offset
                        val cameraMs = 1_000L + offset
                        val frameId = cameraMs * 1_000_000L
                        val token = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, 1L, frameId,
                            frameId, frameId, capture * 1_000_000L, drive, frame.getInt("width"), frame.getInt("height"))
                        val detections = boxes.optJSONArray(id)?.let { box ->
                            val left = box.getDouble(0).toFloat()
                            val top = box.getDouble(1).toFloat()
                            listOf(DetectionCandidate("person", 1f, RectNorm(left, top,
                                box.getDouble(2).toFloat() - left, box.getDouble(3).toFloat() - top)))
                        }.orEmpty()
                        val remaining = capture - SystemClock.elapsedRealtime()
                        if (remaining > 0L) SystemClock.sleep(remaining)
                        val snapshot = walkingFullDepthSnapshot(frame, input, token, cameraMs)
                        val outputs = pipeline.processPrealignedForTest(snapshot, frameId, cameraMs, detections,
                            capturedAtElapsedRealtimeMs = capture)
                        val row = speech.publish(id, detections, outputs).put("captureOffsetMs", offset)
                            .put("providedBoxes", detections.size)
                        row.put("outputs", JSONArray(outputs.map { target ->
                            val b = target.bboxNorm
                            val ui = GuidanceRecognitionDisplay.item(target.className, target.detectionConfidence,
                                b, capture, target)
                            JSONObject().put("track", target.trackId).put("class", target.className)
                                .put("box", JSONArray(listOf(b.x, b.y, b.x + b.width, b.y + b.height)))
                                .put("level", target.userFacing.messageLevel.name).put("source", target.source.name)
                                .put("surfaceM", target.measuredSurfaceRangeM).put("displayM", ui.distanceM)
                                .put("stableMs", target.trackStableMs).put("confidence", target.confidence.finalScore)
                        }))
                        rows.put(row)
                    }
                    speech.drain()
                    clips.put(JSONObject().put("drive", drive).put("fixture", fixture).put("originElapsedMs", origin)
                        .put("frames", rows).put("events", speech.events))
                }
            }
        }
        File(cache, "distance-oracle-$fixture-results.json").writeText(clips.toString())
    }

    /** Independent, file-only references for correlating captured guest audio with a number.
     * These do not use the walking output actor and cannot contribute warning or distance events. */
    @Test(timeout = 45_000L)
    fun rendersIndependentKoreanAudioReferences() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("allowWalkingDistanceAudioReferences") == "true")
        val numbers = requireNotNull(args.getString("walkingReferenceNumbers")).split(",")
        require(numbers.size in 1..8 && numbers.all { it.matches(Regex("[0-9]{1,2}\\.[0-9]")) })
        val wording = args.getString("walkingReferenceWording") ?: "original"
        require(wording == "original" || wording == "candidate")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val initialized = CountDownLatch(1)
        var ready = false
        val tts = TextToSpeech(context) { status -> ready = status == TextToSpeech.SUCCESS; initialized.countDown() }
        try {
            check(initialized.await(15L, TimeUnit.SECONDS) && ready)
            check(tts.setLanguage(Locale.KOREAN) >= 0)
            check(tts.voice.locale.language == "ko" && !tts.voice.isNetworkConnectionRequired)
            val completed = LinkedBlockingQueue<String>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) = Unit
                override fun onDone(utteranceId: String) { completed.add(utteranceId) }
                @Deprecated("Android callback") override fun onError(utteranceId: String) { completed.add("error:$utteranceId") }
            })
            for (number in numbers) {
                val file = File(context.cacheDir, "distance-oracle-audio-$wording-$number.wav")
                val text = if (wording == "candidate")
                    "카메라 기준 약 ${number.replace('.', '점')}미터, 감지된 표면까지입니다."
                    else "카메라에서 감지된 표면까지 약 ${number}미터입니다."
                check(tts.synthesizeToFile(text, Bundle(), file, number) == TextToSpeech.SUCCESS)
                check(completed.poll(8L, TimeUnit.SECONDS) == number && file.length() > 44L)
            }
        } finally { tts.shutdown() }
    }
}

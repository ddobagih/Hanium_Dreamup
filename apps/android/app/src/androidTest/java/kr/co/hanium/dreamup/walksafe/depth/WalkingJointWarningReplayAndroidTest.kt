package kr.co.hanium.dreamup.walksafe.depth

import android.os.SystemClock
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kr.co.hanium.dreamup.walksafe.ForegroundAudioTestHost
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownObjectDepthPipeline
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.ArgbImage
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.readWalkingInstanceMasks
import kr.co.hanium.dreamup.walksafe.runtime.vision.remote.VisionDiagnosticScope
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses only image, stereo depth and mask pixels in the app. Event and instance labels stay on the host. */
@RunWith(AndroidJUnit4::class)
class WalkingJointWarningReplayAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val cache get() = instrumentation.targetContext.cacheDir
    private val input get() = File(cache, "walking-replay")
    private val maxAge = UnknownObjectFeedbackPolicy.MAX_SOURCE_AGE_MS

    private data class Capture(val metadata: JSONObject, val cameraOrigin: Long) {
        val id = metadata.getString("id")
        val clip = metadata.getString("drive")
        val offset = metadata.getLong("captureOffsetMs")
        val cameraMs = cameraOrigin + offset
        val frameId = cameraMs * 1_000_000L
        fun token(epoch: Long, captured: Long) = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, epoch,
            frameId, frameId, frameId, captured * 1_000_000L, clip, metadata.getInt("width"), metadata.getInt("height"))
    }
    private data class Primary(val result: AndroidDetectionResult, val outputs: List<TrackedObjectDepth>)
    private data class Secondary(val outputs: List<TrackedObjectDepth>, val members: Map<String, List<Int>>,
        val retained: Set<String>, val maskBits: JSONObject, val reject: String?)
    private data class PairResult(val primary: Primary, val secondary: Secondary)

    @Test(timeout = 600_000L) fun playsNamedAndIndependentWarningsWithTheirOriginalCaptureLease() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("allowWalkingJointReplay") == "true")
        val mode = args.getString("walkingJointMode") ?: "cached"
        require(mode == "cached" || mode == "live")
        val groups = JSONArray(File(input, "manifest.json").readText()).objects().groupBy { it.getString("drive") }
        val archiveRows = if (mode == "cached") JSONArray(File(cache, "walking-secondary-cache.json").readText())
            .objects().flatMap { it.getJSONArray("frames").objects() }.associateBy { it.getString("id") } else emptyMap()
        val archive = if (mode == "cached") ZipFile(File(cache, "walking-secondary-masks.zip")) else null
        // Both remote models must belong to the same authenticated diagnostic walk.
        val owner = if (mode == "live") VisionDiagnosticScope(instrumentation.targetContext).context("walking-joint") else null
        val model = if (owner != null) WalkingFastSamModel(instrumentation.targetContext, owner) else null
        val results = JSONArray()
        archive.use { zip -> model.use { native ->
            native?.start()
            ForegroundAudioTestHost.open(instrumentation).use {
                createRecordedDetector(instrumentation.targetContext, owner).use { primaryModel ->
                    var cameraOrigin = 1_000L
                    for ((clip, metadata) in groups) {
                        val frames = metadata.map { Capture(it, cameraOrigin) }
                        check(frames.isNotEmpty() && frames.first().offset == 0L &&
                            frames.zipWithNext().all { (a, b) -> a.offset < b.offset })
                        val result = if (zip != null) cached(frames, primaryModel::detectCalibrationImage, zip, archiveRows)
                            else live(frames, primaryModel::detectCalibrationImage, requireNotNull(native))
                        results.put(result.put("clip", clip).put("mode", mode))
                        File(cache, "walking-joint-$mode.json").writeText(results.toString())
                        cameraOrigin = frames.last().cameraMs + 1_000L
                    }
                }
            }
        } }
    }

    private fun cached(frames: List<Capture>, detect: (ArgbImage) -> AndroidDetectionResult,
                       archive: ZipFile, maskRows: Map<String, JSONObject>): JSONObject {
        val nominalOrigin = 10_000L
        var nominal = nominalOrigin
        val depth = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        val other = UnknownObjectDepthPipeline({ nominal }, maxAge)
        val prepared = frames.map { f ->
            nominal = nominalOrigin + f.offset
            val tok = f.token(1L, nominal)
            val capturedDepth = frozenWalkingFullDepth(f.metadata, input, tok, f.cameraMs)
            val detected = primary(f, nominal, detect, depth, capturedDepth.snapshot)
            val masks = readWalkingInstanceMasks(archive, f.id, maskRows.getValue(f.id).getJSONArray("masks"),
                tok.width, tok.height)
            PairResult(detected, secondary(f, capturedDepth, masks, other, nominal, false))
        }
        val policy = UnknownObjectFeedbackPolicy()
        val first = JSONArray()
        val second = JSONArray()
        RecordedWalkingSpeech(instrumentation, frames.first().clip).use { speech ->
            val origin = SystemClock.elapsedRealtime() + 150L
            // Translate both ends of each recorded lease by one origin difference for the whole clip.
            // Late dispatch consumes the original 800 ms. It can never refresh the capture's deadline.
            val shift = origin - nominalOrigin
            for ((index, f) in frames.withIndex()) {
                waitUntil(origin + f.offset)
                val capture = origin + f.offset
                val p = prepared[index]
                second.put(publishSecondary(f, capture, p.secondary, shift, policy, speech, false))
                first.put(publishPrimary(f, capture, p.primary, shift, speech))
            }
            speech.drain()
            return JSONObject().put("origin", origin).put("cameraOrigin", frames.first().cameraOrigin)
                .put("primary", first).put("secondary", second).put("events", speech.events)
        }
    }

    private fun live(frames: List<Capture>, detect: (ArgbImage) -> AndroidDetectionResult,
                     model: WalkingFastSamModel): JSONObject {
        val depth = ObjectDepthRuntimePipeline(rawDepthMotionOnly = true)
        val other = UnknownObjectDepthPipeline(SystemClock::elapsedRealtime, maxAge)
        val policy = UnknownObjectFeedbackPolicy()
        RecordedWalkingSpeech(instrumentation, frames.first().clip).use { speech ->
            val pool = Executors.newSingleThreadExecutor()
            try {
                val origin = SystemClock.elapsedRealtime() + 150L
                // Models consume the capture timeline independently. One slow lane cannot move the other's clock.
                val aux = pool.submit<JSONArray> {
                    latest(frames, origin) { f, capture ->
                        val tok = f.token(model.sessionEpoch, capture)
                        val image = readReplayImage(File(input, f.id + ".png"))
                        val frozen = frozenWalkingFullDepth(f.metadata, input, tok, f.cameraMs)
                        val response = model.infer(image.width, image.height, image.pixels, tok, f.id)
                        val result = response.result
                        if (result == null) {
                            other.missed()
                            JSONObject().put("id", f.id).put("captured", capture).put("completed", SystemClock.elapsedRealtime())
                                .put("modelAdmission", response.admission.name).put("discard", response.discardReason)
                        } else {
                            val update = secondary(f, frozen, result.masks, other, SystemClock.elapsedRealtime(), true)
                            publishSecondary(f, capture, update, 0L, policy, speech, true)
                                .put("modelAdmission", response.admission.name).put("inferenceMs", result.inferenceMs)
                                .put("captureToDecodeMs", result.captureToDecodeCompleteMs)
                        }
                    }
                }
                val first = latest(frames, origin) { f, capture ->
                    val snapshot = walkingFullDepthSnapshot(f.metadata, input, f.token(1L, capture), f.cameraMs)
                    publishPrimary(f, capture, primary(f, capture, detect, depth, snapshot), 0L, speech)
                }
                val second = aux.get(60, TimeUnit.SECONDS)
                speech.drain()
                return JSONObject().put("origin", origin).put("cameraOrigin", frames.first().cameraOrigin)
                    .put("primary", first).put("secondary", second).put("events", speech.events)
            } finally { pool.shutdownNow() }
        }
    }

    private fun primary(f: Capture, captured: Long, detect: (ArgbImage) -> AndroidDetectionResult,
                        depth: ObjectDepthRuntimePipeline, snapshot: DepthFrameSnapshot): Primary {
        val result = detect(readReplayImage(File(input, f.id + ".png")))
        check(result.inferenceCompleted)
        return Primary(result, depth.processPrealignedForTest(snapshot, f.frameId, f.cameraMs,
            result.detections, capturedAtElapsedRealtimeMs = captured))
    }

    private fun secondary(f: Capture, frozen: FrozenUnknownDepthCapture, masks: List<InstanceMask>,
                          depth: UnknownObjectDepthPipeline, now: Long, saveBits: Boolean): Secondary {
        val processed = depth.process(frozen, frozen.token, masks, now)
        val tracks = (processed.objects + processed.proximityObjects).filter { it.walkingObstacleCandidate }
        val memberships = tracks.associate { t ->
            "unknown:${f.clip}:${t.trackId}" to processed.observations.filter {
                it.trackId == t.trackId || it.proximityRegionId == t.trackId
            }.map { it.sourceDetectionIndex }
        }
        val bits = JSONObject()
        if (saveBits) memberships.values.flatten().distinct().forEach { index ->
            val m = masks[index]
            bits.put(index.toString(), JSONObject().put("roi", JSONArray(listOf(m.maskLeft(), m.maskTop(),
                m.maskRightExclusive(), m.maskBottomExclusive()))).put("area", m.area())
                .put("bits", Base64.encodeToString(m.copyPackedBits(), Base64.NO_WRAP)))
        }
        return Secondary(tracks.map { it.copy(trackId = "unknown:${f.clip}:${it.trackId}") }, memberships,
            processed.retainedProximityRegionIds.mapTo(hashSetOf()) { "unknown:${f.clip}:$it" }, bits, processed.rejectionReason)
    }

    private fun publishPrimary(f: Capture, captured: Long, sample: Primary, shift: Long, speech: RecordedWalkingSpeech): JSONObject {
        val outputs = sample.outputs.map { it.shiftLease(shift) }
        return speech.publish(f.id, sample.result.detections, outputs).put("captured", captured)
            .put("inferenceMs", sample.result.timing.modelInferenceMs).put("frameId", f.frameId)
            .put("outputs", JSONArray(outputs.map(::trackRow)))
    }

    private fun publishSecondary(f: Capture, captured: Long, sample: Secondary, shift: Long, policy: UnknownObjectFeedbackPolicy,
                                 speech: RecordedWalkingSpeech, asynchronous: Boolean): JSONObject {
        val now = SystemClock.elapsedRealtime()
        val batch = policy.admit(sample.outputs.map { it.shiftLease(shift) }, f.frameId, f.cameraMs,
            captured * 1_000_000L, now, speech.epoch, speech.epoch, now)
        if (batch != null) check(batch.validUntilElapsedRealtimeMs == captured + maxAge)
        speech.updateSecondary(batch, sample.retained, asynchronous)
        return JSONObject().put("id", f.id).put("frameId", f.frameId).put("captured", captured).put("completed", now)
            .put("deadline", captured + maxAge).put("reject", sample.reject).put("nativeMasks", sample.maskBits)
            .put("admitted", JSONArray(batch?.outputs.orEmpty().map { item ->
                trackRow(item).put("maskIndices", JSONArray(sample.members[item.trackId].orEmpty()))
            }))
    }

    private fun TrackedObjectDepth.shiftLease(delta: Long): TrackedObjectDepth = if (delta == 0L) this else
        copy(sourceValidUntilElapsedRealtimeMs = sourceValidUntilElapsedRealtimeMs?.plus(delta),
            sourceObservedAtElapsedRealtimeMs = sourceObservedAtElapsedRealtimeMs?.plus(delta))

    private fun trackRow(t: TrackedObjectDepth) = JSONObject().put("track", t.trackId).put("level", t.userFacing.messageLevel.name)
        .put("class", t.className).put("index", t.sourceDetectionIndex).put("riskM", t.riskDistanceM)
        .put("observed", t.sourceObservedAtElapsedRealtimeMs).put("deadline", t.sourceValidUntilElapsedRealtimeMs)
        .put("box", JSONArray(listOf(t.bboxNorm.x, t.bboxNorm.y, t.bboxNorm.x + t.bboxNorm.width, t.bboxNorm.y + t.bboxNorm.height)))

    private fun latest(frames: List<Capture>, origin: Long, process: (Capture, Long) -> JSONObject): JSONArray {
        val rows = JSONArray()
        var index = 0
        while (index < frames.size) {
            waitUntil(origin + frames[index].offset)
            val due = SystemClock.elapsedRealtime() - origin
            while (index + 1 < frames.size && frames[index + 1].offset <= due) {
                rows.put(JSONObject().put("id", frames[index].id).put("skipped", true))
                index++
            }
            val frame = frames[index++]
            rows.put(process(frame, origin + frame.offset))
        }
        return rows
    }

    private fun waitUntil(at: Long) { val remaining = at - SystemClock.elapsedRealtime(); if (remaining > 0L) SystemClock.sleep(remaining) }
    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
}

package kr.co.hanium.dreamup.walksafe.depth

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kr.co.hanium.dreamup.walksafe.depth.unknown.CapturedUnknownSpatialSupport
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownDepthObservation
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownObjectDepthPipeline
import kr.co.hanium.dreamup.walksafe.feedback.WalkSafeFeedbackPolicy
import kr.co.hanium.dreamup.walksafe.feedback.toFeedbackCandidate
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the installed FastSAM model on the PNG/u16 pairs in cache/walking-replay.
 * Enable with instrumentation argument allowWalkingSecondaryReplay=true.
 * secondaryTiming=nominal runs every capture and archives its native mask bits.
 * secondaryTiming=live processes the latest due capture and enforces elapsed-time deadlines.
 * Both run the walking policy with simulated delivery receipts. The host holds all labels.
 */
@RunWith(AndroidJUnit4::class)
class RecordedWalkingSecondaryAndroidTest {
    @Test
    fun replaysRealFastSamMasksWithTheAlignedFullDepth() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("allowWalkingSecondaryReplay") == "true")
        val mode = args.getString("secondaryTiming") ?: "nominal"
        require(mode == "nominal" || mode == "live")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val inputName = args.getString("secondaryInput") ?: "walking-replay"
        require(inputName.matches(Regex("[A-Za-z0-9_-]+")))
        val input = File(context.cacheDir, inputName)
        val manifest = JSONArray(File(input, "manifest.json").readText())
        val groups = (0 until manifest.length()).map(manifest::getJSONObject).groupBy { it.getString("drive") }
        require(groups.isNotEmpty())
        val results = JSONArray()
        val output = File(context.cacheDir, "secondary-walking-$mode.json")
        WalkingFastSamModel(context).use { model ->
            model.start()
            val masksFile = File(context.cacheDir, "secondary-walking-masks.zip")
            val archive = if (mode == "nominal") ZipOutputStream(masksFile.outputStream().buffered()) else null
            archive.use {
                // Keep one remote model owner. Clip boundaries reset only depth/tracking history.
                var cameraOriginMs = 1_000L
                groups.forEach { (clip, frames) ->
                    results.put(replay(input, clip, frames, mode == "live", archive, model, cameraOriginMs))
                    output.writeText(results.toString())
                    cameraOriginMs += frames.last().getLong("captureOffsetMs") + 1_000L
                }
            }
        }
    }

    private fun replay(input: File, clip: String, frames: List<JSONObject>, live: Boolean,
                       archive: ZipOutputStream?, model: WalkingFastSamModel, cameraOriginMs: Long): JSONObject {
        val offsets = frames.map { it.getLong("captureOffsetMs") }
        require(offsets.first() == 0L && offsets.zipWithNext().all { (a, b) -> a < b })
        val walk = WalkRuntimeEpoch("recorded-secondary-$clip", 1L)
        val secondary = UnknownObjectFeedbackPolicy()
        val policy = WalkSafeFeedbackPolicy()
        var nominalClock = 10_000L
        val clock = { if (live) SystemClock.elapsedRealtime() else nominalClock }
        val pipeline = UnknownObjectDepthPipeline(clock, UnknownObjectFeedbackPolicy.MAX_SOURCE_AGE_MS)
        val rows = JSONArray()
        val output = JSONObject().put("drive", clip).put("live", live).put("frames", rows)
        val origin = SystemClock.elapsedRealtime() + 150L
        output.put("originElapsedMs", origin)
        var next = 0
        while (next < frames.size) {
            if (live) {
                val remaining = origin + frames[next].getLong("captureOffsetMs") - SystemClock.elapsedRealtime()
                if (remaining > 0) SystemClock.sleep(remaining)
                while (next + 1 < frames.size &&
                    origin + frames[next + 1].getLong("captureOffsetMs") <= SystemClock.elapsedRealtime()) {
                    rows.put(JSONObject().put("id", frames[next].getString("id")).put("skippedByReplay", true))
                    next++
                }
            }
            val frame = frames[next++]
            val id = frame.getString("id")
            val offset = frame.getLong("captureOffsetMs")
            val cameraMs = cameraOriginMs + offset
            val cameraNs = cameraMs * 1_000_000L
            val captured = if (live) origin + offset else 10_000L + offset
            nominalClock = captured
            val sample = readReplayImage(File(input, "$id.png"))
            require(sample.width == frame.getInt("width") && sample.height == frame.getInt("height"))
            val token = FastSamFrameToken(FastSamFrameToken.Source.LIVE_CAMERA, model.sessionEpoch,
                cameraNs, cameraNs, cameraNs, captured * 1_000_000L, clip, sample.width, sample.height)
            // For numerical replay, compute each frame's real mask outside the simulated source
            // clock. Its exact image attachment is verified before the capture/depth join.
            val modelToken = if (live) token else FastSamFrameToken(FastSamFrameToken.Source.CALIBRATION_FIXTURE,
                model.sessionEpoch, cameraNs, 0L, 0L, SystemClock.elapsedRealtimeNanos(), clip, sample.width, sample.height)
            val row = JSONObject().put("id", id).put("offsetMs", offset)
            rows.put(row)
            val inference = model.infer(sample.width, sample.height, sample.pixels, modelToken, id)
            row.put("modelAdmission", inference.admission.name)
            val result = inference.result
            if (result == null) {
                check(live) { "Reference model rejected $id: ${inference.admission}, ${inference.discardReason}" }
                row.put("modelDiscard", inference.discardReason)
                pipeline.missed()
                continue
            }
            row.put("inferenceMs", result.inferenceMs).put("maskDecodeMs", result.maskDecodeMs)
                .put("captureToDecodeMs", result.captureToDecodeCompleteMs)
            val capture = frozenWalkingFullDepth(frame, input, token, cameraMs)
            val actualStart = SystemClock.elapsedRealtime()
            val processed = pipeline.process(capture, token, result.masks, clock())
            check(live || processed.rejectionReason == null) { "Reference depth rejected $id: ${processed.rejectionReason}" }
            val now = clock()
            val objects = (processed.objects + processed.proximityObjects).map { it.copy(trackId = "unknown:$clip:${it.trackId}") }
            val batch = secondary.admit(objects, cameraNs, cameraMs, token.capturedElapsedNs, now, walk, walk, now)
            val offered = policy.evaluateCandidates(batch?.outputs.orEmpty().mapNotNull { it.toFeedbackCandidate() }, true, now)
            if (offered != null) {
                row.put("offeredUnderImmediateReceipt", JSONObject().put("track", offered.trackId)
                    .put("level", offered.level.name).put("text", offered.message))
                if (policy.claimFeedbackDelivery(offered, now, now)) policy.confirmFeedbackDelivery(offered, now)
            }
            row.put("depthWallMs", SystemClock.elapsedRealtime() - actualStart).put("completedAt", now)
                .put("reject", processed.rejectionReason).put("outputs", JSONArray(objects.map(::serialize)))
                .put("admitted", JSONArray(batch?.outputs.orEmpty().map(::serialize)))
            val observations = processed.observations.associateBy { it.sourceDetectionIndex }
            val support = if (live) null else CapturedUnknownSpatialSupport(capture, null)
            val wholeObjects = processed.objects.associateBy { it.trackId }
            row.put("masks", JSONArray(result.masks.mapIndexed { index, mask ->
                val observation = observations[index]
                if (archive != null) {
                    archive.putNextEntry(ZipEntry("$id/$index.bits"))
                    archive.write(mask.copyPackedBits())
                    archive.closeEntry()
                }
                maskFields(mask).put("track", observation?.trackId)
                    .put("association", observation?.associationStatus?.name)
                    .put("measuredRaySupport", measuredRaySupport(support, observation, wholeObjects[observation?.trackId]))
                    .put("proximity", observation?.proximityRegionId)
                    .put("depth", observation?.depth?.status?.name)
                    .put("depthReason", observation?.depth?.reason)
                    .put("distance", observation?.depth?.euclideanRangeM)
                    .put("show", observation?.walkingSelection?.show)
                    .put("warning", observation?.walkingSelection?.warningCandidate)
                    .put("selection", observation?.walkingSelection?.reason)
                    .put("spatial", observation?.spatialEvidence?.reason)
            }))
        }
        return output
    }

    /** Export pixels only when the three-point rule reproduces the published fresh radial range. */
    private fun measuredRaySupport(support: CapturedUnknownSpatialSupport?, observation: UnknownDepthObservation?,
                                   whole: TrackedObjectDepth?): JSONObject? {
        if (support == null || observation == null || whole?.depthAvailability != DepthAvailability.MEASURED ||
            observation.depth.source != "ARCORE_FULL_DEPTH") return null
        val output = whole.rayDistanceM ?: return null
        val points = support.points(observation.depth, observation.mask)
            .map { it to it.pointInAnchor.norm() }
            .filter { it.second.isFinite() && it.second in .1f..20f }
            .sortedBy { it.second }
        val lower = nearestCoherentMeasuredRange(points.map { it.second }) ?: return null
        if (kotlin.math.abs(lower - output) > .0001f) return null
        val start = points.indices.first { i ->
            i + 2 < points.size && points[i].second == lower &&
                points[i + 2].second - lower <= MAX_MEASURED_RANGE_SPREAD_M
        }
        val pixels = points.subList(start, start + 3).map { (point, radial) ->
            JSONArray(listOf(point.imageX, point.imageY, radial, -point.pointInAnchor.z))
        }
        return JSONObject().put("rangeM", output).put("cells", JSONArray(pixels))
    }

    private fun serialize(o: TrackedObjectDepth): JSONObject = JSONObject().put("track", o.trackId)
        .put("index", o.sourceDetectionIndex).put("rangeM", o.rayDistanceM).put("riskM", o.riskDistanceM)
        .put("level", o.userFacing.messageLevel.name).put("stableMs", o.trackStableMs)
        .put("ageFrames", o.trackAgeFrames).put("walking", o.walkingObstacleCandidate)

    private fun maskFields(mask: InstanceMask): JSONObject = JSONObject()
        .put("roi", JSONArray(listOf(mask.maskLeft(), mask.maskTop(), mask.maskRightExclusive(), mask.maskBottomExclusive())))
        .put("area", mask.area()).put("score", mask.score()).put("anchor", mask.anchorIndex())
        .put("proposalBox", JSONArray(listOf(mask.bboxLeft(), mask.bboxTop(), mask.bboxRight(), mask.bboxBottom())))
}

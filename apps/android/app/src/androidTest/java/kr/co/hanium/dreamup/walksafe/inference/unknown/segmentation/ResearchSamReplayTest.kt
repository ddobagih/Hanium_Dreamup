package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamModelContract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.core.CvType
import org.opencv.core.Mat

/** Replays source frames and frozen model outputs; never opens a camera or invokes a warning. */
@RunWith(AndroidJUnit4::class)
class ResearchSamReplayTest {
    @Test fun replayFrozenCaptures() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit -e fastSamTemporalReplay true is required", arguments.getString("fastSamTemporalReplay") == "true")
        check(BuildConfig.WALKSAFE_FASTSAM_TEMPORAL_DIAGNOSTICS)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rows = JSONArray()
        val directory = context.filesDir
        var observedFrames = 0
        var lastClip = -1
        var lastTimestamp = 0L
        ResearchSamProcessor.load(context.assets).use { processor ->
            val image = Mat()
            try {
                DataInputStream(BufferedInputStream(GZIPInputStream(File(directory, "fastsam-temporal-replay.bin.gz").inputStream()), 131_072)).use { data ->
                    check(data.readInt() == 0x53524D31)
                    val frameCount = data.readInt()
                    check(frameCount in 1..404)
                    for (index in 0 until frameCount) {
                        val clip = data.readInt()
                        val sourceIndex = data.readInt()
                        val timestamp = data.readLong()
                        val w = data.readUnsignedShort()
                        val h = data.readUnsignedShort()
                        check(clip in 0..2 && w in 1..640 && h in 1..640)
                        val observed = data.readBoolean()
                        if (clip != lastClip) {
                            lastClip = clip
                            lastTimestamp = 0
                            processor.reset()
                        }
                        check(timestamp > lastTimestamp)
                        lastTimestamp = timestamp
                        image.create(h, w, CvType.CV_8UC3)
                        val pixels = ByteArray(w * h * 3)
                        data.readFully(pixels)
                        check(image.put(0, 0, pixels) == pixels.size)
                        val row = JSONObject().put("clip", clip).put("index", sourceIndex).put("observed_input", observed)
                        val boxes = if (observed) {
                            val detections = FloatArray(FastSamModelContract.DETECTION_FLOATS) { data.readFloat() }
                            val prototypes = FloatArray(FastSamModelContract.PROTOTYPE_FLOATS) { data.readFloat() }
                            val started = System.nanoTime()
                            val result = processor.observe(timestamp, image, detections, prototypes, started)
                            val total = System.nanoTime() - started
                            val pool = FastSamDecoder().decodeResearch(detections, prototypes, w, h)
                            observedFrames++
                            row.put("counts", JSONArray(listOf(result.rawCount(), result.rgbCount(), result.semanticCount())))
                                .put("pool", JSONArray(pool.masks().map { mask ->
                                    JSONArray(listOf(mask.anchorIndex(), mask.maskLeft(), mask.maskTop(), mask.maskRightExclusive(),
                                        mask.maskBottomExclusive(), mask.area(), hex(mask.copyPackedBits())))
                                })).put("observed_union_areas", JSONArray(result.observations().map { it.area() }))
                                .put("timing_ns", JSONObject(mapOf("total" to total, "decode" to result.decodeNs(),
                                    "rgb_head" to result.planeNs(), "context_head" to result.contextNs(), "features" to result.baseNs(),
                                    "prototype" to result.prototypeNs(), "distribution" to result.distributionsNs(), "rf" to result.rankNs(),
                                    "selection" to result.selectionNs(), "rgb_policy" to result.rgbPolicyNs(), "extension" to result.extensionNs(),
                                    "parts" to result.partsNs(), "flow" to result.flowNs())))
                            result.boxes()
                        } else processor.intermediate(timestamp, image)
                        row.put("boxes", JSONArray(boxes.map { box ->
                            check(box.observationAgeNs() in 0..650_000_010L)
                            JSONArray(listOf(box.left(), box.top(), box.right(), box.bottom(), box.observed(), box.observationAgeNs()))
                        }))
                        rows.put(row)
                    }
                    check(data.read() == -1)
                }
            } finally { image.release() }
        }
        check(observedFrames > 0 && (0 until rows.length()).any { rows.getJSONObject(it).getJSONArray("boxes").length() > 0 })
        File(directory, "fastsam-temporal-replay-result.json").writeText(JSONObject()
            .put("device", Build.MODEL).put("abi", Build.SUPPORTED_ABIS.first()).put("rows", rows).toString())
    }

    private fun hex(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
}

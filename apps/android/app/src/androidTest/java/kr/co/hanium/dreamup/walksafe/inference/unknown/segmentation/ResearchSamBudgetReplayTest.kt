package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation

import android.os.Build
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.inference.RgbLetterboxPreprocessor
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamModelContract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.tensorflow.lite.Interpreter

/** Exact capture replay for parity, then a separate Android CPU forward on the same BGR input. */
@RunWith(AndroidJUnit4::class)
class ResearchSamBudgetReplayTest {
    @Test fun replayBudgetPhotos() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("fastSamBudgetReplay") == "true")
        check(BuildConfig.WALKSAFE_FASTSAM_BUDGET_SEM8)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val mode = ResearchSamProcessor.GpuMode.parse(args.getString("fastSamBudgetBackend") ?: "cpu")
        val power = context.getSystemService(PowerManager::class.java)
        fun thermal() = if (Build.VERSION.SDK_INT >= 29) power?.currentThermalStatus ?: -1 else -1
        val data = File(context.filesDir, "fastsam-budget-sem8-input.bin.gz")
        val results = JSONArray()
        var renderer: String
        ResearchSamProcessor.load(context.assets, mode, true).use { processor ->
            renderer = processor.gpuRenderer()
            CpuSam(context).use { engine ->
                val image = Mat()
                try {
                    DataInputStream(BufferedInputStream(GZIPInputStream(data.inputStream()), 131_072)).use { input ->
                        check(input.readInt() == 0x534d4238)
                        check(input.readInt() == 10)
                        repeat(10) { index ->
                            val id = input.readUTF()
                            val w = input.readUnsignedShort()
                            val h = input.readUnsignedShort()
                            check(w in 1..640 && h in 1..640)
                            val bgr = ByteArray(w * h * 3).also(input::readFully)
                            val det = floats(input, FastSamModelContract.DETECTION_FLOATS)
                            val proto = floats(input, FastSamModelContract.PROTOTYPE_FLOATS)
                            image.create(h, w, CvType.CV_8UC3)
                            check(image.put(0, 0, bgr) == bgr.size)
                            val frozen = processor.observe(index.toLong(), image, det, proto, System.nanoTime())
                            val before = thermal()
                            val e2eStart = System.nanoTime()
                            val outputs = engine.invoke(bgr, w, h)
                            val samEnd = System.nanoTime()
                            val android = processor.observe(index.toLong(), image, outputs.first, outputs.second, samEnd)
                            val end = System.nanoTime()
                            results.put(JSONObject().put("id", id).put("frozen", summary(frozen))
                                .put("android_cpu", summary(android)).put("sam_ms", ms(samEnd - e2eStart))
                                .put("total_ms", ms(end - e2eStart)).put("thermal_before", before)
                                .put("thermal_after", thermal()))
                        }
                        check(input.read() == -1)
                    }
                } finally { image.release() }
            }
        }
        File(context.filesDir, "fastsam-budget-sem8-result.json").writeText(JSONObject().put("device", Build.MODEL)
            .put("abi", Build.SUPPORTED_ABIS.first()).put("postprocess_backend", renderer)
            .put("captured_camera_frames", false).put("rows", results).toString())
    }

    private fun summary(frame: ResearchSamProcessor.Frame): JSONObject {
        val budget = requireNotNull(frame.budget())
        check(budget.attempted() <= 12 && budget.inspected().size <= 8 && budget.eligible().size <= 8 && budget.added() <= 4)
        check(budget.groups().size == budget.baseCount() + budget.added())
        check(frame.observations().size == budget.groups().size)
        check(budget.pool().map { it.anchorIndex() }.distinct().size == budget.pool().size)
        return JSONObject().put("width", frame.width()).put("height", frame.height())
            .put("pool", JSONArray(budget.pool().map(::mask)))
            .put("inspected", JSONArray(budget.inspected().toList())).put("eligible", JSONArray(budget.eligible().toList()))
            .put("scores", JSONArray(budget.probabilities().toList()))
            .put("attempted", budget.attempted()).put("base_count", budget.baseCount()).put("added", budget.added())
            .put("rgb200_ms", ms(budget.prefixNs())).put("refinement_ms", ms(budget.refinementNs()))
            .put("groups", JSONArray(budget.groups().mapIndexed { index, g ->
                JSONObject().put("seed", g.seed()).put("members", JSONArray(g.members().toList()))
                    .put("box", JSONArray(listOf(g.left(), g.top(), g.right(), g.bottom())))
                    .put("score", if (index < budget.baseCount()) JSONObject.NULL else g.semanticScore())
                    .put("mask", mask(frame.observations()[index]))
            }))
    }

    private fun mask(m: InstanceMask) = JSONArray(listOf(m.anchorIndex(), m.maskLeft(), m.maskTop(),
        m.maskRightExclusive(), m.maskBottomExclusive(), m.area(),
        MessageDigest.getInstance("SHA-256").digest(m.copyPackedBits()).joinToString("") { "%02x".format(it) }))

    private fun floats(input: DataInputStream, n: Int): FloatArray {
        val packed = ByteArray(n * Float.SIZE_BYTES).also(input::readFully)
        return FloatArray(n).also { ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
    }

    private fun ms(nanos: Long) = nanos / 1e6

    private class CpuSam(context: android.content.Context) : AutoCloseable {
        private val model = context.assets.open(FastSamModelContract.ASSET).use { it.readBytes() }.let { bytes ->
            ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply { put(bytes); rewind() }
        }
        private val cpu = Interpreter(model, Interpreter.Options().setNumThreads(4).setUseXNNPACK(true))
        private val input = ByteBuffer.allocateDirect(FastSamModelContract.INPUT_FLOATS * 4).order(ByteOrder.nativeOrder())
        private val scratch = FloatArray(FastSamModelContract.INPUT_FLOATS)
        private val outputs = (0..1).associateWith { i ->
            ByteBuffer.allocateDirect(cpu.getOutputTensor(i).numBytes()).order(ByteOrder.nativeOrder())
        }

        fun invoke(bgr: ByteArray, w: Int, h: Int): Pair<FloatArray, FloatArray> {
            val argb = IntArray(w * h) { i ->
                val j = i * 3
                0xff000000.toInt() or ((bgr[j + 2].toInt() and 255) shl 16) or
                    ((bgr[j + 1].toInt() and 255) shl 8) or (bgr[j].toInt() and 255)
            }
            RgbLetterboxPreprocessor.write(argb, w, h, FastSamModelContract.INPUT_SIZE, input, scratch)
            outputs.values.forEach(ByteBuffer::clear)
            cpu.runForMultipleInputsOutputs(arrayOf(input), outputs)
            val arrays = outputs.values.associateBy({ it.capacity() / 4 }) { bytes ->
                bytes.rewind()
                FloatArray(bytes.capacity() / 4).also { bytes.asFloatBuffer().get(it) }
            }
            return arrays.getValue(FastSamModelContract.DETECTION_FLOATS) to
                arrays.getValue(FastSamModelContract.PROTOTYPE_FLOATS)
        }

        override fun close() = cpu.close()
    }
}

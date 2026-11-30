package kr.co.hanium.dreamup.walksafe.runtime.vision.primary

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Process
import kr.co.hanium.dreamup.walksafe.UprightCameraImage
import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.feedback.DEMO_MEASURED_WARNING_MAX_AGE_MS
import kr.co.hanium.dreamup.walksafe.feedback.isExcludedObstacleYoloClass
import kr.co.hanium.dreamup.walksafe.inference.ArgbImage
import kr.co.hanium.dreamup.walksafe.inference.OwnedYuvFrame
import kr.co.hanium.dreamup.walksafe.inference.TwoModelClassMap
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/** One owned YUV frame in flight. The primary detector and AR render never wait for ONNX. */
internal class AuxiliaryYolo(
    private val context: Context,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "walkmate-aux-yolo")
    }
    private var busy = false
    @Volatile private var closed = false
    private var failed = false
    private var lastStarted: Long? = null
    private var engine: AuxiliaryYoloEngine? = null

    @Synchronized
    fun offer(frame: OwnedYuvFrame, snapshot: DetectionSnapshot, current: () -> Boolean,
        publish: (DetectionSnapshot) -> Unit) {
        val capture = snapshot.frameEvidence ?: return
        val capturedAt = snapshot.capturedAtElapsedRealtimeMs ?: return
        val now = clock()
        if (busy || failed || closed || now - capturedAt !in 0L..DEMO_MEASURED_WARNING_MAX_AGE_MS ||
            lastStarted?.let { now - it < INTERVAL_MS } == true) return
        val turns = capture.imageQuarterTurns
        if (turns !in 0..3 || !current()) return
        busy = true
        lastStarted = now
        worker.execute {
            fun live() = !closed && clock() - capturedAt in 0L..DEMO_MEASURED_WARNING_MAX_AGE_MS && current()
            try {
                if (!live()) return@execute
                val active = engine ?: AuxiliaryYoloEngine(context).also { engine = it }
                val image = UprightCameraImage.rotate(frame.toArgb(), turns)
                val boxes = active.infer(image, ::live)
                if (!live()) {
                    log("model=YOLO lane=aux_yolo stage=INFERENCE frame=${capture.frameId} reason=CAPTURE_RETIRED_OR_EXPIRED")
                    return@execute
                }
                val candidates = selectAuxiliaryYolo(boxes, snapshot.detections, turns).mapNotNull {
                    frame.cropRect.toValidSensorDetection(it, frame.width, frame.height)
                }
                log("model=YOLO lane=aux_yolo stage=INFERENCE frame=${capture.frameId} count=${candidates.size} " +
                    "elapsed_ms=${clock() - now} age_ms=${clock() - capturedAt}")
                // Keep the original camera and depth evidence, never a report image/lease.
                if (live()) publish(snapshot.copy(detections = candidates, originalCaptureOnly = true,
                    reportImage = null, reportCaptureFacts = null))
            } catch (error: Exception) {
                disable(error)
            } catch (error: LinkageError) {
                disable(error)
            } finally {
                synchronized(this) { busy = false }
            }
        }
    }

    private fun disable(error: Throwable) {
        synchronized(this) { failed = true }
        log("model=YOLO lane=aux_yolo stage=INFERENCE reason=ENGINE_UNAVAILABLE error=${error.javaClass.simpleName}")
        closeEngine()
    }

    private fun closeEngine() {
        val active = engine
        engine = null
        runCatching { active?.close() }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        worker.execute(::closeEngine)
        worker.shutdown()
    }

    private companion object { const val INTERVAL_MS = 2_000L }
}

/** Keep donor preprocessing and thresholds, but return ordinary normalized YOLO detections. */
internal class AuxiliaryYoloFit(private val sensorWidth: Int, private val sensorHeight: Int) {
    val padX = Math.rint(sensorWidth * .35).toInt()
    val padY = Math.rint(sensorHeight * .35).toInt()
    val paddedWidth = sensorWidth + 2 * padX
    val paddedHeight = sensorHeight + 2 * padY
    private val scale = minOf(SIZE.toDouble() / paddedWidth, SIZE.toDouble() / paddedHeight)
    val width = Math.rint(paddedWidth * scale).toInt()
    val height = Math.rint(paddedHeight * scale).toInt()
    val left = Math.rint((SIZE - width) / 2.0 - .1).toInt()
    val top = Math.rint((SIZE - height) / 2.0 - .1).toInt()

    fun decode(row: FloatArray): DetectionCandidate? {
        if (row.size != 6 || row[4] !in .50f..1f || row.any { !it.isFinite() } ||
            row[2] <= row[0] || row[3] <= row[1] || row[5] !in -.0001f..20.0001f) return null
        val id = row[5].roundToInt()
        if (abs(row[5] - id) > .0001f || isExcludedObstacleYoloClass(id)) return null
        val label = TwoModelClassMap.walkmate26Classes.getOrNull(id) ?: return null
        fun unmap(value: Float, inset: Int, pad: Int, size: Int) =
            (((value - inset) / scale.toFloat() - pad) / size).coerceIn(0f, 1f)
        val x1 = unmap(row[0], left, padX, sensorWidth)
        val y1 = unmap(row[1], top, padY, sensorHeight)
        val x2 = unmap(row[2], left, padX, sensorWidth)
        val y2 = unmap(row[3], top, padY, sensorHeight)
        val w = x2 - x1
        val h = y2 - y1
        if (w <= 0f || h <= 0f || y2 < .45f || x2 <= .25f || x1 >= .75f ||
            (if (id == 16) h < .18f else w * h < .04f)) return null
        return DetectionCandidate(label, row[4], RectNorm(x1, y1, w, h), rawYoloClassId = id)
    }

    companion object { const val SIZE = 768 }
}

internal fun selectAuxiliaryYolo(upright: List<DetectionCandidate>, primarySensor: List<DetectionCandidate>,
    turns: Int): List<DetectionCandidate> = buildList {
    for (box in upright.sortedByDescending { it.detectionConfidence }) {
        val sensor = box.copy(bboxNorm = UprightCameraImage.toSensor(box.bboxNorm, turns))
        fun overlaps(other: DetectionCandidate): Boolean {
            val otherClass = when (other.className) {
                "moving_e_scooter", "abandoned_e_scooter", "e_scooter_obstruction" -> "e_scooter"
                else -> other.className
            }
            if (sensor.className != otherClass) return false
            val a = sensor.bboxNorm
            val b = other.bboxNorm
            val overlap = (minOf(a.x + a.width, b.x + b.width) - maxOf(a.x, b.x)).coerceAtLeast(0f) *
                (minOf(a.y + a.height, b.y + b.height) - maxOf(a.y, b.y)).coerceAtLeast(0f)
            return overlap >= .55f * (a.width * a.height + b.width * b.height - overlap)
        }
        if (primarySensor.none(::overlaps) && none(::overlaps)) add(sensor)
    }
}

private class AuxiliaryYoloEngine(private val context: Context) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val input = ByteBuffer.allocateDirect(3 * SIZE * SIZE * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val pixels = IntArray(SIZE * SIZE)
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var session: OrtSession? = null

    private fun model(): OrtSession {
        session?.let { return it }
        val tmp = File.createTempFile("walkmate-aux-", ".onnx", context.codeCacheDir)
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            context.assets.open(ASSET).use { asset -> tmp.outputStream().use { out ->
                val block = ByteArray(64 * 1024)
                while (true) {
                    val count = asset.read(block)
                    if (count < 0) break
                    sha.update(block, 0, count)
                    out.write(block, 0, count)
                }
            } }
            check(sha.digest().joinToString("") { "%02x".format(it) } == SHA256)
            val loaded = OrtSession.SessionOptions().use {
                it.setIntraOpNumThreads(2)
                it.setInterOpNumThreads(1)
                it.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                it.addConfigEntry("mlas.disable_kleidiai", "1")
                it.setCPUArenaAllocator(false)
                it.setMemoryPatternOptimization(false)
                env.createSession(tmp.absolutePath, it)
            }
            try {
                fun checkTensor(info: Any, shape: LongArray) = check(info is TensorInfo &&
                    info.type == OnnxJavaType.FLOAT && info.shape.contentEquals(shape))
                checkTensor(loaded.inputInfo.values.single().info, INPUT_SHAPE)
                checkTensor(loaded.outputInfo.values.single().info, longArrayOf(1, 300, 6))
            } catch (failure: Exception) {
                loaded.close()
                throw failure
            }
            session = loaded
            return loaded
        } finally { tmp.delete() }
    }

    fun infer(image: ArgbImage, live: () -> Boolean): List<DetectionCandidate> {
        val model = model()
        if (!live()) return emptyList()
        val fit = AuxiliaryYoloFit(image.width, image.height)
        val source = Bitmap.createBitmap(image.pixels, image.width, image.height, Bitmap.Config.ARGB_8888)
        try {
            val padded = Bitmap.createBitmap(fit.paddedWidth, fit.paddedHeight, Bitmap.Config.ARGB_8888)
            try {
                Canvas(padded).apply { drawColor(PAD_COLOR); drawBitmap(source, fit.padX.toFloat(), fit.padY.toFloat(), null) }
                val letterbox = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(letterbox).apply {
                        drawColor(PAD_COLOR)
                        drawBitmap(padded, null, Rect(fit.left, fit.top, fit.left + fit.width, fit.top + fit.height), filterPaint)
                    }
                    letterbox.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
                } finally { letterbox.recycle() }
            } finally { padded.recycle() }
        } finally { source.recycle() }
        input.rewind()
        for (shift in 16 downTo 0 step 8) for (pixel in pixels) input.put(((pixel shr shift) and 255) / 255f)
        input.rewind()
        if (!live()) return emptyList()
        return OnnxTensor.createTensor(env, input, INPUT_SHAPE).use { tensor ->
            model.run(mapOf(model.inputNames.single() to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val rows = (result[0].value as Array<Array<FloatArray>>).single()
                rows.mapNotNull(fit::decode)
            }
        }
    }

    override fun close() { session?.close(); session = null }

    private companion object {
        const val SIZE = AuxiliaryYoloFit.SIZE
        const val ASSET = "models/advisory/near_candidate.onnx"
        const val SHA256 = "c715e8537680add56d37306512a1ee19627ecc94b6af637446eb5d4df6aa0ef3"
        const val PAD_COLOR = 0xff727272.toInt()
        val INPUT_SHAPE = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
    }
}

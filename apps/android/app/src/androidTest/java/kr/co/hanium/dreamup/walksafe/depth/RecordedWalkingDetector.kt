package kr.co.hanium.dreamup.walksafe.depth

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectorTiming
import kr.co.hanium.dreamup.walksafe.inference.ArgbImage
import kr.co.hanium.dreamup.walksafe.inference.PersonSupplementMerger
import kr.co.hanium.dreamup.walksafe.inference.TwoModelRuntimeConfig
import kr.co.hanium.dreamup.walksafe.inference.YoloEndToEndOutputParser
import kr.co.hanium.dreamup.walksafe.inference.YoloOutputFormat
import kr.co.hanium.dreamup.walksafe.inference.YoloRawOutputParser
import kr.co.hanium.dreamup.walksafe.inference.YuvImagePreprocessor
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter

/** A fixture-only model comparison. The installed model admission and device-check state are independent. */
internal fun withRecordedWalkingDetector(
    context: Context,
    model: String,
    replay: ((ArgbImage) -> AndroidDetectionResult) -> Unit,
) {
    if (model == "active") {
        createRecordedDetector(context).use { replay(it::detectCalibrationImage) }
        return
    }
    val bundle = TwoModelRuntimeConfig.load(context)
    val config = when (model) {
        "active-fixture" -> requireNotNull(bundle.unifiedWalksafe)
        "previous21" -> requireNotNull(TwoModelRuntimeConfig.parse(
            File(context.cacheDir, "previous21.json").readText()).unifiedWalksafe)
        "cocoPerson", "active-with-coco" -> requireNotNull(bundle.cocoGeneral).copy(allowlist = setOf("person"))
        else -> error("Unknown walking fixture model: $model")
    }
    require(TwoModelRuntimeConfig.assetMatches(context, config)) { "Recorded model digest differs" }
    val mappedModel = context.assets.openFd(config.asset).use { descriptor ->
        descriptor.createInputStream().channel.use { channel ->
            channel.map(FileChannel.MapMode.READ_ONLY, descriptor.startOffset, descriptor.length)
        }
    }
    val preprocess = YuvImagePreprocessor()
    val rows = YoloEndToEndOutputParser(config.inputSize, config::classNameForId,
        config::thresholdForClass, config::isAllowedClass, config::thresholdForClassId,
        pixelCoordinates = config.outputFormat == YoloOutputFormat.END_TO_END_XYXY_PIXELS)
    val raw = if (config.outputFormat.isRaw) YoloRawOutputParser(config.inputSize, config.classes.size,
        config::classNameForId, config::thresholdForClass, config::isAllowedClass, config.nmsIouThreshold,
        config.maxDetections, normalizedCoordinates = config.outputFormat == YoloOutputFormat.RAW_XYWH_NORMALIZED)
        else null
    Interpreter(mappedModel, Interpreter.Options().setNumThreads(4)).use { interpreter ->
        val inputTensor = interpreter.getInputTensor(0)
        val outputTensor = interpreter.getOutputTensor(0)
        require(inputTensor.dataType() == DataType.FLOAT32 && outputTensor.dataType() == DataType.FLOAT32)
        require(inputTensor.shape().contentEquals(intArrayOf(1, config.inputSize, config.inputSize, 3)))
        require(outputTensor.shape().contentEquals(config.outputTensorShape()))
        val buffer = ByteBuffer.allocateDirect(outputTensor.numBytes()).order(ByteOrder.nativeOrder())
        val flat = FloatArray(outputTensor.numElements())
        val floats = buffer.asFloatBuffer()
        val inferFixture: (ArgbImage) -> AndroidDetectionResult = { image ->
            val input = preprocess.preprocessBilinear(image, config.inputSize)
            input.inputBuffer.rewind()
            buffer.rewind()
            val started = System.nanoTime()
            interpreter.run(input.inputBuffer, buffer)
            val inferenceMs = (System.nanoTime() - started) / 1_000_000L
            floats.rewind()
            floats.get(flat)
            val parsed = raw?.parse(flat, input.transform) ?: rows.parse(flat)
            AndroidDetectionResult(parsed.mapNotNull(input.transform::modelDetectionToImageDetection),
                AndroidDetectorTiming(modelKey = model, modelInferenceMs = inferenceMs))
        }
        if (model == "active-with-coco") {
            // A measured alternative for these fixed images. The installed runtime uses its own model bundle.
            val merger = PersonSupplementMerger()
            createRecordedDetector(context).use { primary ->
                replay { image ->
                    val first = primary.detectCalibrationImage(image)
                    val additional = inferFixture(image)
                    first.copy(detections = merger.merge(first.detections, additional.detections),
                        timing = first.timing.copy(personSupplementInferenceMs = additional.timing.modelInferenceMs))
                }
            }
        } else {
            replay(inferFixture)
        }
    }
}

package kr.co.hanium.dreamup.walksafe.inference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class YoloEndToEndOutputParserTest {
    @Test
    fun parserUsesAssetConfidenceBoundariesForLegacyCustomCandidates() {
        val config = TwoModelRuntimeConfig.parse(File("src/main/assets/model-config/two_model_runtime.json").readText())
        val model = requireNotNull(config.customTactile)
        val parser = YoloEndToEndOutputParser(
            inputSize = model.inputSize,
            classNameForId = model::classNameForId,
            thresholdForClass = model::thresholdForClass,
            allowClass = model::isAllowedClass,
        )
        val boundaries = mapOf(
            "normal_tactile_block" to 0.25f,
            "damaged_tactile_block" to 0.35f,
            "tactile_damage_area" to 0.45f,
        )
        val output = FloatArray(300 * 6)
        boundaries.entries.forEachIndexed { index, (className, threshold) ->
            val classId = model.classes.indexOf(className).toFloat()
            row(output, row = index * 2, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = threshold - 0.01f, classId = classId)
            row(output, row = index * 2 + 1, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = threshold, classId = classId)
        }

        val detections = parser.parse(output)

        assertEquals(boundaries.keys.toList(), detections.map { it.className })
        detections.forEach { detection ->
            assertEquals(boundaries.getValue(detection.className), detection.detectionConfidence, 0.0001f)
        }
    }

    @Test
    fun parserConvertsPixelXyxyRowsToDetectionCandidates() {
        val parser = YoloEndToEndOutputParser(
            inputSize = 960,
            classNameForId = TwoModelClassMap::customTactileClassName,
            thresholdForClass = { 0.35f },
        )
        val output = FloatArray(300 * 6)
        row(output, row = 0, x1 = 96f, y1 = 192f, x2 = 480f, y2 = 672f, score = 0.80f, classId = 0f)

        val detections = parser.parse(output)

        assertEquals(1, detections.size)
        assertEquals("normal_tactile_block", detections.single().className)
        assertEquals(0.10f, detections.single().bboxNorm.x, 0.001f)
        assertEquals(0.20f, detections.single().bboxNorm.y, 0.001f)
        assertEquals(0.40f, detections.single().bboxNorm.width, 0.001f)
        assertEquals(0.50f, detections.single().bboxNorm.height, 0.001f)
    }

    @Test
    fun parserFiltersBelowThresholdAndCocoDisallowlist() {
        val parser = YoloEndToEndOutputParser(
            inputSize = 640,
            classNameForId = TwoModelClassMap::cocoClassName,
            thresholdForClass = { className -> if (className == "bench") 0.40f else 0.35f },
            allowClass = TwoModelClassMap::isAllowedCocoClass,
        )
        val output = FloatArray(300 * 6)
        row(output, row = 0, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = 0.90f, classId = 0f)
        row(output, row = 1, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = 0.20f, classId = 2f)
        row(output, row = 2, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = 0.90f, classId = 15f)

        val detections = parser.parse(output)

        assertEquals(1, detections.size)
        assertEquals("person", detections.single().className)
    }

    @Test
    fun parserRespectsSuppliedWalkMateClassIdsWithoutAssumingLegacyOrder() {
        val parser = YoloEndToEndOutputParser(
            inputSize = 640,
            classNameForId = TwoModelClassMap::unifiedWalksafeClassName,
            thresholdForClass = { 0.30f },
            allowClass = TwoModelClassMap::isAllowedUnifiedWalksafeClass,
        )
        val output = FloatArray(300 * 6)
        row(output, row = 0, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = 0.90f, classId = 4f)
        row(output, row = 1, x1 = 20f, y1 = 20f, x2 = 240f, y2 = 320f, score = 0.80f, classId = 0f)
        row(output, row = 2, x1 = 30f, y1 = 30f, x2 = 260f, y2 = 340f, score = 0.80f, classId = 1f)
        row(output, row = 3, x1 = 35f, y1 = 35f, x2 = 270f, y2 = 350f, score = 0.80f, classId = 9f)
        row(output, row = 4, x1 = 40f, y1 = 40f, x2 = 280f, y2 = 360f, score = 0.90f, classId = 21f)

        val detections = parser.parse(output)

        assertEquals(4, detections.size)
        assertEquals(listOf(4, 0, 1, 9), detections.map { it.rawYoloClassId })
        assertEquals("passenger_car", detections[0].className)
        assertEquals("linear_tactile_paving", detections[1].className)
        assertEquals("damaged_linear_tactile_paving", detections[2].className)
        assertEquals("abandoned_e_scooter", detections[3].className)
    }

    @Test
    fun parserAcceptsAlreadyNormalizedCoordinatesAndClampsBounds() {
        val parser = YoloEndToEndOutputParser(
            inputSize = 640,
            classNameForId = TwoModelClassMap::cocoClassName,
            thresholdForClass = { 0.35f },
            allowClass = TwoModelClassMap::isAllowedCocoClass,
        )
        val output = FloatArray(300 * 6)
        row(output, row = 0, x1 = -10f, y1 = -5f, x2 = 700f, y2 = 650f, score = 0.90f, classId = 0f)
        row(output, row = 1, x1 = 0.10f, y1 = 0.20f, x2 = 0.30f, y2 = 0.40f, score = 0.80f, classId = 1f)

        val detections = parser.parse(output)

        assertEquals(2, detections.size)
        assertEquals(0f, detections.first().bboxNorm.x, 0.001f)
        assertEquals(1f, detections.first().bboxNorm.width, 0.001f)
        assertEquals(0.10f, detections[1].bboxNorm.x, 0.001f)
        assertEquals(0.20f, detections[1].bboxNorm.y, 0.001f)
    }

    @Test
    fun parserTreatsSlightlyOutOfRangeNormalizedCoordinatesAsNormalized() {
        val parser = YoloEndToEndOutputParser(
            inputSize = 640,
            classNameForId = TwoModelClassMap::cocoClassName,
            thresholdForClass = { 0.35f },
            allowClass = TwoModelClassMap::isAllowedCocoClass,
        )
        val output = FloatArray(300 * 6)
        row(output, row = 0, x1 = -0.01f, y1 = 0.20f, x2 = 1.01f, y2 = 0.80f, score = 0.90f, classId = 0f)

        val detections = parser.parse(output)

        assertEquals(1, detections.size)
        assertEquals(0f, detections.single().bboxNorm.x, 0.001f)
        assertEquals(0.20f, detections.single().bboxNorm.y, 0.001f)
        assertEquals(1f, detections.single().bboxNorm.width, 0.001f)
        assertEquals(0.60f, detections.single().bboxNorm.height, 0.001f)
    }

    @Test
    fun parserKeepsRawClassIdForTensorShapeInspection() {
        val parser = YoloEndToEndOutputParser(
            inputSize = 640,
            classNameForId = { null },
            thresholdForClass = { 1f },
        )
        val output = FloatArray(300 * 6)
        row(output, row = 0, x1 = 0f, y1 = 0f, x2 = 100f, y2 = 100f, score = 0.55f, classId = 7f)

        val raw = parser.parseRaw(output)

        assertEquals(1, raw.size)
        assertEquals(7, raw.single().classId)
        assertTrue(raw.single().score > 0.5f)
    }

    @Test
    fun parserRejectsNonFiniteGeometryAndNonIntegerClassIds() {
        val parser = YoloEndToEndOutputParser(
            inputSize = 768,
            classNameForId = TwoModelClassMap::unifiedWalksafeClassName,
            thresholdForClass = { 0.20f },
        )
        val output = FloatArray(300 * 6)
        row(output, row = 0, x1 = Float.NaN, y1 = 10f, x2 = 200f, y2 = 300f, score = 0.90f, classId = 0f)
        row(output, row = 1, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = 0.90f, classId = 0.6f)
        row(output, row = 2, x1 = 10f, y1 = 10f, x2 = Float.POSITIVE_INFINITY, y2 = 300f, score = 0.90f, classId = 0f)

        assertTrue(parser.parse(output).isEmpty())
        assertTrue(parser.parseRaw(output).isEmpty())
    }

    @Test
    fun parserRejectsOutOfRangeConfidenceInsteadOfPromotingCorruptOutput() {
        val parser = YoloEndToEndOutputParser(
            inputSize = 768,
            classNameForId = TwoModelClassMap::unifiedWalksafeClassName,
            thresholdForClass = { 0.20f },
        )
        val output = FloatArray(300 * 6)
        row(output, row = 0, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = 1.01f, classId = 7f)
        row(output, row = 1, x1 = 10f, y1 = 10f, x2 = 200f, y2 = 300f, score = -0.1f, classId = 7f)

        assertTrue(parser.parse(output).isEmpty())
        assertTrue(parser.parseRaw(output).isEmpty())
    }

    @Test
    fun letterboxPaddingCannotSuppressThePartiallyVisiblePerson() {
        val transform = LetterboxTransform(384, 768, 768, 1f, 192f, 0f)
        assertPaddingCannotSuppressVisiblePerson(transform, null, 192f, 0f, 3f / 384f)
    }

    @Test
    fun sourceCropPaddingCannotSuppressThePartiallyVisiblePerson() {
        val transform = LetterboxTransform(768, 768, 768, 1f, 0f, 0f)
        val crop = YuvCropRect(384, 0, 768, 768)
        assertPaddingCannotSuppressVisiblePerson(transform, crop, 384f, .5f, 3f / 768f)
    }

    private fun assertPaddingCannotSuppressVisiblePerson(
        transform: LetterboxTransform,
        crop: YuvCropRect?,
        validLeft: Float,
        expectedLeft: Float,
        expectedWidth: Float,
    ) {
        val parser = YoloEndToEndOutputParser(768, { if (it == 20) "person" else null }, { .2f },
            pixelCoordinates = true)
        val output = FloatArray(300 * 6)
        // Same class, IoU above .97, but only the weaker box has any pixels in valid content.
        row(output, 0, 0f, 192f, validLeft, 480f, .95f, 20f)
        row(output, 1, 0f, 192f, validLeft + 3f, 480f, .8f, 20f)
        assertEquals(.95f, parser.parse(output).single().detectionConfidence, 0f)

        val image = requireNotNull(transform.modelDetectionToImageDetection(
            parser.parse(output, transform, crop).single(),
        ))
        val visible = if (crop == null) image else requireNotNull(
            crop.toValidSensorDetection(image, transform.imageWidth, transform.imageHeight),
        )
        assertEquals(.8f, visible.detectionConfidence, 0f)
        assertEquals(expectedLeft, visible.bboxNorm.x, 0f)
        assertEquals(expectedWidth, visible.bboxNorm.width, 0f)
    }

    private fun row(
        output: FloatArray,
        row: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        score: Float,
        classId: Float,
    ) {
        val offset = row * 6
        output[offset] = x1
        output[offset + 1] = y1
        output[offset + 2] = x2
        output[offset + 3] = y2
        output[offset + 4] = score
        output[offset + 5] = classId
    }
}

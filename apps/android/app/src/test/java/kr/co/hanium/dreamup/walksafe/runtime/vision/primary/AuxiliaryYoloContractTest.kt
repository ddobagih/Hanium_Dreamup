package kr.co.hanium.dreamup.walksafe.runtime.vision.primary

import kr.co.hanium.dreamup.walksafe.inference.TwoModelClassMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuxiliaryYoloContractTest {
    private val fit = AuxiliaryYoloFit(640, 480)

    @Test
    fun thinClass17UsesAppPillarLabelAndUndoesBothPaddingSteps() {
        // 640x480 -> 1088x816 -> 768x576, centered with 96 pixels of top padding.
        val row = floatArrayOf(379.48235f, 282.35294f, 388.51764f, 485.64706f, .25f, 17f)
        val column = requireNotNull(fit.decode(row))
        assertEquals(TwoModelClassMap.walkmate26Classes[17], column.className)
        assertEquals(17, column.rawYoloClassId)
        assertEquals(.25f, column.detectionConfidence, 0f)
        assertEquals(.49f, column.bboxNorm.x, .00001f)
        assertEquals(.20f, column.bboxNorm.y, .00001f)
        assertEquals(.02f, column.bboxNorm.width, .00001f)
        assertEquals(.60f, column.bboxNorm.height, .00001f)
        assertNull(fit.decode(row.copyOf().apply { this[4] = .249f }))
        assertNull(fit.decode(row.copyOf().apply { this[4] = .90f; this[5] = 18f }))
    }

    @Test
    fun otherClassesRetainTheirConfidenceAndClassGates() {
        val row = floatArrayOf(290f, 282f, 478f, 486f, .50f, 18f)
        assertEquals(TwoModelClassMap.walkmate26Classes[18], fit.decode(row)?.className)
        assertNull(fit.decode(row.copyOf().apply { this[4] = .499f }))
        for (id in floatArrayOf(11f, 17.5f, 21f)) {
            assertNull(fit.decode(row.copyOf().apply { this[5] = id }))
        }
    }

    @Test
    fun helperDeduplicationRetainsBestBoxAndDefersToSameClassPrimary() {
        val lower = requireNotNull(fit.decode(floatArrayOf(379f, 282f, 389f, 486f, .25f, 17f)))
        val higher = lower.copy(detectionConfidence = .8f)
        assertEquals(.8f, selectAuxiliaryYolo(listOf(lower, higher), emptyList(), 0).single().detectionConfidence, 0f)
        assertTrue(selectAuxiliaryYolo(listOf(higher), listOf(lower), 0).isEmpty())
    }

    @Test
    fun columnDiagnosticsSeparateLowScoresFromOffscreenRejections() {
        val lowScore = floatArrayOf(379f, 282f, 389f, 486f, .249f, 17f)
        val outside = floatArrayOf(128f, 282f, 139f, 486f, .86f, 17f)
        val valid = floatArrayOf(379f, 282f, 389f, 486f, .25f, 17f)
        val unrelated = valid.copyOf().apply { this[4] = .99f; this[5] = 16f }
        val scores = AuxiliaryColumnScores()
        val accepted = listOf(lowScore, outside, valid, unrelated).mapNotNull {
            scores.observe(it)
            fit.decode(it)
        }
        assertEquals(3, scores.count)
        assertEquals(.86f, requireNotNull(scores.best), 0f)
        assertEquals(2, scores.aboveThreshold)
        assertEquals(listOf(17, 16), accepted.map { it.rawYoloClassId })
        assertEquals(.25f, accepted.first().detectionConfidence, 0f)
    }
}

package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SamOverlayWiringTest {
    @Test fun processedSamRowsReachRecognitionRendererWithOrangeProvenance() {
        val root = File("src/main/java/kr/co/hanium/dreamup/walksafe")
        val main = File(root,"MainActivity.kt").readText()
        val render = main.substringAfter("private fun renderRecognitionDisplay()").substringBefore("private class MainPairPreparation")
        assertTrue("Processed grouped SAM rows must reach actual recognition boxes",render.contains("ProcessedSamOverlay.boxes"))
        val overlay = File(root,"DebugBboxOverlayView.kt").readText()
        assertTrue("The actual Canvas branch must select SAM orange", overlay.contains("ProcessedSamOverlay.isSam(box.className) -> samPaint"))
        assertTrue(overlay.contains("color = ProcessedSamOverlay.ORANGE_ARGB"))
    }
}

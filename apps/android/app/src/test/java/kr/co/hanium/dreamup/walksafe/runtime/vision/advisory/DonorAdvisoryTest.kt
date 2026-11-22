package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.ui.GuidanceRecognitionDisplay
import org.junit.Assert.*
import org.junit.Test

class DonorAdvisoryTest {
    private val bollard = AdvisoryBox(42f, 30f, 48f, 76f, .85f, 16)

    @Test fun tallBollardRetainedWithoutRepeatingSameClassPrimaryOrHelper() {
        assertEquals(listOf(bollard), DonorAdvisory.extras(emptyList(), listOf(bollard, bollard), 100, 100))
        assertTrue(DonorAdvisory.extras(listOf(bollard), listOf(bollard), 100, 100).isEmpty())
        assertTrue(DonorAdvisory.extras(emptyList(), listOf(bollard.copy(bottom = 46f), bollard.copy(score = .49f),
            bollard.copy(id = 2), bollard.copy(left = Float.NaN)), 100, 100).isEmpty())
    }

    @Test fun reversePaddingAndQuarterTurnAreIndependent() {
        val transform = AdvisoryFit(100, 200)
        assertEquals(35, transform.padX)
        assertEquals(70, transform.padY)
        val x = transform.x + (35 + 20) * transform.gain
        val y = transform.y + (70 + 40) * transform.gain
        val box = transform.decode(floatArrayOf(x, y, x + 40 * transform.gain, y + 80 * transform.gain, .8f, 16f))!!
        val sensor = box.sensorRect(100, 200, 1)
        assertEquals(.2f, sensor.x, .00001f)
        assertEquals(.4f, sensor.y, .00001f)
        assertEquals(.4f, sensor.width, .00001f)
        assertEquals(.4f, sensor.height, .00001f)
        assertNull(transform.decode(floatArrayOf(x, y, x - 1, y + 1, .9f, 16f)))
        assertNull(transform.decode(floatArrayOf(x, y, x + 1, y + 1, .9f, 16.5f)))
    }

    @Test fun advisoryDisplayPreservesPrimaryWaitingEmptyAndBoxes() {
        val frame = GuidanceRecognitionDisplay.Frame(1000, 0, emptyList(), "primary")
        val rect = RectNorm(10f, 20f, 30f, 40f)
        val item = DonorAdvisory.displayItem(bollard, rect, 1000)
        assertNull(item.distanceM)
        assertEquals(rect, item.rect)
        assertTrue(item.label(1050).contains("거리 미확인"))
        val combined = frame.withAdvisory(listOf(item))
        assertEquals(0, combined.count)
        assertEquals(listOf(item), combined.visibleItems(1050))
        assertNull(frame.copy(count = null).withAdvisory(listOf(item)).count)
        val primary = GuidanceRecognitionDisplay.item("person", .8f, rect, 1000)
        val full = frame.copy(count = 5, items = List(5) { primary })
        assertEquals(full.items, full.withAdvisory(listOf(item)).items)
    }

    @Test fun captureRejectsForeignOwnerFutureFrameAndRotation() {
        val owner = AdvisoryOwner(2, kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch("walk", 3), 4L, 5L, 6L, 1)
        val capture = AdvisoryCapture(owner, 7L, 1000L, 640, 480)
        assertTrue(capture.canDisplay(owner, 8, 1500))
        assertFalse(capture.canDisplay(owner, 6, 1500))
        assertFalse(capture.canDisplay(owner.copy(frameGeneration = 9), 8, 1500))
        assertFalse(capture.canDisplay(owner.copy(epoch = owner.epoch.copy(recoveryGeneration = 4)), 8, 1500))
        assertFalse(capture.canDisplay(owner.copy(lease = 9L), 8, 1500))
        assertFalse(capture.canDisplay(owner.copy(geometry = 9), 8, 1500))
        assertFalse(capture.canDisplay(owner.copy(panel = 9), 8, 1500))
        assertFalse(capture.canDisplay(owner.copy(turns = 0), 8, 1500))
        assertFalse(capture.canDisplay(owner, 8, 2501))
    }

    @Test fun holdoffHotGateAndAdmissionDeadlineAreCaptureBound() {
        assertTrue(DonorAdvisory.due(2000, 0, false, false))
        assertFalse(DonorAdvisory.due(2000, 0, true, false))
        assertTrue(DonorAdvisory.due(5000, 0, true, false))
        assertFalse(DonorAdvisory.due(5000, 0, false, true))
        assertFalse(DonorAdvisory.fresh(9, 10))
        assertTrue(DonorAdvisory.fresh(1510, 10))
        assertFalse(DonorAdvisory.fresh(1511, 10))
    }
}

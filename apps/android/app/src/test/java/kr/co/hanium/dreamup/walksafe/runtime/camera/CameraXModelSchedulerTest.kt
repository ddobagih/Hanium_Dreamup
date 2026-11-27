package kr.co.hanium.dreamup.walksafe.runtime.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kr.co.hanium.dreamup.walksafe.runtime.camera.CameraXModelScheduler.Model

class CameraXModelSchedulerTest {
    @Test fun checkedAuxiliaryIntervalDoesNotTakePrimaryTurns() {
        val scheduler = CameraXModelScheduler()
        assertEquals(Model.PRIMARY, scheduler.select(true, true, 0, 500))
        assertEquals(Model.SAM, scheduler.select(true, true, 30, 500))
        assertNull(scheduler.select(false, true, 60, 500))
        assertEquals(Model.PRIMARY, scheduler.select(true, true, 529, 500))
        assertEquals(Model.SAM, scheduler.select(true, true, 530, 500))
        assertEquals(Model.PRIMARY, scheduler.select(true, false, 600, 500))
    }

    @Test fun unavailableLaneNeverConsumesAnAnalyzerFrameAndNewSourceStartsWithPrimary() {
        val previous = CameraXModelScheduler()
        assertNull(previous.select(false, false, 0, 800))
        assertEquals(Model.SAM, previous.select(false, true, 1, 800))
        assertNull(previous.select(false, true, 800, 800))
        assertEquals(Model.SAM, previous.select(false, true, 801, 800))
        assertEquals(Model.PRIMARY, CameraXModelScheduler().select(true, true, 802, 800))
    }
}

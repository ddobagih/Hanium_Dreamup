package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import org.junit.Assert.*
import org.junit.Test

class ScreenCenterWarningGateTest {
    @Test fun inclusiveCenterBandBoundariesUseBboxCentreNotEdges() {
        val gate = ScreenCenterWarningGate()
        gate.capture(1, floatArrayOf(0f,0f,100f,0f,0f,200f),100,200,4,1000)
        for ((x, allowed) in listOf(.2999f to false,.30f to true,.70f to true,.7001f to false)) {
            assertEquals("x=$x",allowed,gate.allows(1,RectNorm(x-.1f,.2f,.2f,.3f),100,200,4,1000))
        }
        assertTrue(gate.allows(1,RectNorm(-.2f,.2f,1f,.3f),100,200,4,1000))
    }
    @Test fun portraitRotationCropAndMirrorUseCapturedViewBasis() {
        val gate = ScreenCenterWarningGate()
        // Portrait screen x=1.5-2*sensorY, including centre crop and mirror.
        gate.capture(1,floatArrayOf(150f,0f,150f,200f,-50f,0f),100,200,4,1000)
        assertTrue(gate.allows(1,RectNorm(.05f,.45f,.1f,.1f),100,200,4,1000))
        assertFalse(gate.allows(1,RectNorm(.45f,.15f,.1f,.1f),100,200,4,1000))
    }
    @Test fun missingExpiredResizedAndRetiredGeometryFailClosed() {
        val gate = ScreenCenterWarningGate(); val box=RectNorm(.4f,.4f,.2f,.2f)
        gate.capture(1,floatArrayOf(0f,0f,100f,0f,0f,200f),100,200,4,1000)
        assertFalse(gate.allows(2,box,100,200,4,1000))
        assertFalse(gate.allows(1,box,101,200,4,1000))
        assertFalse(gate.allows(1,box,100,200,5,1000))
        assertFalse(gate.allows(1,box,100,200,4,3501))
        assertFalse(gate.allows(1,box,100,200,4,999))
    }

    @Test fun degenerateBasisCannotQualifyAndDuplicateCannotRenewCapture() {
        val gate = ScreenCenterWarningGate()
        val box = RectNorm(.4f, .4f, .2f, .2f)
        gate.capture(1, floatArrayOf(50f, 0f, 50f, 50f, 50f, 100f), 100, 200, 4, 1000)
        assertFalse(gate.allows(1, box, 100, 200, 4, 1000))
        assertNull(gate.mappedRect(1, box, 100, 200, 4, 1000))
        val valid = floatArrayOf(0f, 0f, 100f, 0f, 0f, 200f)
        gate.capture(1, valid, 100, 200, 4, 1000)
        gate.capture(1, valid, 100, 200, 4, 2000)
        assertTrue(gate.allows(1, box, 100, 200, 4, 3500))
        assertFalse(gate.allows(1, box, 100, 200, 4, 3501))
    }
}

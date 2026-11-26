package kr.co.hanium.dreamup.walksafe.report

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StationaryReportPoseWindowTest {
    @Test fun onlyContinuousHeldCameraPositionsAllowCapture() {
        val window = StationaryReportPoseWindow()
        assertFalse(window.observe(1_000_000_000L, 0f, 0f, 0f))
        assertFalse(window.observe(1_200_000_000L, 0.01f, 0f, 0f))
        assertFalse(window.observe(1_400_000_000L, 0.02f, 0f, 0f))
        assertTrue(window.observe(1_600_000_000L, 0.02f, 0f, 0f))
        assertFalse(window.observe(1_600_000_000L, 0.02f, 0f, 0f))
        assertFalse(window.observe(2_000_000_000L, 0.02f, 0f, 0f))
    }

    @Test fun movementInvalidPoseAndTrackingLossRestartTheHold() {
        val window = StationaryReportPoseWindow()
        fun at(ms: Long, x: Float) = window.observe(ms * 1_000_000L, x, 0f, 0f)
        assertFalse(at(1_000, 0f))
        assertFalse(at(1_200, 0.04f))
        assertFalse(at(1_400, 0.08f))
        assertFalse(at(1_600, 0.12f)) // cumulative movement matters even when each frame is close
        assertFalse(at(1_800, Float.NaN))
        assertFalse(at(2_000, 0.12f))
        assertFalse(at(2_200, 0.12f))
        window.reset()
        assertFalse(at(2_400, 0.12f))
        assertFalse(at(2_600, 0.12f))
        assertFalse(at(2_800, 0.12f))
        assertTrue(at(3_000, 0.12f))
    }
}

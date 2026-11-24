package kr.co.hanium.dreamup.walksafe

import kr.co.hanium.dreamup.walksafe.inference.AdaptiveInferencePacingPolicy
import kr.co.hanium.dreamup.walksafe.inference.AuxiliaryInferenceAdmission
import kr.co.hanium.dreamup.walksafe.inference.auxiliaryInferenceAdmission
import kr.co.hanium.dreamup.walksafe.inference.InferenceLoadObservation
import org.junit.Assert.*
import org.junit.Test

class CameraAuxiliaryPacingTest {
    @Test fun aSlowOrStaleResultReducesNewWorkAndReleasesItsFlight() {
        val control = CameraAuxiliaryPacing()
        control.begin(1)
        assertTrue(control.tryStart(1, 10, 100))
        assertFalse(control.tryStart(1, 11, 101))
        assertTrue(control.complete(1, 10, 1300, inferenceMs = 900))
        assertFalse(control.snapshot().inFlight)
        assertEquals(1L, control.snapshot().staleSamples)
        assertFalse(control.isDue(1, 1300))
        assertTrue(control.isDue(1, control.snapshot().nextEligibleAtElapsedRealtimeMs))
    }

    @Test fun rejectionCancelsOnlyTheFrameWhoseSubmissionFailed() {
        val control = CameraAuxiliaryPacing()
        control.begin(1)
        assertTrue(control.tryStart(1, 10, 100))
        assertFalse(control.cancel(1, 9))
        assertTrue(control.snapshot().inFlight)
        assertTrue(control.cancel(1, 10))
        assertFalse(control.snapshot().inFlight)
        assertTrue(control.tryStart(1, 11, 1000))
        assertFalse(control.cancel(1, 10))
        assertTrue(control.snapshot().inFlight)
    }

    @Test fun pauseWithNativeWorkStillRunningCannotWedgeTheNextSession() {
        val control = CameraAuxiliaryPacing()
        control.begin(1)
        assertTrue(control.tryStart(1, 10, 100))
        control.reset()
        control.begin(2)
        assertTrue(control.tryStart(2, 20, 1000))
        assertFalse(control.complete(1, 10, 1200))
        control.cancelService(1)
        assertTrue(control.snapshot().inFlight)
        assertTrue(control.complete(2, 20, 1250))
    }

    @Test fun failedServiceAndDuplicateTerminalCallbacksCannotRetainATicket() {
        val control = CameraAuxiliaryPacing()
        control.begin(1)
        assertTrue(control.tryStart(1, 10, 100))
        control.cancelService(1)
        assertFalse(control.snapshot().inFlight)
        assertFalse(control.complete(1, 10, 500))
        control.begin(2)
        assertTrue(control.tryStart(2, 20, 1000))
        assertTrue(control.complete(2, 20, 1100))
        assertFalse(control.complete(2, 20, 1101))
        assertEquals(1L, control.snapshot().completedSamples)
    }

    @Test fun measuredUiPressureAndThermalsAreGivenToAuxiliaryPacing() {
        val control = CameraAuxiliaryPacing()
        control.begin(1)
        assertTrue(control.tryStart(1, 10, 100))
        assertTrue(control.complete(1, 10, 400, thermalThrottled = true,
            load = InferenceLoadObservation(observedAtElapsedRealtimeMs = 400,
                uiDispatchDelayMs = 120, uiDispatchBudgetMs = 17)))
        assertTrue(control.snapshot().thermalHoldActive)
        assertTrue(control.snapshot().observedLoadPressure > 0.0)
        assertFalse(control.isDue(1, 400))
    }

    @Test fun severeHeatBlocksFramesButCooldownCanRecoverEvenWithPersistentLoad() {
        val primary = AdaptiveInferencePacingPolicy()
        val auxiliary = CameraAuxiliaryPacing().apply { begin(1) }
        fun sample(start: Long, duration: Long, thermal: Boolean) {
            val ticket = requireNotNull(primary.tryStart(start))
            val end = start + duration
            assertTrue(primary.complete(ticket, end, thermalThrottled = thermal,
                loadObservation = InferenceLoadObservation(observedAtElapsedRealtimeMs = end,
                    depthProcessingMs = 90, depthBudgetMs = 30)))
        }
        sample(100, 214, thermal = true)
        val hot = auxiliaryInferenceAdmission(primary.snapshot(), noDeviceCheck = true, thermalNow = true)
        assertEquals(AuxiliaryInferenceAdmission.THERMAL_HOLD, hot)
        assertFalse(auxiliary.tryStart(1, 1, 314, hot))

        sample(1_000, 214, thermal = false)
        val congested = primary.snapshot()
        assertTrue(congested.auxiliaryHoldActive)
        assertEquals(AuxiliaryInferenceAdmission.PRIMARY_HOLD, auxiliaryInferenceAdmission(congested, false, false))
        assertEquals(AuxiliaryInferenceAdmission.PRIMARY_HOLD, auxiliaryInferenceAdmission(congested, true, null))
        val recovery = auxiliaryInferenceAdmission(congested, true, false)
        assertEquals(AuxiliaryInferenceAdmission.LOAD_RECOVERY, recovery)
        assertTrue(auxiliary.tryStart(1, 2, 1_214, recovery))
        assertTrue(auxiliary.holdsPrimaryForRecovery())
        assertFalse(auxiliary.complete(1, 1, 1_450))
        assertTrue(auxiliary.holdsPrimaryForRecovery())
        assertTrue(auxiliary.complete(1, 2, 1_500))
        assertFalse(auxiliary.holdsPrimaryForRecovery())
        assertFalse(auxiliary.tryStart(1, 3, 4_213, recovery))
        assertTrue(auxiliary.tryStart(1, 4, 4_214, recovery))

        sample(5_000, 950, thermal = false)
        val stale = auxiliaryInferenceAdmission(primary.snapshot(), true, false)
        assertEquals(AuxiliaryInferenceAdmission.PRIMARY_HOLD, stale)
    }

    @Test fun pendingThermalReadingCannotOpenTheColdProbeAndRejectedProbeReleasesThePrimaryLane() {
        val primary = AdaptiveInferencePacingPolicy()
        val ticket = requireNotNull(primary.tryStart(100))
        primary.complete(ticket, 300, thermalThrottled = false,
            loadObservation = InferenceLoadObservation(observedAtElapsedRealtimeMs = 300,
                depthProcessingMs = 100, depthBudgetMs = 30))
        assertEquals(AuxiliaryInferenceAdmission.THERMAL_HOLD, auxiliaryInferenceAdmission(primary.snapshot(), true, true))
        val recovery = auxiliaryInferenceAdmission(primary.snapshot(), true, false)
        val auxiliary = CameraAuxiliaryPacing().apply { begin(1) }
        assertTrue(auxiliary.tryStart(1, 1, 300, recovery))
        assertTrue(auxiliary.cancel(1, 1))
        assertFalse(auxiliary.holdsPrimaryForRecovery())
        auxiliary.begin(2)
        assertTrue(auxiliary.tryStart(2, 2, 500, recovery))
        assertFalse(auxiliary.cancel(1, 1))
        assertTrue(auxiliary.holdsPrimaryForRecovery())
    }
}

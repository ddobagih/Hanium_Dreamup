package kr.co.hanium.dreamup.walksafe

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Supplemental source call-site audit, not a substitute for behavioral tests. */
class StartupVerificationWiringTest {
    @Test fun explicitReadRecoveryContinuesHistoricalPreparationInsteadOfStallingBehindTheHiddenCta() {
        val body = main.substringAfter("private fun withExplicitDeviceCheckAuthority(action: () -> Unit) {")
            .substringBefore("private fun startPostLoginDeviceCheckFromFeatureEntry()")
        assertTrue(body.contains("maybePrepareHistoricalRuntime()"))
    }
    private val main = File("src/main/java/kr/co/hanium/dreamup/walksafe/MainActivity.kt").readText()
    @Test fun actualPresenterReceivesStartupPendingFromTheController() {
        assertTrue(main.contains("startupVerificationPending = postLoginDeviceCheckController.startupVerificationPending"))
    }
    @Test fun startupDeadlineCanBeScheduledBeforeReadinessViewsArePublished() {
        val scheduler = main.substringAfter("scheduler = object : PostLoginDeviceCheckScheduler {")
            .substringBefore("elapsedRealtimeMs = SystemClock::elapsedRealtime")
        assertFalse(scheduler.contains("readinessBinding()"))
    }
    @Test fun actualHistoricalPreparationReportsTerminalFailuresAndRejectsLateRestore() {
        val body = main.substringAfter("private fun maybePrepareHistoricalRuntime() {").substringBefore("private class DeviceCompositeAttempt")
        assertTrue(body.contains("postLoginDeviceCheckController.mayRestoreStartupResult(binding)"))
        assertTrue(body.contains("postLoginDeviceCheckController.failStartupVerification(binding)"))
        assertTrue(body.contains("postLoginDeviceCheckController.restoreBoundResultIfPossible()"))
        assertTrue(body.contains("refreshStartupCapabilityUi()"))
    }
}

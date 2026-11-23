package kr.co.hanium.dreamup.walksafe.session.runtime

import java.lang.reflect.Proxy
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.*
import org.junit.Test

class OptionalCameraNavigationTest {
    @Test fun unreleasedOptionalCameraNeverReopensOrStopsConfirmedNavigation() {
        val epoch = WalkRuntimeEpoch("route", 1L)
        val calls = mutableListOf<String>()
        val admission = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WalkRuntimeCameraAdmission::class.java)) { _, method, _ ->
            when(method.name) {
                "runtimeActive", "isRuntimeEpochCurrent", "cameraEnabled", "cameraReleaseBlocked", "arSessionMissing", "fallbackRequested" -> true
                else -> false
            }
        } as WalkRuntimeCameraAdmission
        val effects = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WalkRuntimeCameraEffects::class.java)) { _, method, _ ->
            calls += method.name; null
        } as WalkRuntimeCameraEffects
        WalkRuntimeCameraAdmissionController(admission, effects).startWalkSessionRuntimeAfterCameraRelease(epoch)
        assertFalse(calls.contains("safetyStop"))
        assertFalse(calls.contains("bindFallback"))
        assertFalse(calls.contains("ensurePermissionsThenStart"))
        assertTrue(calls.contains("startNavigation"))
        assertTrue(calls.contains("startHandsFreeVoice"))
        assertTrue(calls.contains("completeResumeActivation"))
    }
}

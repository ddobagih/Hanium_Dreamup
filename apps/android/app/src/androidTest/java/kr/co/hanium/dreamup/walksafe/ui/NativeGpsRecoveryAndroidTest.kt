package kr.co.hanium.dreamup.walksafe.ui

import android.location.Location
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import kr.co.hanium.dreamup.walksafe.device.RuntimeCalibrationTestHostActivity
import kr.co.hanium.dreamup.walksafe.navigation.DestinationGuidancePresentationPolicy
import kr.co.hanium.dreamup.walksafe.navigation.GuidanceFeatureDisplayInput
import kr.co.hanium.dreamup.walksafe.navigation.location.FusedLocationUpdateEvent
import kr.co.hanium.dreamup.walksafe.navigation.location.FusedLocationUpdateSource
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeGpsRecoveryAndroidTest {
    @Test fun locationRecheckShowsItsNoticeAndLeavesEndAvailableWithoutManualRetry() {
        ActivityScenario.launch(RuntimeCalibrationTestHostActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                val noop = {}
                var ended = false
                val style = WalkSafeViewStyle(host)
                val destination = DestinationGuidancePanel(host, style, DestinationGuidancePanel.Actions(
                    noop, noop, noop, noop, { ended = true }, noop, noop, noop, noop, noop, noop))
                val screen = NativeScreenPresenter(style)
                screen.bindPanels(NativeScreenPresenter.Panels(
                    AccountAccessPanel(host, style, AccountAccessPanel.Actions(noop, noop, {}, noop, noop, noop, noop, noop, noop, noop)),
                    OnboardingReadinessPanel(host, style, OnboardingReadinessPanel.Props(1, "", "", emptyMap(), "", ""),
                        OnboardingReadinessPanel.Actions(
                            OnboardingReadinessPanel.RegistrationActions(noop, noop, {}, noop, {}, noop, noop),
                            OnboardingReadinessPanel.EducationActions({}, noop, noop, {}, noop, noop, noop),
                            OnboardingReadinessPanel.ReadinessActions(noop, noop, noop, noop, noop, noop, noop, noop, {}, noop, noop, noop, noop))),
                    SettingsPrivacyPanel(host, style, SettingsPrivacyPanel.Actions(
                        noop, noop, noop, noop, noop, noop, noop, noop, noop, noop, noop, noop, noop), SettingsPrivacyPanel.Props("")),
                    destination,
                    HomePanel(host, style, HomePanel.Props(false, ""), HomePanel.Actions(noop, noop, noop, noop)),
                ))
                (destination.nativeGuidanceControls.parent as? ViewGroup)?.removeView(destination.nativeGuidanceControls)
                host.setContentView(destination.nativeGuidanceControls)
                fun render(rechecking: Boolean) {
                    val route = GuidanceFeatureDisplayInput(false, false, "위치 미확인", automaticallyRecheckingLocation = rechecking)
                    val presentation = DestinationGuidancePresentationPolicy.present(route,
                        GuidanceFeatureDisplayInput(false, false, "카메라 미사용"), retryAvailable = true)
                    screen.renderGuidanceActions(presentation, true)
                    screen.applyVoiceFirstPresentation(true, "GUIDANCE", null, presentation.locationRecoveryNotice)
                }
                render(rechecking = true)
                assertFalse(destination.nativeGuidanceRetryButton.isShown)
                assertTrue(destination.nativeGuidanceStatusText.isShown)
                assertTrue(destination.nativeGuidanceStatusText.text.startsWith("위치 확인 중"))
                assertTrue(destination.nativeGuidanceCancelButton.isShown)
                destination.nativeGuidanceCancelButton.performClick()
                assertTrue(ended)
                render(rechecking = false)
                assertTrue(destination.nativeGuidanceRetryButton.isShown)
                assertFalse(destination.nativeGuidanceStatusText.isShown)
            }
        }
    }

    @Test fun stalledMainReceivesOnlyTheNewestFixWithItsOriginalMeasurementTime() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val registration = AtomicReference<Pair<Executor, LocationCallback>>()
        val delivered = mutableListOf<FusedLocationUpdateEvent.LocationReceived>()
        val mainQueue = ArrayDeque<Runnable>()
        val client = Proxy.newProxyInstance(FusedLocationProviderClient::class.java.classLoader,
            arrayOf(FusedLocationProviderClient::class.java)) { _, method, args ->
            check(method.name == "requestLocationUpdates")
            registration.set((args[1] as Executor) to (args[2] as LocationCallback))
            Tasks.forResult<Void>(null)
        } as FusedLocationProviderClient
        val source = FusedLocationUpdateSource(client, SystemClock::elapsedRealtime,
            callbackIsCurrent = { Looper.myLooper() == Looper.getMainLooper() },
            onEvent = { _, event ->
                assertEquals(Looper.getMainLooper(), Looper.myLooper())
                delivered += event as FusedLocationUpdateEvent.LocationReceived
            })
        instrumentation.runOnMainSync {
            source.requestUpdates(LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000).build(),
                Executor { mainQueue.addLast(it) })
        }
        val (delivery, callback) = registration.get()
        val newestAt = SystemClock.elapsedRealtimeNanos() - 250_000_000L
        val fixes = List(50) { index ->
            Location("qa").apply { elapsedRealtimeNanos = newestAt - index * 1_000_000L }
        }
        // Latest measured fix arrives first; queued older fixes must not overwrite it.
        fixes.forEach { fix -> delivery.execute { callback.onLocationResult(LocationResult.create(listOf(fix))) } }
        assertTrue(delivered.isEmpty())
        assertEquals(1, mainQueue.size)
        instrumentation.runOnMainSync { mainQueue.removeFirst().run() }
        val event = delivered.single()
        assertSame(fixes.first(), event.location)
        assertEquals(newestAt, event.location.elapsedRealtimeNanos)
        assertTrue(event.receivedAtMs - newestAt / 1_000_000L >= 250L)
    }
}

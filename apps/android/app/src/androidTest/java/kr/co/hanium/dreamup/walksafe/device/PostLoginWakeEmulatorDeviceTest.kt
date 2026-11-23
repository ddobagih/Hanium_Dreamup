package kr.co.hanium.dreamup.walksafe.device

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.device.postlogin.*
import kr.co.hanium.dreamup.walksafe.voice.VoskWakePhraseProbeResult
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Replays a wake match through the real attempt lifecycle, without MainActivity or durable PASS. */
@RunWith(AndroidJUnit4::class)
class PostLoginWakeEmulatorDeviceTest {
    @Test(timeout = 10_000L)
    fun simulatedWakeOnlyAffectsTheLiveAttemptAndDoesNotQualifyTheDevice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("simulateCheckedWakeRecognition") == "true")
        assumeTrue(BuildConfig.DEBUG && BuildConfig.WALKSAFE_POST_LOGIN_DEVICE_CHECK_REQUIRED &&
            !BuildConfig.WALKSAFE_DEBUG_GUIDANCE_START_BYPASS &&
            instrumentation.targetContext.packageName == "kr.co.hanium.dreamup.walksafe.devicecheckreview" &&
            Build.HARDWARE in setOf("ranchu", "goldfish"))

        val handler = Handler(Looper.getMainLooper())
        val dispatcher = object : PostLoginProbeDispatcher {
            override fun post(action: Runnable) { handler.post(action) }
            override fun schedule(delayMs: Long, action: Runnable): DeviceCheckScheduledTask {
                check(handler.postDelayed(action, delayMs))
                return DeviceCheckScheduledTask { handler.removeCallbacks(action) }
            }
        }
        for (retireBeforeResult in listOf(true, false)) {
            val binding = PostLoginDeviceCheckBinding("emulator-voice-component", 1, 1)
            var current: PostLoginDeviceCheckBinding? = binding
            var continued: PostLoginDeviceCheckBinding? = null
            lateinit var simulateMatch: () -> Unit
            val probes = AndroidPostLoginDeviceProbes(
                location = unexpectedPort(), camera = unexpectedPort(),
                wakeFactory = PostLoginWakeProbeFactory { _, _, result ->
                    object : PostLoginWakeProbe {
                        override fun start(): Boolean {
                            simulateMatch = { result(VoskWakePhraseProbeResult.available()) }
                            return true
                        }
                        override fun cancel() = Unit
                    }
                },
                hapticFactory = { error("Not simulating haptic") }, detector = { error("Not simulating camera") },
                detectorExecutor = Executor { error("Not running a detector") }, dispatcher = dispatcher,
                cameraReleaseDispatcher = dispatcher, elapsedRealtimeMs = SystemClock::elapsedRealtime,
                environment = { error("Not simulating environment") }, currentBinding = { current },
                isCurrent = { it == current }, uiAlive = { true }, sharedReleaseBlocked = { false },
                markSharedReleaseBlocked = { error("No camera was acquired") },
                modelDirectory = { instrumentation.targetContext.cacheDir }, modelPreparationFailed = { false },
                stopVoiceService = {}, support = unexpectedPort(),
                observer = port { name, args ->
                    if (name == "continueCheck") continued = args.single() as PostLoginDeviceCheckBinding
                    null
                },
            )
            val original = probes.signals
            instrumentation.runOnMainSync { probes.beginWakeFromUserAction(binding) }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                assertTrue(probes.wakeActive)
                if (retireBeforeResult) current = null
                simulateMatch()
                val expected = if (retireBeforeResult) original else original.copy(wakePhrase = PostLoginDeviceCheckSignal.READY)
                assertEquals(expected, probes.signals)
                assertEquals(if (retireBeforeResult) null else binding, continued)
                assertFalse(probes.wakeActive)
            }
        }
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "DEVICE_CHECK_WAKE recognition=SIMULATED authorization=emulator_only retired_ignored=true other_signals_unchanged=true durable_pass=false\n")
        })
    }

    private inline fun <reified T> unexpectedPort(): T = port { name, _ -> error("Unexpected probe: $name") }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> port(noinline call: (String, Array<out Any>) -> Any?): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java),
    ) { _, method, args -> call(method.name, args ?: emptyArray()) } as T
}

package kr.co.hanium.dreamup.walksafe.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kr.co.hanium.dreamup.walksafe.device.RuntimeCalibrationTestHostActivity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in real arm64 JNI and microphone in a quiet room, without Gateway or retained audio. */
class ServerCommandRecorderDeviceTest {
    @Test fun cancelledCaptureReleasesMicrophoneAndSilentRetryIsNotUploadable() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("silentCommandMicrophone") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        val result = AtomicReference<String?>()
        val finished = CountDownLatch(1)
        fun finish(value: String) {
            if (result.compareAndSet(null, value)) finished.countDown()
        }
        fun recorder() = ServerCommandRecorder(context, { finish("limit") },
            { finish(it.name) }, { finish("speech") })

        ActivityScenario.launch<RuntimeCalibrationTestHostActivity>(
            Intent(context, RuntimeCalibrationTestHostActivity::class.java),
        ).use { scenario ->
            var active: ServerCommandRecorder? = null
            try {
                scenario.onActivity {
                    val first = recorder().also { active = it }
                    assertTrue(first.start())
                    first.cancel()
                    assertNull(first.stop())
                }
                val retryBy = SystemClock.elapsedRealtime() + 3_000L
                var started = false
                while (!started && SystemClock.elapsedRealtime() < retryBy) {
                    scenario.onActivity { started = recorder().also { active = it }.start() }
                    if (!started) SystemClock.sleep(50L)
                }
                assertTrue("Cancelled capture did not release its microphone", started)
                assertTrue("No terminal result from Silero", finished.await(12, TimeUnit.SECONDS))
                assertEquals(VoiceInputFailure.NO_SPEECH.name, result.get())
                scenario.onActivity {
                    assertFalse(checkNotNull(active).isRecording)
                    assertNull(active?.stop())
                }
            } finally {
                scenario.onActivity { active?.cancel() }
            }
        }
    }
}

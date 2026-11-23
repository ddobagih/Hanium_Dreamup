package kr.co.hanium.dreamup.walksafe

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.WindowManager
import java.io.Closeable
import kr.co.hanium.dreamup.walksafe.device.RuntimeCalibrationTestHostActivity

/** Supplies a real top-app UID for Android 15+ audio focus, without Main/account/walk state. */
internal class ForegroundAudioTestHost private constructor(
    private val instrumentation: Instrumentation,
    private val activity: Activity,
) : Closeable {
    override fun close() {
        instrumentation.runOnMainSync { activity.finish() }
        instrumentation.waitForIdleSync()
    }

    companion object {
        fun open(instrumentation: Instrumentation): ForegroundAudioTestHost {
            val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext,
                RuntimeCalibrationTestHostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val host = ForegroundAudioTestHost(instrumentation, activity)
            try {
                instrumentation.runOnMainSync {
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                do {
                    var focused = false
                    instrumentation.runOnMainSync { focused = activity.hasWindowFocus() && !activity.isFinishing }
                    if (focused) return host
                    SystemClock.sleep(25L)
                } while (SystemClock.elapsedRealtime() < deadline)
                error("The actual audio-focus host never became the foreground window")
            } catch (failure: Throwable) {
                host.close()
                throw failure
            }
        }
    }
}

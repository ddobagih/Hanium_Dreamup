package kr.co.hanium.dreamup.walksafe.runtime.camera

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.Preview
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ar.core.ArCoreApk
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kr.co.hanium.dreamup.walksafe.MainActivity
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Android entry and CameraX pixels; no login, walking guard override or depth claim. */
@RunWith(AndroidJUnit4::class)
class EmulatorCameraFallbackAndroidTest {
    @Test(timeout = 100_000L)
    fun nativeEntryAndCameraXCaptureReleaseAndReopen() = exerciseCameraReopen(delayFirstStop = false)

    @Test(timeout = 100_000L)
    fun timedOutStopCanReopenAfterTheOriginalCameraAndAnalyzerHaveBothReleased() =
        exerciseCameraReopen(delayFirstStop = true)

    private fun exerciseCameraReopen(delayFirstStop: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val worker = Executors.newSingleThreadExecutor()
        val delayNextAnalysis = AtomicBoolean(delayFirstStop)
        val longestQueueWaitMs = AtomicLong()
        val analysisLane = Executor { action ->
            worker.execute {
                if (delayNextAnalysis.compareAndSet(true, false)) SystemClock.sleep(250L)
                action.run()
            }
        }
        val handler = Handler(Looper.getMainLooper())
        val mainExecutor = context.mainExecutor
        val failure = AtomicReference<Throwable>()
        val frameCount = AtomicInteger()
        val waiting = AtomicReference(CountDownLatch(3))
        val epoch = WalkRuntimeEpoch("emulator-camera-component", 0L)
        lateinit var controller: CameraFallbackController
        var constructed = false
        val closeCamera = MainActivity::class.java.declaredMethods.single { it.name == "awaitCameraXClosed" }
            .apply { isAccessible = true }
        val provider = Preview.SurfaceProvider { request ->
            val texture = SurfaceTexture(false)
            texture.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            val surface = Surface(texture)
            request.provideSurface(surface, mainExecutor) { surface.release(); texture.release() }
        }
        fun stopAndAwait(delayAnalyzer: Boolean = false) {
            val closed = CountDownLatch(1)
            val result = AtomicReference<Boolean>()
            val resumeLane = CountDownLatch(1)
            if (delayAnalyzer) {
                val entered = CountDownLatch(1)
                worker.execute { entered.countDown(); resumeLane.await(15, TimeUnit.SECONDS) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            }
            try {
                instrumentation.runOnMainSync {
                    controller.stop(epoch, updateUi = false,
                        onReleased = { result.set(true); closed.countDown() },
                        onReleaseFailed = { result.set(false); closed.countDown() })
                }
                assertTrue("Actual CameraX close callback timed out", closed.await(15, TimeUnit.SECONDS))
                assertEquals("Only an on-time analyzer drain completes the original stop", !delayAnalyzer, result.get())
                if (delayAnalyzer) assertTrue(controller.state.releaseBlocked)
            } finally {
                resumeLane.countDown()
            }
            if (delayAnalyzer) worker.submit {}.get(10, TimeUnit.SECONDS)
            instrumentation.runOnMainSync {
                assertFalse(controller.state.running)
                assertFalse(controller.state.hasCamera)
                assertFalse(controller.state.cleanupPending)
                assertFalse("A closed camera and drained analyzer must allow a fresh start", controller.state.releaseBlocked)
            }
        }
        try {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                assertFalse(activity.isFinishing)
                assertTrue("The actual entry view must be attached", activity.window.decorView.isAttachedToWindow)
                controller = CameraFallbackController.android(
                    context = { activity }, surfaceProvider = { provider }, detectorExecutor = analysisLane,
                    mainExecutor = mainExecutor, releaseHandler = handler,
                    awaitClosed = { camera, done -> closeCamera.invoke(activity, camera, done); Unit },
                    ownerIsCurrent = { it == epoch }, sourceMayBind = { true },
                    onEvent = { event ->
                        if (event is CameraFallbackEvent.BindFailed || event is CameraFallbackEvent.ReleaseFailed) {
                            failure.compareAndSet(null, AssertionError("Actual CameraX event: $event"))
                            repeat(3) { waiting.get().countDown() }
                        }
                    },
                    onFrame = { capture, lease ->
                        try {
                            if (controller.isCurrent(lease, requireRunning = true)) {
                                val queuedAt = requireNotNull(capture.analyzerQueuedAtElapsedMs)
                                val waitMs = SystemClock.elapsedRealtime() - queuedAt
                                assertTrue(waitMs >= 0L)
                                longestQueueWaitMs.accumulateAndGet(waitMs, ::maxOf)
                                val copied = requireNotNull(capture.copyOwnedInputAndClose())
                                assertTrue(copied.cameraFrame.width > 0 && copied.cameraFrame.height > 0)
                                assertTrue(copied.imageTimestampNs > 0L)
                                assertEquals(copied.cameraFrame.width * copied.cameraFrame.height,
                                    copied.cameraFrame.toArgb().pixels.size)
                                frameCount.incrementAndGet()
                                waiting.get().countDown()
                            }
                        } catch (error: Throwable) {
                            failure.compareAndSet(null, error)
                            repeat(3) { waiting.get().countDown() }
                        }
                    }, callbackOwnerLive = { !activity.isDestroyed },
                )
                constructed = true
                controller.moveTo(Lifecycle.State.RESUMED)
            }
            instrumentation.uiAutomation.takeScreenshot().let { bitmap ->
                try {
                    File(context.cacheDir, "emulator-main-entry.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { bitmap.recycle() }
            }
            repeat(2) { attempt ->
                waiting.set(CountDownLatch(3))
                val before = frameCount.get()
                instrumentation.runOnMainSync {
                    // stop() deliberately demotes the owned CameraX lifecycle to CREATED.
                    // Reentry supplies the same RESUMED transition as the real Activity caller.
                    controller.moveTo(Lifecycle.State.RESUMED)
                    controller.request(CameraFallbackStartReason.ARCORE_DEPTH_UNSUPPORTED,
                        ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE)
                    controller.start(epoch) { Surface.ROTATION_0 }
                }
                assertTrue("No actual CameraX frames on attempt ${attempt + 1}",
                    waiting.get().await(30, TimeUnit.SECONDS))
                failure.get()?.let { throw it }
                assertTrue(frameCount.get() - before >= 3)
                if (delayFirstStop && attempt == 0) {
                    assertTrue("The first queued camera image must include its lane wait", longestQueueWaitMs.get() >= 250L)
                }
                stopAndAwait(delayAnalyzer = delayFirstStop && attempt == 0)
            }
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString("stream", "EMULATOR_CAMERA native_entry=true actual_camerax=true opens=2 closes=2 copied_frames=${frameCount.get()} delayed_first_stop=$delayFirstStop max_analyzer_queue_ms=${longestQueueWaitMs.get()} depth_input=NONE physical_distance=NOT_TESTED\n")
            })
        } finally {
            try {
                if (constructed) {
                    try { if (controller.state.running || controller.state.hasCamera) stopAndAwait() }
                    finally { instrumentation.runOnMainSync { controller.moveTo(Lifecycle.State.DESTROYED) } }
                }
            } finally {
                worker.shutdown()
                worker.awaitTermination(5, TimeUnit.SECONDS)
                // finish() only requests destruction. This fixture is also invoked from a
                // native-worker test in the same process, so await the actual lifecycle.
                val destroyed = CountDownLatch(1)
                val deadline = SystemClock.elapsedRealtime() + 15_000L
                val checkDestroyed = object : Runnable {
                    override fun run() {
                        if (activity.isDestroyed) destroyed.countDown()
                        else if (SystemClock.elapsedRealtime() < deadline) handler.postDelayed(this, 25L)
                    }
                }
                instrumentation.runOnMainSync {
                    activity.finish()
                    handler.post(checkDestroyed)
                }
                try {
                    assertTrue("Actual entry Activity did not complete destruction", destroyed.await(15, TimeUnit.SECONDS))
                    instrumentation.waitForIdleSync()
                    instrumentation.sendStatus(0, android.os.Bundle().apply {
                        putString("stream", "EMULATOR_CAMERA_ENTRY_DESTROYED actual=true\n")
                    })
                } finally {
                    handler.removeCallbacks(checkDestroyed)
                }
            }
        }
    }
}

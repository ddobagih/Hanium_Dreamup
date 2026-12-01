package kr.co.hanium.dreamup.walksafe.runtime.vision.remote

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.device.DeviceCheckNativeProcess
import kr.co.hanium.dreamup.walksafe.inference.TwoModelRuntimeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class VisionCallbackDeadlineAndroidTest {
    @Test fun successfulOpenWithUnacknowledgedResultKillsChildAtOperationDeadline() {
        assumeTrue(BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 31)
        assumeTrue("Explicit emulator fault-test opt-in required",
            InstrumentationRegistry.getArguments().getString("visionRemoteFaultTests") == "true")
        assumeTrue("Physical devices are excluded", Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("HELLO must come from the app process",
            context.applicationInfo.processName, Application.getProcessName())
        val spec = modelSpec(context)
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val authenticatedPid = AtomicInteger()
        val openResult = CompletableFuture<OpenResult>()
        val releaseReply = CountDownLatch(1)
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != VisionRuntimeProtocol.RESULT) return super.onTransact(code, data, reply, flags)
                require(flags and IBinder.FLAG_ONEWAY == 0 && reply != null)
                require(Binder.getCallingUid() == Process.myUid() && Binder.getCallingPid() == authenticatedPid.get())
                data.enforceInterface(VisionRuntimeProtocol.CALLBACK)
                require(data.readInt() == VisionRuntimeProtocol.VERSION && data.readString() == nonce)
                require(data.readLong() == OWNER_EPOCH)
                val id = data.readLong()
                val success = data.readInt() == 1
                val payload = requireNotNull(data.readString())
                require(data.dataAvail() == 0)
                when (id) {
                    FAULT_ID -> check(success) { payload }
                    OPEN_ID -> {
                        check(openResult.complete(OpenResult(success, payload, now())))
                        releaseReply.await() // Acknowledge only in cleanup, even if the watchdog never fires.
                    }
                    else -> error("Unexpected RESULT id: $id")
                }
                reply.writeNoException()
                return true
            }
        }
        val connected = CompletableFuture<IBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder) { connected.complete(service) }
            override fun onServiceDisconnected(name: ComponentName?) = Unit // Only the Binder death counts.
            override fun onNullBinding(name: ComponentName?) {
                connected.completeExceptionally(IllegalStateException("Vision child returned a null binding"))
            }
        }
        val childDeath = CompletableFuture<Long>()
        val deathRecipient = IBinder.DeathRecipient { childDeath.complete(now()) }
        try {
            assertTrue(context.bindService(Intent(context, VisionRuntimeService::class.java), connection, Context.BIND_AUTO_CREATE))
            val child = awaitUntil(connected, now() + VisionRuntimeProtocol.HANDSHAKE_MS, "Vision child did not bind")
            child.linkToDeath(deathRecipient, 0)
            try {
                val identity = transact(child, nonce, VisionRuntimeProtocol.HELLO, 0,
                    now() + VisionRuntimeProtocol.HANDSHAKE_MS, write = {
                        writeString("callback-deadline-test")
                        writeStrongBinder(callback)
                    }) {
                    assertEquals(VisionRuntimeProtocol.VERSION, readInt())
                    assertEquals(nonce, readString())
                    DeviceCheckNativeProcess(readInt(), readInt(), requireNotNull(readString()), readLong(), requireNotNull(readString()))
                }
                assertEquals(context.packageName + VisionRuntimeProtocol.PROCESS_SUFFIX, identity.processName)
                assertNotNull("HELLO must authenticate the actual vision child", VisionProcessIdentity.captureVerified(context, identity))
                authenticatedPid.set(identity.pid)
                transact(child, nonce, VisionRuntimeProtocol.FAULT, FAULT_ID,
                    now() + VisionRuntimeProtocol.HANDSHAKE_MS, write = { writeString("FAKE_ENGINE") }) {}

                // OPEN has only its operation watchdog; PARK has a second timer that could mask this regression.
                val deadline = now() + OPEN_TIMEOUT_MS
                transact(child, nonce, VisionRuntimeProtocol.OPEN, OPEN_ID, deadline,
                    write = { VisionRuntimeProtocol.writeSpec(this, spec) }) {}
                val result = awaitUntil(openResult, deadline, "Vision child did not send OPEN RESULT")
                assertTrue("OPEN failed: ${result.payload}", result.success)
                assertTrue("OPEN RESULT must arrive before the deadline", result.receivedAt < deadline)
                val runtime = VisionRuntimeCodec.objectJson(VisionRuntimeCodec.objectJson(result.payload).getString("runtimeJson"))
                assertEquals("debug_transport_fake", runtime.getString("nativeRuntimeVersion"))
                assertEquals(identity.pid, runtime.getInt("modelOwnerPid"))

                // Neither a parent RPC timeout nor EXIT can cause death: this test does not use RemoteVisionClient.
                val deathBound = deadline + DEATH_SLACK_MS
                val diedAt = awaitUntil(childDeath, deathBound, "Vision child survived its OPEN deadline with RESULT unacknowledged")
                assertTrue("Vision child died at $diedAt, outside deadline window $deadline..$deathBound",
                    diedAt in deadline..deathBound)
            } finally {
                releaseReply.countDown()
                child.unlinkToDeath(deathRecipient, 0)
            }
        } finally {
            context.unbindService(connection)
        }
    }

    private fun modelSpec(context: Context): VisionModelSpec {
        val model = requireNotNull(TwoModelRuntimeConfig.load(context).unifiedWalksafe)
        return VisionModelSpec(VisionRole.PRIMARY, TwoModelRuntimeConfig.UNIFIED_MODEL_KEY, model.asset,
            requireNotNull(model.artifactSha256), VisionRuntimeCodec.encodeOptions(VisionRuntimeOptions("cpu", 1)),
            intArrayOf(1, model.inputSize, model.inputSize, 3), arrayOf(model.outputTensorShape()))
    }

    private fun <T> transact(child: IBinder, nonce: String, code: Int, id: Long, deadline: Long,
        write: Parcel.() -> Unit, read: Parcel.() -> T): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(VisionRuntimeProtocol.DESCRIPTOR)
            data.writeInt(VisionRuntimeProtocol.VERSION)
            data.writeString(nonce)
            data.writeLong(OWNER_EPOCH)
            data.writeLong(id)
            data.writeLong(deadline)
            data.write()
            assertTrue("Vision child rejected transaction $code", child.transact(code, data, reply, 0))
            reply.readException()
            return reply.read().also { assertEquals(0, reply.dataAvail()) }
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun <T> awaitUntil(future: CompletableFuture<T>, deadline: Long, message: String): T = try {
        future.get((deadline - now()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
    } catch (error: TimeoutException) {
        throw AssertionError(message, error)
    }

    private fun now() = SystemClock.elapsedRealtime()

    private data class OpenResult(val success: Boolean, val payload: String, val receivedAt: Long)

    private companion object {
        const val OWNER_EPOCH = 1L
        const val FAULT_ID = 1L
        const val OPEN_ID = 2L
        const val OPEN_TIMEOUT_MS = 4_000L
        const val DEATH_SLACK_MS = 2_000L
    }
}

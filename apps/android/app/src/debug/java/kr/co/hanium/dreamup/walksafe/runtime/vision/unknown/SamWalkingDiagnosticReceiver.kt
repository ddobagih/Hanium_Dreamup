package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.os.Build
import android.os.Handler
import android.os.Looper
import kr.co.hanium.dreamup.walksafe.BuildConfig
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Debug-only, DUMP-permission protected, fixed app-private destination. No model/guard invocation.
 * Explicit snapshot only; never called by capture, lifecycle, factory or inference hot paths. */
class SamWalkingDiagnosticReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val packageName = context.packageName
        val action = intent.action
        val begin = action == packageName + ".BEGIN_SAM_DISTANCE_TEST"
        val stop = action == packageName + ".END_SAM_DISTANCE_TEST"
        if (begin || stop) {
            val ticket = SamRuntimeDiagnostics.ticket()
            // No caller-selected severity/confidence, result, path, owner or qualification fields.
            val allowed = setOf("ack", "targetClass", "roiX", "roiY", "roiWidth", "roiHeight", "controlledMeters", "durationMs")
            val input = try {
                if (intent.extras?.keySet()?.any { it !in allowed } == true) null else SamDistanceInput(
                    intent.getStringExtra("targetClass") ?: "", intent.getFloatExtra("roiX", Float.NaN),
                    intent.getFloatExtra("roiY", Float.NaN), intent.getFloatExtra("roiWidth", Float.NaN),
                    intent.getFloatExtra("roiHeight", Float.NaN), intent.getFloatExtra("controlledMeters", Float.NaN),
                    intent.getLongExtra("durationMs", -1L))
            } catch (_: RuntimeException) { null }
            val ack = try { intent.getStringExtra("ack") } catch (_: RuntimeException) { null }
            val emulator = isSamDistanceTestEmulator(Build.HARDWARE, Build.PRODUCT, Build.SUPPORTED_ABIS.firstOrNull())
            val pending = goAsync()
            if (!exporter.submit({
                val future = CompletableFuture<SamControlResult>()
                if (!main.post {
                    if (!future.isDone) try {
                        // TEST_ONLY_NOT_MEASURED is mandatory; the existing Main capability runs on UI.
                        future.complete(SamRuntimeDiagnostics.control(ticket, BuildConfig.DEBUG, BuildConfig.NO_DEVICE_CHECK,
                            packageName == "kr.co.hanium.dreamup.walksafe.e7nocheck", emulator, ack, input, stop))
                    } catch (_: Exception) { future.complete(SamRuntimeDiagnostics.note(SamControlResult.FAILED)) }
                }) SamRuntimeDiagnostics.note(SamControlResult.FAILED)
                try { future.get(1500, TimeUnit.MILLISECONDS) } catch (_: Exception) {
                    future.cancel(false); SamRuntimeDiagnostics.note(SamControlResult.FAILED)
                }
            }, { pending.finish() })) { SamRuntimeDiagnostics.note(SamControlResult.BUSY); pending.finish() }
            return
        }
        if (action != packageName + ".DUMP_SAM_WALKING") return
        val directory = context.filesDir
        val pending = goAsync()
        if (!exporter.submit({
            // Snapshot locking/formatting as well as I/O stay off the broadcast/main thread.
            val cut = UnknownWalkingDiagnostics.latestText()
            val runtime = SamRuntimeDiagnostics.export { task -> main.post { task() } }
            val header = "package=$packageName\tpid=${Process.myPid()}\texportElapsedMs=${SystemClock.elapsedRealtime()}\n"
            val temporary = File(directory, "sam-walking-decisions.tsv.pending")
            try {
                temporary.writeText(header + cut + runtime, Charsets.UTF_8)
                check(temporary.renameTo(File(directory, "sam-walking-decisions.tsv")))
            } finally { temporary.delete() }
        }, { pending.finish() })) pending.finish()
    }
    private companion object {
        val main = Handler(Looper.getMainLooper())
        val exporter = SamWalkingDiagnosticExport(Executors.newSingleThreadExecutor { task ->
            Thread(task, "sam-walking-diagnostic-export").apply { isDaemon = true }
        })
    }
}

internal fun isSamDistanceTestEmulator(hardware: String, product: String, primaryAbi: String?): Boolean =
    hardware == "ranchu" && primaryAbi == "x86_64" &&
        (product == "sdk_gphone64_x86_64" || product == "sdk_gphone16k_x86_64")

/** At most one accepted cut (running OR queued). Busy broadcasts finish without queued work.
 * No retained Context/Activity, and a failed write or executor submission reopens the gate. */
internal class SamWalkingDiagnosticExport(private val executor: Executor) {
    private val busy = AtomicBoolean(false)
    fun submit(work: () -> Unit, finish: () -> Unit): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        try {
            executor.execute {
                try { work() } catch (_: Exception) {
                    // No new valid readback on failure; never alter runtime policy for diagnostics.
                } finally {
                    try { finish() } finally { busy.set(false) }
                }
            }
        } catch (_: RuntimeException) {
            busy.set(false)
            return false
        }
        return true
    }
}

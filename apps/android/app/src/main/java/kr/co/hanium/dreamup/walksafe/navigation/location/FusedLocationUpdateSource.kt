package kr.co.hanium.dreamup.walksafe.navigation.location

import android.annotation.SuppressLint
import android.location.Location
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.tasks.Task
import java.util.concurrent.Executor
import kr.co.hanium.dreamup.walksafe.BuildConfig

/** SDK facts only. A registration completion does not create a location observation. */
internal sealed interface FusedLocationUpdateEvent {
    data class LocationReceived(val location: Location, val receivedAtMs: Long) : FusedLocationUpdateEvent

    data class AvailabilityChanged(val availability: LocationAvailability) : FusedLocationUpdateEvent

    data class RegistrationFailed(val failure: Exception) : FusedLocationUpdateEvent
}

/**
 * Preserves one native callback's identity and received Location. Owner, generation and binding
 * admission stay with the caller; neither navigation policy nor measurement quality lives here.
 */
internal class FusedLocationUpdateSource(
    private val client: FusedLocationProviderClient,
    private val receivedAtMs: () -> Long,
    private val callbackIsCurrent: (LocationCallback) -> Boolean,
    private val onEvent: (LocationCallback, FusedLocationUpdateEvent) -> Unit,
) {
    private val pendingLock = Any()
    private var pendingFix: Location? = null
    private var pendingFixSdkAtMs = 0L
    private var pendingUnavailable: LocationAvailability? = null
    private var unavailableAfterFix = false
    private var replacedFixes = 0
    private var drainPosted = false
    @Volatile private var mainExecutor: Executor? = null

    val callback: LocationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val sdkAtMs = receivedAtMs()
            val location = result.lastLocation ?: return
            enqueue {
                val pending = pendingFix
                if (pending != null) replacedFixes++
                if (pending == null || location.elapsedRealtimeNanos >= pending.elapsedRealtimeNanos) {
                    pendingFix = location
                    pendingFixSdkAtMs = sdkAtMs
                    unavailableAfterFix = false
                }
            }
        }

        override fun onLocationAvailability(availability: LocationAvailability) {
            // Recovery still requires a fix; availability=true does not make position evidence fresh.
            if (!availability.isLocationAvailable) enqueue {
                pendingUnavailable = availability
                unavailableAfterFix = true
            }
        }
    }

    private inline fun enqueue(update: () -> Unit) {
        synchronized(pendingLock) {
            update()
            if (drainPosted) return
            drainPosted = true
        }
        val executor = mainExecutor
        if (executor != null) executor.execute(drain) else drain.run()
    }

    private val drain = Runnable {
        val fix: Location?
        val sdkAtMs: Long
        val availability: LocationAvailability?
        val unavailableAfter: Boolean
        val replaced: Int
        synchronized(pendingLock) {
            fix = pendingFix
            sdkAtMs = pendingFixSdkAtMs
            availability = pendingUnavailable
            unavailableAfter = unavailableAfterFix
            replaced = replacedFixes
            pendingFix = null
            pendingUnavailable = null
            unavailableAfterFix = false
            replacedFixes = 0
            drainPosted = false
        }
        if (!callbackIsCurrent(callback)) return@Runnable
        if (availability != null && !unavailableAfter) {
            onEvent(callback, FusedLocationUpdateEvent.AvailabilityChanged(availability))
            if (!callbackIsCurrent(callback)) return@Runnable
        }
        if (fix != null) {
            val receivedAt = receivedAtMs()
            try {
                onEvent(callback, FusedLocationUpdateEvent.LocationReceived(fix, receivedAt))
            } finally {
                if (BuildConfig.DEBUG) {
                    val measuredAtMs = Math.floorDiv(fix.elapsedRealtimeNanos, 1_000_000L)
                    android.util.Log.d("WalkSafePositioning",
                        "gps_delivery sdk_age_ms=${sdkAtMs - measuredAtMs} " +
                            "main_queue_ms=${receivedAt - sdkAtMs} callback_work_ms=${receivedAtMs() - receivedAt} " +
                            "coalesced=$replaced")
                }
            }
        }
        if (availability != null && unavailableAfter && callbackIsCurrent(callback)) {
            onEvent(callback, FusedLocationUpdateEvent.AvailabilityChanged(availability))
        }
    }

    @SuppressLint("MissingPermission")
    fun requestUpdates(
        request: LocationRequest,
        mainExecutor: Executor,
    ): Task<Void> {
        this.mainExecutor = mainExecutor
        // Decode on the SDK dispatch thread. Only one drain containing the newest fix reaches
        // Main, where scope/owner checks and navigation still run on their original thread.
        return client.requestLocationUpdates(request, Executor { it.run() }, callback)
            .addOnFailureListener(mainExecutor) { failure ->
                if (callbackIsCurrent(callback)) {
                    onEvent(callback, FusedLocationUpdateEvent.RegistrationFailed(failure))
                }
            }
    }
}

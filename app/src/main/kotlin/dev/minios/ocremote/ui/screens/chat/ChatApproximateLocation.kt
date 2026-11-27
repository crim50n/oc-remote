package dev.minios.ocremote.ui.screens.chat

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

private const val LOCATION_TIMEOUT_MS = 30_000L

internal fun hasChatLocationPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

@SuppressLint("MissingPermission")
internal suspend fun findChatApproximateCoordinates(context: Context): String? {
    if (!hasChatLocationPermission(context)) return null
    val manager = context.getSystemService(LocationManager::class.java) ?: return null
    if (!LocationManagerCompat.isLocationEnabled(manager)) return null
    val providers = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { provider ->
        locationProviderOrNull(provider) { manager.isProviderEnabled(provider) } == true
    }
    fun cached(): String? = (providers + LocationManager.PASSIVE_PROVIDER).mapNotNull { provider ->
        locationProviderOrNull(provider) { manager.getLastKnownLocation(provider) }
    }.sortedByDescending { it.elapsedRealtimeNanos }.firstNotNullOfOrNull { fix ->
        recentChatCoordinates(fix.latitude, fix.longitude, SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos)
    }
    val result = cached() ?: firstChatCoordinates(providers) { provider ->
        locationProviderOrNull(provider) { currentChatLocation(context, manager, provider) }
            ?.let { recentChatCoordinates(it.latitude, it.longitude, SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) }
    } ?: cached()
    return result.takeIf { hasChatLocationPermission(context) && LocationManagerCompat.isLocationEnabled(manager) }
}

internal fun recentChatCoordinates(latitude: Double, longitude: Double, ageNanos: Long): String? =
    if (ageNanos in 0L..60_000_000_000L) formatChatApproximateCoordinates(latitude, longitude) else null

private inline fun <T> locationProviderOrNull(provider: String, read: () -> T?): T? = try {
    read()
} catch (e: SecurityException) {
    Log.w("ChatLocation", "Permission unavailable for $provider", e)
    null
} catch (e: IllegalArgumentException) {
    Log.w("ChatLocation", "Location provider unavailable: $provider", e)
    null
}

internal suspend fun firstChatCoordinates(providers: List<String>, read: suspend (String) -> String?): String? =
    withTimeoutOrNull(LOCATION_TIMEOUT_MS) {
        coroutineScope {
            val results = Channel<String?>(providers.size)
            val requests = providers.map { launch { results.send(read(it)) } }
            try {
                repeat(requests.size) { results.receive()?.let { return@coroutineScope it } }
                null
            } finally {
                requests.forEach { it.cancel() }
            }
        }
    }

// The permission is checked immediately before lookup, and only coarse-capable providers are requested.
@SuppressLint("MissingPermission")
private suspend fun currentChatLocation(context: Context, manager: LocationManager, provider: String): Location? =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        LocationManagerCompat.getCurrentLocation(manager, provider, signal, ContextCompat.getMainExecutor(context)) {
            continuation.resume(it)
        }
    }

internal fun formatChatApproximateCoordinates(latitude: Double, longitude: Double): String? {
    if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
    // Round even an unexpectedly precise provider result before exposing it to the draft.
    return String.format(Locale.ROOT, "%.2f, %.2f", latitude, longitude)
}

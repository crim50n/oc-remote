package dev.minios.ocremote.ui.screens.chat

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

private const val LOCATION_TIMEOUT_MS = 10_000L

internal fun hasChatLocationPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

internal suspend fun findChatApproximateCoordinates(context: Context): String? {
    if (!hasChatLocationPermission(context)) return null
    val manager = context.getSystemService(LocationManager::class.java) ?: return null
    if (!LocationManagerCompat.isLocationEnabled(manager)) return null
    val providers = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
    }.filter(manager::isProviderEnabled)
    return withTimeoutOrNull(LOCATION_TIMEOUT_MS) {
        for ((index, provider) in providers.withIndex()) {
            val fix = if (index == providers.lastIndex) {
                currentChatLocation(context, manager, provider)
            } else {
                withTimeoutOrNull(LOCATION_TIMEOUT_MS / 2) { currentChatLocation(context, manager, provider) }
            }
            val coordinates = fix?.let { formatChatApproximateCoordinates(it.latitude, it.longitude) }
            if (coordinates != null) return@withTimeoutOrNull coordinates
        }
        null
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

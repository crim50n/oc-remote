package dev.minios.ocremote.ui.screens.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.delay

internal data class ForegroundDictation(
    val controller: ComposerDictation,
    val start: () -> Long?,
)

@Composable
internal fun rememberForegroundDictation(
    sessionKey: String,
    enabled: Boolean,
    onFinal: (String) -> Unit,
    onFailure: (DictationFailure) -> Unit,
    toggleMode: Boolean = false,
): ForegroundDictation {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentEnabled by rememberUpdatedState(enabled)
    val currentSession by rememberUpdatedState(sessionKey)
    val deliver by rememberUpdatedState(onFinal)
    val reportFailure by rememberUpdatedState(onFailure)
    val controller = remember(context, lifecycle, sessionKey) {
        ComposerDictation(
            sessionKey = sessionKey,
            available = {
                val availability = dictationServiceAvailability(context)
                availability.onDevice || availability.default
            },
            createBackend = { AndroidDictationBackend(context) },
            canDeliver = {
                currentEnabled && it == currentSession &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            },
            onFinal = { deliver(it) },
            onException = { Log.e("ComposerDictation", "System speech operation failed", it) },
        )
    }
    // Keep the original owner across session changes. An old OS permission result must never
    // authorize a newer recognition that happens to have the same local generation number.
    var permissionRequest by remember { mutableStateOf<Pair<ComposerDictation, Long>?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionRequest?.let { (owner, _) ->
            if (!granted && owner === controller && currentEnabled) reportFailure(DictationFailure.PERMISSION)
        }
        permissionRequest = null
    }
    DisposableEffect(lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                controller.cancel()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.cancel()
        }
    }
    DisposableEffect(controller, enabled, toggleMode) {
        if (!enabled) {
            controller.cancel()
        }
        // Changing input mode discards the old capture (including permission/preparation and
        // finishing). Never reinterpret an in-flight hold or tap as a new start/stop action.
        onDispose { controller.cancel() }
    }
    val state by controller.state.collectAsState()
    LaunchedEffect(controller, state.generation, state.failure) {
        state.failure?.let { reportFailure(it) }
    }
    LaunchedEffect(controller, state.generation, state.phase) {
        val timeout = when (state.phase) {
            DictationPhase.PREPARING -> 15_000L
            DictationPhase.MODEL_PREPARING -> DictationSupportProbe.MODEL_WAIT_MS + 1_000L
            DictationPhase.LISTENING -> 60_000L
            DictationPhase.FINISHING -> 15_000L
            else -> return@LaunchedEffect
        }
        delay(timeout)
        controller.deadline(state.generation, state.phase)
    }
    return ForegroundDictation(controller) {
        if (permissionRequest != null) return@ForegroundDictation null
        val ticket = controller.requestPermission() ?: return@ForegroundDictation null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            controller.permissionResult(ticket, true)
            ticket
        } else {
            // Opening a system dialog interrupts dictation. Retire its ticket immediately:
            // even an immediate grant requires a NEW hold/tap, never a delayed open microphone.
            controller.cancel()
            permissionRequest = controller to ticket
            try {
                permission.launch(Manifest.permission.RECORD_AUDIO)
            } catch (e: Exception) {
                Log.e("ComposerDictation", "Cannot request microphone permission", e)
                permissionRequest = null
                reportFailure(DictationFailure.PERMISSION)
            }
            null
        }
    }
}

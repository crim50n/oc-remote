package dev.minios.ocremote.ui.screens.server

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.data.voice.VoiceAppScreenshotHub
import dev.minios.ocremote.data.voice.VoiceScreenshotImage
import dev.minios.ocremote.data.voice.VoiceScreenshotPhase
import dev.minios.ocremote.data.voice.VoiceScreenshotRequest
import kotlinx.coroutines.CancellationException
import java.util.UUID

/** One foreground Activity services explicit capture requests without adding an approval dialog. */
@Composable
internal fun VoiceScreenshotHost(hub: VoiceAppScreenshotHub, activity: ComponentActivity) {
    val owner = remember { UUID.randomUUID().toString() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val developerEnabled by hub.developerEnabled.collectAsState(initial = false)
    val request by hub.requests.pending.collectAsState()
    DisposableEffect(hub, lifecycle, owner) {
        hub.requests.attachUi(owner, lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ ->
            hub.requests.foreground(owner, lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            hub.requests.detachUi(owner)
        }
    }
    SideEffect { hub.requests.developerEnabled(owner, developerEnabled) }
    VoiceScreenshotCaptureEffect(request,
        capture = { id -> captureVoiceAppWindow(activity) { hub.requests.captureCurrent(id) } },
        onImage = { id, image -> hub.requests.present(id, image) },
        onFailure = { id, reason -> hub.requests.reject(id, reason) })
}

/** The effect has no UI and does nothing unless a current request is waiting for its image. */
@Composable
internal fun VoiceScreenshotCaptureEffect(
    request: VoiceScreenshotRequest?,
    capture: suspend (String) -> VoiceScreenshotImage,
    onImage: (String, VoiceScreenshotImage) -> Unit,
    onFailure: (String, String) -> Unit,
) {
    val pending = request?.takeIf { it.phase == VoiceScreenshotPhase.CAPTURING } ?: return
    LaunchedEffect(pending.id) {
        // Wait for the current app content to settle before copying its own window.
        withFrameNanos { }
        withFrameNanos { }
        try {
            val image = capture(pending.id)
            onImage(pending.id, image)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: VoiceScreenshotCaptureFailure) {
            onFailure(pending.id, failure.reason)
        } catch (_: Exception) {
            onFailure(pending.id, "capture_failed")
        }
    }
}

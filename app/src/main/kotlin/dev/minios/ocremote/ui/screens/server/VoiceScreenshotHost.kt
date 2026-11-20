package dev.minios.ocremote.ui.screens.server

import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAppScreenshotHub
import dev.minios.ocremote.data.voice.VoiceScreenshotPhase
import dev.minios.ocremote.data.voice.VoiceScreenshotRequest
import kotlinx.coroutines.CancellationException
import java.util.UUID

/** One foreground Activity owns capture and the two user decisions; no UI is restored after backgrounding. */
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
    val pending = request ?: return
    if (pending.phase == VoiceScreenshotPhase.CAPTURING) {
        LaunchedEffect(pending.id) {
            // Let the consent Dialog disappear before copying the app's own content window.
            withFrameNanos { }
            withFrameNanos { }
            try {
                val image = captureVoiceAppWindow(activity) { hub.requests.captureCurrent(pending.id) }
                hub.requests.present(pending.id, image)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: VoiceScreenshotCaptureFailure) {
                hub.requests.reject(pending.id, failure.reason)
            } catch (_: Exception) {
                hub.requests.reject(pending.id, "capture_failed")
            }
        }
    } else {
        VoiceScreenshotDialog(pending,
            onCapture = { hub.requests.approveCapture(pending.id) },
            onAttach = { hub.requests.approveAttachment(pending.id) },
            onCancel = { hub.requests.reject(pending.id) })
    }
}

/** The preview uses the exact masked bytes that will become the coding-session attachment. */
@Composable
internal fun VoiceScreenshotDialog(request: VoiceScreenshotRequest,
    onCapture: () -> Unit, onAttach: () -> Unit, onCancel: () -> Unit) {
    val preview = request.phase == VoiceScreenshotPhase.PREVIEW
    val image = request.image
    val bitmap = remember(request.id, image) {
        image?.let { BitmapFactory.decodeByteArray(it.png, 0, it.png.size) }
    }
    DisposableEffect(bitmap) { onDispose { bitmap?.recycle() } }
    AlertDialog(
        modifier = Modifier.testTag(if (preview) "voiceScreenshotPreview" else "voiceScreenshotConsent"),
        onDismissRequest = onCancel,
        title = { Text(stringResource(if (preview) R.string.voice_screenshot_preview else R.string.voice_screenshot_title)) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(if (preview) R.string.voice_screenshot_preview_message
                    else R.string.voice_screenshot_capture_message, request.destinationLabel))
                if (preview && bitmap != null) Image(
                    bitmap.asImageBitmap(),
                    contentDescription = stringResource(R.string.voice_screenshot_description),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).testTag("voiceScreenshotImage"),
                )
                Text(stringResource(R.string.voice_screenshot_feedback), fontWeight = FontWeight.Bold)
                Text(request.feedback)
            }
        },
        confirmButton = {
            TextButton(onClick = if (preview) onAttach else onCapture,
                enabled = !preview || bitmap != null,
                modifier = Modifier.testTag(if (preview) "voiceScreenshotAttach" else "voiceScreenshotCapture")) {
                Text(stringResource(if (preview) R.string.voice_screenshot_attach else R.string.voice_screenshot_capture))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.testTag("voiceScreenshotCancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

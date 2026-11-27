package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Square
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.LoadingIndicator
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.isAmoledTheme

/** Selecting a voice is separate from preview playback; neither starts a call. */
@Composable
internal fun VoicePreviewPicker(
    selected: String,
    voices: List<VoiceOption>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    playback: VoiceSamplePlayback? = null,
) {
    val context = LocalContext.current
    val owned = remember(context) { VoiceSamplePlayer(context) }
    val actual = playback ?: owned
    val status by actual.status.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(actual, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) actual.stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            actual.close()
        }
    }
    VoiceChoiceDialog(
        title = stringResource(R.string.voice_output_voice_title),
        onDismissRequest = onDismiss,
        selectedIndex = voices.indexOfFirst { it.id == selected },
    ) {
        items(voices.size, key = { voices[it].id }) { index ->
            val voice = voices[index]
            VoicePreviewChoiceRow(voice, voice.id == selected, status,
                onSelect = { actual.stop(); onSelect(voice.id) },
                onPreview = { actual.toggle(voice) })
        }
    }
}

@Composable
private fun VoicePreviewChoiceRow(
    voice: VoiceOption,
    selected: Boolean,
    status: VoiceSampleStatus,
    onSelect: () -> Unit,
    onPreview: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(AppPickerItemShape)
            .background(if (selected) appSelectedItemColor() else Color.Transparent)
            .then(if (selected && isAmoledTheme()) Modifier.border(
                1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.72f), AppPickerItemShape
            ) else Modifier)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .heightIn(min = 72.dp).padding(start = 14.dp, end = 6.dp, top = 9.dp, bottom = 9.dp)
            .testTag("voiceChoice_" + voice.id),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(voice.label, style = MaterialTheme.typography.bodyLarge,
                    color = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface)
                if (selected) Icon(Lucide.Check, null, Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary)
            }
            VoiceProfileDescription(voice)
            if (status.error && status.voiceId == voice.id) Text(
                stringResource(R.string.voice_sample_playback_error),
                Modifier.testTag("voiceSamplePlaybackError"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
            if (voice.sampleUrl == null) Text(stringResource(R.string.voice_sample_unavailable),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val preview = voice.sampleUrl != null
        val active = status.voiceId == voice.id && !status.error
        IconButton(onClick = onPreview, enabled = preview,
            modifier = Modifier.size(48.dp).testTag("voicePreview_" + voice.id)) {
            if (active && status.loading) {
                val stopLabel = stringResource(R.string.voice_sample_stop, voice.label)
                LoadingIndicator(Modifier.size(20.dp).semantics { contentDescription = stopLabel }, strokeWidth = 2.dp)
            } else Icon(if (active) Lucide.Square else Lucide.Play,
                if (!preview) stringResource(R.string.voice_sample_unavailable)
                else stringResource(if (active) R.string.voice_sample_stop else R.string.voice_sample_play,
                    voice.label),
                tint = if (preview) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
        }
    }
}

@Composable
internal fun VoiceProfileDescription(voice: VoiceOption) {
    val metadata = voice.metadata
    if (metadata == null) {
        Text(stringResource(R.string.voice_sample_details_missing),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    metadata.style?.let { style ->
        Text(stringResource(style.resource()), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val details = listOfNotNull(
        stringResource(metadata.language.resource()),
        metadata.region?.let { stringResource(it.resource()) },
        stringResource(metadata.presentation.resource()),
        stringResource(metadata.origin.resource()),
    )
    Text(details.joinToString(" · "), style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun VoiceLanguage.resource(): Int = when (this) {
    VoiceLanguage.ENGLISH -> R.string.voice_sample_english
    VoiceLanguage.PORTUGUESE -> R.string.voice_sample_portuguese
    VoiceLanguage.GERMAN -> R.string.voice_sample_german
    VoiceLanguage.FRENCH -> R.string.voice_sample_french
    VoiceLanguage.HINDI -> R.string.voice_sample_hindi
    VoiceLanguage.JAPANESE -> R.string.voice_sample_japanese
    VoiceLanguage.KOREAN -> R.string.voice_sample_korean
}
private fun VoiceRegion.resource(): Int = when (this) {
    VoiceRegion.AUSTRALIAN -> R.string.voice_sample_australian
    VoiceRegion.BRITISH -> R.string.voice_sample_british
    VoiceRegion.IRISH -> R.string.voice_sample_irish
    VoiceRegion.NORTH_AMERICAN -> R.string.voice_sample_north_american
    VoiceRegion.BRAZILIAN -> R.string.voice_sample_brazilian
    VoiceRegion.FILIPINO -> R.string.voice_sample_filipino
    VoiceRegion.SOUTHERN_US -> R.string.voice_sample_southern_us
}
private fun VoicePresentation.resource(): Int = when (this) {
    VoicePresentation.FEMININE -> R.string.voice_sample_feminine
    VoicePresentation.MASCULINE -> R.string.voice_sample_masculine
}
private fun VoiceOrigin.resource(): Int = when (this) {
    VoiceOrigin.NATURAL -> R.string.voice_sample_natural
    VoiceOrigin.GENERATED -> R.string.voice_sample_generated
}
private fun VoiceStyle.resource(): Int = when (this) {
    VoiceStyle.WARM_CONVERSATIONAL -> R.string.voice_sample_warm_conversational
    VoiceStyle.CLEAR_DIRECT -> R.string.voice_sample_clear_direct
    VoiceStyle.EXPRESSIVE_BRIGHT -> R.string.voice_sample_expressive_bright
}

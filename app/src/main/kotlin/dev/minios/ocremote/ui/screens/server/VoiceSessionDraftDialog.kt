package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAppDraft
import dev.minios.ocremote.data.voice.VoiceDelegationProtocol
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions

/** A real, editable blank draft. No session or coding prompt exists before the native action. */
@Composable
internal fun VoiceSessionDraftDialog(
    draft: VoiceAppDraft,
    serverName: String,
    onShown: () -> Unit,
    onDismiss: () -> Unit,
    onSubmit: (String, String?) -> Unit,
) {
    var title by rememberSaveable(draft.id) { mutableStateOf(draft.title) }
    var text by rememberSaveable(draft.id) { mutableStateOf("") }
    LaunchedEffect(draft.id) { withFrameNanos { }; onShown() }
    AppDialog(onDismissRequest = { if (!draft.submitting) onDismiss() },
        modifier = Modifier.testTag("voiceSessionDraftDialog").hideInAppScreenshots()) {
        Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.menu_new_session), style = MaterialTheme.typography.headlineSmall)
            Text(serverName, style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(value = draft.directory, onValueChange = {}, readOnly = true,
                label = { Text(stringResource(R.string.session_import_directory)) },
                modifier = Modifier.fillMaxWidth().testTag("voiceDraftDirectory"))
            OutlinedTextField(value = title, onValueChange = { value ->
                if (value.length <= 160 && value.none(Char::isISOControl)) title = value
            }, enabled = !draft.attempted, singleLine = true,
                label = { Text(stringResource(R.string.session_rename_title)) },
                modifier = Modifier.fillMaxWidth().testTag("voiceDraftTitle"))
            OutlinedTextField(value = text, onValueChange = { value ->
                if (value.length <= VoiceDelegationProtocol.MAX_TEXT && '\u0000' !in value) text = value
            }, enabled = !draft.attempted, minLines = 4, maxLines = 10,
                placeholder = { Text(stringResource(R.string.chat_input_hint)) },
                modifier = Modifier.fillMaxWidth().testTag("voiceDraftText"))
            if (draft.failed) Text(stringResource(R.string.chat_session_create_failed),
                color = MaterialTheme.colorScheme.error)
            AppDialogActions(
                dismissText = stringResource(if (draft.attempted) R.string.close else R.string.cancel),
                confirmText = stringResource(if (draft.submitting) R.string.loading else R.string.sessions_create_folder_create),
                onDismiss = { if (!draft.submitting) onDismiss() },
                onConfirm = { onSubmit(title, text.takeIf { it.isNotBlank() }) },
                confirmEnabled = !draft.attempted,
            )
        }
    }
}

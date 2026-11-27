package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.fillMaxWidth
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
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAppDraft
import dev.minios.ocremote.data.voice.VoiceDelegationProtocol
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog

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
    AppSettingsDialog(
        title = stringResource(R.string.menu_new_session),
        onDismissRequest = { if (!draft.submitting) onDismiss() },
        modifier = Modifier.testTag("voiceSessionDraftDialog").hideInAppScreenshots(),
        titleModifier = Modifier.testTag("voiceDraftHeading"),
        actionsModifier = Modifier.testTag("voiceDraftActions"),
        actions = {
            AppSecondaryButton(onClick = onDismiss, enabled = !draft.submitting) {
                Text(stringResource(if (draft.attempted) R.string.close else R.string.cancel))
            }
            AppPrimaryButton(
                onClick = { onSubmit(title, text.takeIf { it.isNotBlank() }) },
                enabled = !draft.attempted,
            ) {
                Text(stringResource(if (draft.submitting) R.string.loading else R.string.sessions_create_folder_create))
            }
        },
    ) {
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
    }
}

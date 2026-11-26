package dev.minios.ocremote.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key

/** The same saved-profile editor is used from Home and from connection recovery. */
@Composable
internal fun HomeServerForm(viewModel: HomeViewModel) {
    val form by viewModel.serverFormState.collectAsState()
    if (form.visible) key(form.generation) {
        val generation = form.generation
        ServerDialog(
            server = form.editingServer,
            saving = form.isSaving,
            saveFailed = form.saveStatus == ServerFormSaveStatus.ERROR,
            onDismiss = { viewModel.hideServerDialog(generation) },
            onPair = viewModel::redeemPairing,
            onSave = { name, url, username, password, autoConnect ->
                viewModel.saveServer(name, url, username, password, autoConnect, generation)
            },
        )
    }
}

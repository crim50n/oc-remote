package dev.minios.ocremote.ui.screens.files

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.File
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.screens.server.ServerSettingSearch

@Composable
internal fun WorkspaceFileSearch(
    query: String,
    onQueryChange: (String) -> Unit,
    contentSearchSupported: Boolean,
    searchContents: Boolean,
    onContentSearch: (Boolean) -> Unit,
    connected: Boolean,
    modifier: Modifier = Modifier,
) {
    val contents = contentSearchSupported && searchContents
    val scopeLabel = stringResource(
        if (contents) R.string.workspace_search_scope_contents else R.string.workspace_search_scope_names,
    )
    val searchLabel = stringResource(if (contents) R.string.workspace_search_contents else R.string.workspace_search_files)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        ServerSettingSearch(query, onQueryChange, searchLabel, Modifier.weight(1f), enabled = connected)
        if (contentSearchSupported) {
            var expanded by remember { mutableStateOf(false) }
            LaunchedEffect(connected) {
                if (!connected) expanded = false
            }
            Box {
                IconButton(
                    onClick = { expanded = true },
                    enabled = connected,
                    modifier = Modifier.semantics { stateDescription = scopeLabel },
                ) {
                    Icon(
                        if (contents) Lucide.FileText else Lucide.File,
                        contentDescription = stringResource(R.string.workspace_search_scope),
                    )
                }
                AppDropdownMenu(expanded = expanded && connected, onDismissRequest = { expanded = false }) {
                    for (option in listOf(false, true)) {
                        val active = option == contents
                        DropdownMenuItem(
                            text = { Text(stringResource(
                                if (option) R.string.workspace_search_scope_contents else R.string.workspace_search_scope_names,
                            )) },
                            onClick = {
                                expanded = false
                                if (connected && !active) onContentSearch(option)
                            },
                            modifier = Modifier.semantics { selected = active },
                            leadingIcon = {
                                if (active) Icon(Lucide.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                else Spacer(Modifier.size(18.dp))
                            },
                        )
                    }
                }
            }
        }
    }
}

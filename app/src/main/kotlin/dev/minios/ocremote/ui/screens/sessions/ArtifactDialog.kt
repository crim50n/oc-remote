package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.ServerArtifact
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppDialogShape
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.rememberVisibleWindowSize

/** Shared by editor and preview: bounded working space with its own IME/system-bar insets. */
@Composable
internal fun ArtifactWorkSurface(title: String, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val roomy = rememberVisibleWindowSize().width >= 840.dp
    val desktop = LocalSettingsDesktopLayout.current
    val uriHandler = LocalUriHandler.current
    Dialog(onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // Native Dialog installs Android composition locals; retain the caller's link handler.
        CompositionLocalProvider(LocalUriHandler provides uriHandler) {
            Box(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(if (roomy) 24.dp else 0.dp),
                contentAlignment = Alignment.Center) {
                Surface(Modifier.widthIn(max = 1200.dp).fillMaxWidth().fillMaxHeight(),
                    shape = if (roomy) AppDialogShape else RectangleShape,
                    color = appDialogContainerColor(), border = appAmoledBorder()) {
                    Column {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (desktop) TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
                        }
                        HorizontalDivider()
                        if (desktop) {
                            content()
                        } else {
                            Column(Modifier.fillMaxWidth().weight(1f), content = content)
                            HorizontalDivider()
                            TextButton(onClick = onClose, modifier = Modifier.align(Alignment.End).padding(horizontal = 8.dp)) {
                                Text(stringResource(R.string.close))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ArtifactDialog(state: ArtifactUiState, connected: Boolean, manager: ArtifactManager) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, connected) {
        fun update() = manager.setForeground(connected && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer); update()
        onDispose { lifecycle.removeObserver(observer); manager.setForeground(false) }
    }
    var removing by remember(state.target) { mutableStateOf<ServerArtifact?>(null) }
    var removingFile by remember(state.draft?.key) { mutableStateOf<String?>(null) }
    var discarding by remember(state.draft?.key) { mutableStateOf(false) }
    var addingFile by remember(state.draft?.key) { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<Map<String, String>, String>?>(null) }
    val enabled = connected && !state.contextChanged && !state.loading && !state.working &&
        state.availability == FeatureAvailability.AVAILABLE
    val draft = state.draft
    val previewFiles = if (state.editing) draft?.text?.files else state.content?.files
    val previewEntry = if (state.editing) draft?.text?.entry else state.content?.info?.entry
    val canPreview = previewEntry != null && previewEntry in previewFiles.orEmpty() &&
        artifactMime(previewEntry) in setOf("text/html", "text/plain", "image/svg+xml")
    ArtifactWorkSurface(stringResource(R.string.artifacts_title), manager::close) {
        if (state.loading || state.working) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
        val noticeHeight = (rememberVisibleWindowSize().height * 0.28f).coerceIn(64.dp, 200.dp)
        Column(Modifier.fillMaxWidth().heightIn(max = noticeHeight).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            state.session?.directory?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (!connected) ArtifactError(stringResource(R.string.chat_server_disconnected))
            state.availability?.takeIf { !it.allowsActions }?.let { ApiFeatureMessage(it) }
            if (state.contextChanged) ArtifactError(stringResource(R.string.artifact_scope_changed))
            if (state.conflict) ArtifactError(stringResource(R.string.artifacts_conflict))
            if (draft?.uncertain == true) ArtifactError(stringResource(R.string.artifact_publication_uncertain))
            else if (state.error) ArtifactError(stringResource(R.string.artifacts_error))
            if (state.refreshError) ArtifactError(stringResource(R.string.artifact_refresh_failed))
            if (state.deleted) Text(stringResource(R.string.artifact_deleted), color = MaterialTheme.colorScheme.primary)
            if (state.contextChanged || state.conflict || draft?.uncertain == true) {
                draft?.target?.directory?.let { Text(stringResource(R.string.artifact_draft_scope, it),
                    style = MaterialTheme.typography.bodySmall) }
                Text(stringResource(R.string.artifact_copy_explanation), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = manager::prepareCopy, enabled = connected && !state.working && draft != null && state.target != null) {
                    Text(stringResource(R.string.artifacts_prepare_copy))
                }
            }
            if (state.acknowledged != null && !state.contextChanged) {
                Text(stringResource(R.string.artifact_published_ack), Modifier.testTag("artifact-published-ack"),
                    color = MaterialTheme.colorScheme.primary)
            }
        }
        when {
            state.editing && draft != null -> {
                ArtifactEditor(state, manager, Modifier.weight(1f), onAddFile = { addingFile = true },
                    onRemoveFile = { removingFile = it })
            }
            state.content != null -> ArtifactReader(state, manager, Modifier.weight(1f))
            else -> ArtifactList(state, manager, enabled, Modifier.weight(1f))
        }
        HorizontalDivider()
        // A bounded scrolling action area keeps the editor usable with IME/large text/short windows.
        val actionHeight = (rememberVisibleWindowSize().height * 0.24f).coerceIn(56.dp, 144.dp)
        FlowRow(Modifier.fillMaxWidth().heightIn(max = actionHeight).verticalScroll(rememberScrollState()).padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            if (state.editing && draft != null) {
                TextButton(onClick = { discarding = true }, enabled = !state.working) {
                    Text(stringResource(R.string.artifacts_discard_draft))
                }
                TextButton(onClick = manager::back, enabled = !state.working) { Text(stringResource(R.string.artifact_keep_draft)) }
                TextButton(onClick = manager::saveLocalDraft, enabled = !state.working && draft.dirty,
                    modifier = Modifier.testTag("artifact-checkpoint")) { Text(stringResource(R.string.artifact_save_draft)) }
                TextButton(onClick = { preview = draft.text.files.toMap() to draft.text.entry }, enabled = canPreview) {
                    Text(stringResource(R.string.artifact_local_preview))
                }
                AppPrimaryButton(manager::publish, enabled = enabled && draft.unpublished && !draft.uncertain &&
                    !draft.conflict && validArtifactDraft(draft.text) && state.providers.any { it.id == state.provider },
                    modifier = Modifier.testTag("artifact-publish")) {
                    Text(stringResource(if (draft.base == null) R.string.artifact_publish else R.string.artifact_publish_changes))
                }
            } else if (state.content != null) {
                TextButton(onClick = manager::back, enabled = !state.working) { Text(stringResource(R.string.back)) }
                TextButton(onClick = { preview = state.content.files.toMap() to state.content.info.entry }, enabled = canPreview) {
                    Text(stringResource(R.string.artifact_local_preview))
                }
                TextButton(onClick = { manager.edit(false) }, enabled = !state.working && !state.loading) {
                    Text(stringResource(R.string.artifacts_edit))
                }
                TextButton(onClick = { removing = state.content.info }, enabled = enabled) { Text(stringResource(R.string.delete)) }
            } else {
                AppPrimaryButton(onClick = { manager.edit(true) }, enabled = !state.working && !state.loading && state.target != null,
                    modifier = Modifier.testTag("artifact-create")) { Text(stringResource(R.string.artifacts_create)) }
            }
            TextButton(onClick = { manager.refresh(force = true) }, enabled = connected && !state.working && !state.loading) {
                Text(stringResource(R.string.usage_refresh))
            }
        }
    }
    removing?.let { artifact -> ArtifactConfirmation(stringResource(R.string.artifacts_remove_confirm, artifact.title),
        stringResource(R.string.delete), enabled, { removing = null }) { manager.remove(artifact); removing = null } }
    removingFile?.let { path -> ArtifactConfirmation(stringResource(R.string.artifact_remove_file_confirm, path),
        stringResource(R.string.artifacts_remove_file), !state.working, { removingFile = null }) {
        manager.removeFile(path); removingFile = null
    } }
    if (discarding) ArtifactConfirmation(stringResource(R.string.artifact_discard_confirm),
        stringResource(R.string.artifacts_discard_draft), !state.working, { discarding = false }) {
        manager.discardDraft(); discarding = false
    }
    if (addingFile && draft != null) AppDialog(onDismissRequest = { addingFile = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.artifacts_add_file), style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(draft.newFilePath, manager::setNewFilePath, Modifier.fillMaxWidth().testTag("artifact-new-file"),
                enabled = !state.working, singleLine = true, label = { Text(stringResource(R.string.artifacts_file_path)) })
            AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.artifacts_add_file),
                onDismiss = { addingFile = false }, onConfirm = { manager.addFile(); addingFile = false },
                confirmEnabled = !state.working && validArtifactPath(draft.newFilePath) && draft.newFilePath !in state.files)
        }
    }
    preview?.let { (files, entry) -> ArtifactPreview(files, entry) { preview = null } }
}

@Composable
private fun ArtifactConfirmation(message: String, confirm: String, enabled: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AppDialog(onDismissRequest = onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(message)
            AppDialogActions(stringResource(R.string.cancel), confirm, onDismiss, onConfirm,
                confirmEnabled = enabled, destructiveConfirm = true)
        }
    }
}

@Composable
private fun ArtifactError(text: String) { Text(text, color = MaterialTheme.colorScheme.error) }

@Composable
private fun ArtifactList(state: ArtifactUiState, manager: ArtifactManager, enabled: Boolean, modifier: Modifier) {
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text(stringResource(R.string.artifact_workflow_description), style = MaterialTheme.typography.bodyMedium) }
        if (state.drafts.isNotEmpty()) {
            item { Text(stringResource(R.string.artifact_local_drafts), style = MaterialTheme.typography.titleMedium) }
            items(state.drafts, key = { "draft:${it.key}" }) { draft ->
                OutlinedCard(onClick = { manager.resumeDraft(draft.key) }, enabled = !state.working) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(draft.text.title.ifBlank { stringResource(R.string.artifact_untitled) }, style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(if (draft.dirty) R.string.artifact_draft_dirty else R.string.artifact_draft_saved),
                            style = MaterialTheme.typography.bodySmall)
                        Text(draft.target.directory, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item { Text(stringResource(R.string.artifact_published_list), style = MaterialTheme.typography.titleMedium) }
        if (state.entries.isEmpty() && !state.loading && !state.refreshError) item { Text(stringResource(R.string.artifacts_empty)) }
        items(state.entries, key = { "published:${it.id}" }) { artifact ->
            OutlinedCard(onClick = { manager.read(artifact) }, enabled = enabled) {
                ListItem(headlineContent = { Text(artifact.title) },
                    supportingContent = { Text("${artifact.provider} · ${artifact.entry}") })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtifactEditor(state: ArtifactUiState, manager: ArtifactManager, modifier: Modifier,
    onAddFile: () -> Unit, onRemoveFile: (String) -> Unit) {
    val draft = state.draft ?: return
    val window = rememberVisibleWindowSize()
    val wide = window.width >= 840.dp
    var settings by remember(draft.key) { mutableStateOf(draft.base == null) }
    var filesExpanded by remember(draft.key) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(if (draft.dirty) R.string.artifact_draft_dirty else R.string.artifact_draft_saved),
                Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            TextButton(onClick = { settings = !settings }, modifier = Modifier.testTag("artifact-settings-toggle")) {
                Text(stringResource(when {
                    settings -> R.string.artifact_edit_files
                    draft.base == null && state.provider == null && state.availability == FeatureAvailability.AVAILABLE ->
                        R.string.artifact_provider
                    else -> R.string.artifact_publication_settings
                }))
            }
        }
        Text(stringResource(if (draft.unpublished) R.string.artifact_unpublished_changes else R.string.artifact_matches_publication),
            style = MaterialTheme.typography.bodySmall)
        if (!artifactDraftWithinLimit(draft.text)) ArtifactError(stringResource(R.string.artifact_draft_too_large))
        if (state.entry !in state.files) ArtifactError(stringResource(R.string.artifact_choose_entry))
        if (state.availability == FeatureAvailability.AVAILABLE && state.provider != null && state.providers.none { it.id == state.provider })
            ArtifactError(stringResource(R.string.artifact_providers_unavailable))
        if (settings) Column(Modifier.weight(1f).fillMaxWidth()
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.artifact_memory_only), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(state.title, manager::setTitle, Modifier.fillMaxWidth().testTag("artifact-title"),
                enabled = !state.working, singleLine = true, label = { Text(stringResource(R.string.artifacts_name)) })
            Text(stringResource(R.string.artifacts_entry), style = MaterialTheme.typography.labelLarge)
            ArtifactChoice(state.entry, state.files.keys.sorted(), !state.working, manager::setEntry)
            Text(stringResource(R.string.artifact_provider), style = MaterialTheme.typography.labelLarge)
            if (draft.base != null) {
                Text(state.providers.firstOrNull { it.id == draft.base.info.provider }?.name ?: draft.base.info.provider)
                Text(stringResource(R.string.artifact_provider_fixed), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = manager::prepareCopy, enabled = !state.working && state.target != null) {
                    Text(stringResource(R.string.artifacts_prepare_copy))
                }
            } else {
                state.providers.forEach { provider ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !state.working) { manager.setProvider(provider.id) },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = provider.id == state.provider, onClick = { manager.setProvider(provider.id) }, enabled = !state.working)
                        Column {
                            Text(provider.name)
                            Text(provider.capabilities.joinToString(), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if (state.providers.isEmpty() || state.provider != null && state.providers.none { it.id == state.provider })
                Text(stringResource(R.string.artifact_providers_unavailable))
            if (state.provider == "local") Text(stringResource(R.string.artifact_local_provider_note), style = MaterialTheme.typography.bodySmall)
            draft.base?.info?.let { ArtifactPublishedLink(it, state.serverUrl) }
        }
        if (settings) return@Column
        if (!wide) TextButton(onClick = { filesExpanded = !filesExpanded }, modifier = Modifier.testTag("artifact-files-toggle")) {
            Text(stringResource(R.string.artifact_files_selection, draft.selectedFile, state.files.size))
        }
        if (!wide && filesExpanded) ArtifactFileNavigation(state.files, draft.selectedFile, state.entry,
            Modifier.fillMaxWidth().heightIn(max = (window.height * 0.30f).coerceAtMost(200.dp)),
            enabled = !state.working, onSelect = { manager.selectFile(it); filesExpanded = false })
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (wide) ArtifactFileNavigation(state.files, draft.selectedFile, state.entry,
                Modifier.width(240.dp).fillMaxHeight(), !state.working, manager::selectFile)
            Column(Modifier.weight(1f).fillMaxHeight()) {
                val path = draft.selectedFile
                if (path in state.files) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(path, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = { onRemoveFile(path) }, enabled = !state.working) {
                            Icon(Icons.Outlined.Delete, stringResource(R.string.artifacts_remove_file))
                        }
                        IconButton(onClick = onAddFile, enabled = !state.working) {
                            Icon(Icons.Outlined.Add, stringResource(R.string.artifacts_add_file))
                        }
                    }
                    // Keyed selection preserves each file's full text; typing is retained in the controller immediately.
                    var editor by remember(draft.key, path) { mutableStateOf(TextFieldValue(state.files.getValue(path))) }
                    OutlinedTextField(editor, { value -> editor = value; manager.putFile(path, value.text) },
                        Modifier.weight(1f).fillMaxWidth().testTag("artifact-file-editor"), enabled = !state.working,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace), minLines = 1)
                } else Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.artifact_choose_file))
                    TextButton(onClick = onAddFile, enabled = !state.working) { Text(stringResource(R.string.artifacts_add_file)) }
                }
            }
        }
    }
}

@Composable
private fun ArtifactChoice(selected: String, values: List<String>, enabled: Boolean, choose: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled) {
            Text(selected.ifBlank { stringResource(R.string.artifact_choose_entry) })
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = 280.dp)) {
            values.forEach { value -> DropdownMenuItem(text = { Text(value) }, onClick = { choose(value); expanded = false }) }
        }
    }
}

@Composable
private fun ArtifactFileNavigation(files: Map<String, String>, selected: String, entry: String, modifier: Modifier,
    enabled: Boolean, onSelect: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val paths = remember(files, query) { files.keys.sorted().filter { it.contains(query, ignoreCase = true) } }
    Column(modifier) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(stringResource(R.string.artifact_find_file)) })
        LazyColumn(Modifier.weight(1f)) {
            if (paths.isEmpty()) item { Text(stringResource(R.string.artifact_no_files)) }
            items(paths, key = { it }) { path ->
                ListItem(modifier = Modifier.testTag("artifact-file:$path").clickable(enabled = enabled) { onSelect(path) },
                    headlineContent = { Text(path, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { if (path == entry) Text(stringResource(R.string.artifacts_entry)) },
                    colors = ListItemDefaults.colors(containerColor = if (path == selected)
                        MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface))
            }
        }
    }
}

@Composable
private fun ArtifactReader(state: ArtifactUiState, manager: ArtifactManager, modifier: Modifier) {
    val content = state.content ?: return
    val wide = rememberVisibleWindowSize().width >= 840.dp
    var filesExpanded by remember(content.info.id) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
            Text(content.info.title, style = MaterialTheme.typography.titleMedium)
            Text(content.info.provider, style = MaterialTheme.typography.labelMedium)
            ArtifactPublishedLink(content.info, state.serverUrl)
        }
        if (!wide) TextButton(onClick = { filesExpanded = !filesExpanded }) {
            Text(stringResource(R.string.artifact_files_selection, state.viewingFile, content.files.size))
        }
        if (!wide && filesExpanded) ArtifactFileNavigation(content.files, state.viewingFile, content.info.entry,
            Modifier.fillMaxWidth().height(160.dp), true, { manager.viewFile(it); filesExpanded = false })
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (wide) ArtifactFileNavigation(content.files, state.viewingFile, content.info.entry,
                Modifier.width(240.dp).fillMaxHeight(), true, manager::viewFile)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Text(state.viewingFile, style = MaterialTheme.typography.titleSmall)
                val text = content.files[state.viewingFile].orEmpty()
                if (text.length > 16_384) Text(stringResource(R.string.persistent_truncated))
                SelectionContainer { Text(text.take(16_384), fontFamily = FontFamily.Monospace) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtifactPublishedLink(info: ServerArtifact, serverUrl: String) {
    val handler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    val url = remember(info.url, serverUrl) { artifactPublishedUrl(info.url, serverUrl) }
    var failed by remember(url) { mutableStateOf(false) }
    Text(stringResource(R.string.artifact_published_version), style = MaterialTheme.typography.labelMedium)
    SelectionContainer { Text(url ?: info.url, style = MaterialTheme.typography.bodySmall) }
    if (failed) ArtifactError(stringResource(R.string.artifact_url_failed))
    FlowRow {
        TextButton(onClick = {
            if (url != null) try { handler.openUri(url); failed = false }
            catch (e: Exception) {
                failed = true
                runCatching { Log.e("Artifacts", "Could not open artifact URL", java.io.IOException(e.javaClass.simpleName)) }
            }
        }, enabled = url != null) { Text(stringResource(R.string.artifacts_open_url)) }
        TextButton(onClick = { clipboard.setText(AnnotatedString(url ?: info.url)) }) { Text(stringResource(R.string.artifact_copy_url)) }
    }
}

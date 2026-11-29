package dev.minios.ocremote.ui.screens.files

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.foundation.layout.heightIn
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.data.api.FileNode
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.SpanStyle
import dev.minios.ocremote.data.api.parseServerFileLink
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.minios.ocremote.ui.navigation.serverViewModel
import dev.minios.ocremote.ui.screens.server.ServerSettingsCapabilitiesViewModel
import coil.compose.SubcomposeAsyncImage
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.LocalMarkdownTypography
import com.mikepenz.markdown.compose.elements.MarkdownHeader
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.DefaultMarkdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.isWindowsServerPath
import dev.minios.ocremote.data.api.resolveServerPath
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.ui.components.AppLoadingEdge
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.components.forwardChevronIcon
import dev.minios.ocremote.ui.screens.chat.LocalCodeWordWrap
import dev.minios.ocremote.ui.screens.chat.buildSafeHighlightedAnnotatedString
import dev.minios.ocremote.ui.screens.chat.horizontallyScrollableMarkdownTable
import dev.minios.ocremote.ui.screens.chat.safeHighlightedCodeBlock
import dev.minios.ocremote.ui.screens.chat.safeHighlightedCodeFence
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.SyntaxThemes
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownTokenTypes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceFilesScreen(
    onNavigateBack: () -> Unit,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    viewModel: WorkspaceFilesViewModel = serverViewModel(WorkspaceFilesViewModel.Factory::create),
    capabilitiesViewModel: ServerSettingsCapabilitiesViewModel =
        serverViewModel(ServerSettingsCapabilitiesViewModel.Factory::create),
) {
    val state by viewModel.uiState.collectAsState()
    val editorState by viewModel.editorState.collectAsState()
    val settingsCapabilities by capabilitiesViewModel.capabilities.collectAsState()
    val additionalApiFeatures by capabilitiesViewModel.additionalApiFeatures.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    var showActions by remember { mutableStateOf(false) }
    val openDownloads = dev.minios.ocremote.ui.components.LocalOpenFileTransfers.current
    var uploadSource by rememberSaveable { mutableStateOf<String?>(null) }
    var uploadPath by rememberSaveable { mutableStateOf("") }
    val uploadLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.prepareUpload(uri)
    }
    val wordWrap by viewModel.wordWrap.collectAsState()
    val gridView by viewModel.gridView.collectAsState()
    var searchVisible by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val fileSavedMessage = stringResource(R.string.workspace_file_saved)
    val fileSaveFailedMessage = stringResource(R.string.workspace_file_save_failed)
    val preview = state.preview
    val showingSearch = searchVisible && preview == null && state.gitStatuses == null
    val canRefreshPreview = isServerConnected && !state.isLoading
    val searchContents = state.searchContents && state.capabilities.textSearch
    val previewBytes = remember(preview?.content) { preview?.content?.let(::workspaceFileBytes) }
    val previewMime = preview?.let { workspaceFileMimeType(it.node, it.content) }
    val isTextPreview = preview?.content?.type == "text" && previewMime?.startsWith("image/") != true
    val hasPreviewMode = isTextPreview && previewBytes != null &&
        (isWorkspaceMarkdownFile(preview.node.name) || preview.node.name.substringAfterLast('.', "").lowercase() in setOf("html", "htm"))
    val diff = preview?.content?.diff?.takeUnless(String::isBlank)
    var requestedMode by rememberSaveable(preview?.node?.path) {
        mutableStateOf(if (hasPreviewMode && preview?.line == null) FileViewMode.PREVIEW else FileViewMode.SOURCE)
    }
    val mode = when {
        requestedMode == FileViewMode.DIFF && diff == null -> FileViewMode.SOURCE
        requestedMode == FileViewMode.PREVIEW && !hasPreviewMode -> FileViewMode.SOURCE
        else -> requestedMode
    }
    val remoteDownload = state.capabilities.rawDownload || preview?.requiresDownload == true
    val canTransfer = state.transfer == null && !state.isLoading &&
        (previewBytes != null || remoteDownload)
    val canDownload = canTransfer && (!remoteDownload || isServerConnected)
    val canOpen = preview != null && canTransfer &&
        (canDownload || state.downloaded?.path == preview.node.path) &&
        (DistributionPolicy.APK_INSTALL || !isWorkspaceApk(
            DownloadedWorkspaceFile("", previewMime.orEmpty(), preview.node.name, preview.node.path)
        ))
    val canEdit = preview != null && state.capabilities.write && isTextPreview &&
        preview.content.content.length <= 1_000_000 && isServerConnected && !state.isLoading
    val saveLauncher = rememberLauncherForActivityResult(
        contract = WorkspaceDownloadContract(),
    ) { uri ->
        if (uri != null) viewModel.savePreview(uri)
    }
    val desktop = LocalSettingsDesktopLayout.current
    val editPreview = if (canEdit) viewModel::openEditor else null
    val openPreview = if (canOpen) ({ viewModel.openExternally() }) else null
    val downloadPreview: (() -> Unit)? =
        if (canDownload) ({ viewModel.prepareDownload()?.let(saveLauncher::launch) }) else null
    val closeSearch = {
        focusManager.clearFocus()
        keyboard?.hide()
        searchVisible = false
        viewModel.dismissSearch()
    }

    val navigateBack: () -> Unit = {
        when {
            editorState.editor != null -> viewModel.closeEditor()
            showingSearch -> closeSearch()
            viewModel.navigateUp() -> searchVisible = false
            else -> onNavigateBack()
        }
    }
    BackHandler(onBack = navigateBack)
    val fileLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(viewModel, fileLifecycle) {
        fun updateVisibility() = viewModel.setVisible(fileLifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
        val observer = androidx.lifecycle.LifecycleEventObserver { _, _ -> updateVisibility() }
        fileLifecycle.addObserver(observer); updateVisibility()
        onDispose { fileLifecycle.removeObserver(observer); viewModel.setVisible(false) }
    }
    fun openDownloaded(file: DownloadedWorkspaceFile, share: Boolean = false) {
        if (!fileLifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        try {
            context.startActivity(workspaceLaunchIntent(context, file, share))
        } catch (e: Exception) {
            dev.minios.ocremote.logging.AppLogger.e("WorkspaceFiles", "Unable to open downloaded file", e)
            scope.launch { snackbarHostState.showSnackbar(context.getString(R.string.workspace_no_viewer)) }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.saveResults.collectLatest { event ->
            when (event) {
                is WorkspaceFileEvent.Saved -> {
                    if (snackbarHostState.showSnackbar(fileSavedMessage, context.getString(R.string.workspace_open_file))
                        == SnackbarResult.ActionPerformed) openDownloaded(event.file)
                }
                is WorkspaceFileEvent.Open -> openDownloaded(event.file, event.share)
                is WorkspaceFileEvent.Error -> snackbarHostState.showSnackbar(event.message ?: fileSaveFailedMessage)
                is WorkspaceFileEvent.UploadDestination -> { uploadSource = event.source; uploadPath = event.path }
                WorkspaceFileEvent.Uploaded -> snackbarHostState.showSnackbar(context.getString(R.string.workspace_upload_complete))
            }
        }
    }
    LaunchedEffect(editorState.editor, editorState.draft?.savedSubmission) {
        viewModel.closeSavedEditor()
    }

    if (editorState.draft != null) {
        WorkspaceFileEditorSurface(editorState, isServerConnected, isServerConnecting, state.fileChanged,
            wordWrap = wordWrap, onWordWrap = viewModel::setWordWrap,
            onEdit = viewModel::editText, onRecover = viewModel::recoverEditorDraft,
            onSave = viewModel::saveText, onClose = viewModel::closeEditor,
            onConnect = onConnectServer, snackbarHost = snackbarHostState)
        return
    }

    Scaffold(
        snackbarHost = { dev.minios.ocremote.ui.components.AppSnackbarHost(snackbarHostState) },
        bottomBar = {
            if (!desktop && preview != null) FileViewerBottomActions(editPreview, openPreview, downloadPreview)
        },
        topBar = {
            if (preview != null) {
                val copyPath = remember(preview.node.path, state.directory) {
                    val filePath = preview.node.path
                    val directory = state.directory
                    // An unknown workspace root must not turn a relative file into a fictitious /file.
                    if (filePath.startsWith('/') || isWindowsServerPath(filePath) ||
                        directory.startsWith('/') || isWindowsServerPath(directory)
                    ) runCatching { resolveServerPath(filePath, directory) }.getOrNull() else null
                }
                FileViewerChrome(
                    name = preview.node.name,
                    loading = state.isLoading,
                    mode = mode,
                    hasPreviewMode = hasPreviewMode,
                    hasDiffMode = diff != null,
                    wordWrap = wordWrap,
                    onWordWrap = if (isTextPreview || diff != null) ({ viewModel.setWordWrap(!wordWrap) }) else null,
                    onMode = { requestedMode = it },
                    onBack = navigateBack,
                    onFolder = if (isServerConnected) ({ searchVisible = false; viewModel.browseParent() }) else null,
                    onEdit = editPreview,
                    onOpenExternally = openPreview,
                    onDownload = downloadPreview,
                ) {
                    AppDropdownMenuItem(
                        text = { Text(stringResource(R.string.workspace_copy_path)) },
                        enabled = copyPath != null,
                        leadingIcon = { Icon(Lucide.Copy, null) },
                        onClick = {
                            copyPath?.let {
                                try {
                                    clipboard.setText(AnnotatedString(it))
                                    if (android.os.Build.VERSION.SDK_INT < 33) {
                                        scope.launch {
                                            snackbarHostState.showSnackbar(context.getString(R.string.chat_copied_clipboard))
                                        }
                                    }
                                } catch (e: RuntimeException) {
                                    dev.minios.ocremote.logging.AppLogger.e(
                                        "WorkspaceFiles", "Could not copy server file path", IllegalStateException(e.javaClass.simpleName),
                                    )
                                    scope.launch {
                                        snackbarHostState.showSnackbar(context.getString(R.string.session_copy_failed))
                                    }
                                }
                            }
                        },
                    )
                    AppDropdownMenuItem(text = { Text(stringResource(R.string.downloads_title)) },
                        onClick = openDownloads, leadingIcon = { Icon(Lucide.FolderDown, null) })
                    if (!state.fileChanged && state.error == null) {
                        AppDropdownMenuItem(text = { Text(stringResource(R.string.usage_refresh)) },
                            enabled = canRefreshPreview, onClick = viewModel::retry,
                            leadingIcon = { Icon(Lucide.RefreshCw, null) })
                    }
                    if (additionalApiFeatures && settingsCapabilities.v1 && state.capabilities.gitStatus) {
                        AppDropdownMenuItem(text = { Text(stringResource(R.string.workspace_patch_title)) },
                            enabled = isServerConnected, onClick = { viewModel.patchController.open() },
                            leadingIcon = { Icon(Lucide.GitBranch, null) })
                    }
                    if (previewBytes != null || remoteDownload) {
                        AppDropdownMenuItem(text = { Text(stringResource(R.string.workspace_share_file)) },
                            enabled = canDownload || (canTransfer && state.downloaded?.path == preview.node.path),
                            onClick = { viewModel.openExternally(share = true) }, leadingIcon = { Icon(Lucide.Share2, null) })
                    }
                    if (state.capabilities.write) {
                        AppDropdownMenuItem(text = { Text(stringResource(R.string.workspace_edit_external)) },
                            enabled = isServerConnected && state.transfer == null && !state.isLoading,
                            onClick = viewModel::editExternally, leadingIcon = { Icon(Lucide.FilePenLine, null) })
                    }
                }
            } else {
                val folderName = remember(state.directory, state.currentPath) {
                    workspaceFolderName(state.directory, state.currentPath)
                }
                val breadcrumbs = remember(state.directory, state.currentPath, state.listedDirectoryPath) {
                    state.folderBreadcrumbs
                }
                WorkspaceBrowserChrome(
                    folderName = folderName,
                    breadcrumbs = breadcrumbs,
                    showingChanges = state.gitStatuses != null,
                    searchVisible = showingSearch,
                    gridView = gridView,
                    connected = isServerConnected,
                    canBrowseParent = viewModel.canBrowseDirectoryParent(),
                    onBack = navigateBack,
                    onParent = { searchVisible = false; viewModel.browseParent() },
                    onBreadcrumb = { if (viewModel.browseBreadcrumb(it)) searchVisible = false },
                    onSearch = {
                        if (showingSearch) closeSearch() else searchVisible = true
                    },
                    onToggleGridView = { viewModel.setGridView(!gridView) },
                ) {
                    Box {
                        IconButton(onClick = { showActions = true }) { Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options)) }
                        AppDropdownMenu(showActions, { showActions = false }) {
                            AppDropdownMenuItem(text = { Text(stringResource(R.string.downloads_title)) },
                                onClick = { showActions = false; openDownloads() },
                                leadingIcon = { Icon(Lucide.FolderDown, null) })
                            if (state.capabilities.write) AppDropdownMenuItem(
                                text = { Text(stringResource(R.string.workspace_upload_file)) },
                                enabled = isServerConnected && state.transfer == null,
                                onClick = { uploadLauncher.launch(arrayOf("*/*")) }, leadingIcon = { Icon(Lucide.Upload, null) },
                            )
                            AppDropdownMenuItem(text = { Text(stringResource(R.string.usage_refresh)) }, enabled = isServerConnected,
                                onClick = viewModel::retry, leadingIcon = { Icon(Lucide.RefreshCw, null) })
                            if (additionalApiFeatures && settingsCapabilities.v1 && state.capabilities.gitStatus) AppDropdownMenuItem(
                                text = { Text(stringResource(R.string.workspace_patch_title)) },
                                enabled = isServerConnected,
                                onClick = { showActions = false; viewModel.patchController.open() },
                                leadingIcon = { Icon(Lucide.GitBranch, null) },
                            )
                            if (state.capabilities.gitStatus) {
                                AppDropdownMenuItem(text = { Text(stringResource(R.string.workspace_changed_files)) }, enabled = isServerConnected,
                                    onClick = { searchVisible = false; viewModel.loadGitStatus() }, leadingIcon = { Icon(Lucide.GitBranch, null) })
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (state.fileChanged && state.preview != null) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.workspace_file_changed), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    if (state.error == null) {
                        TextButton(onClick = viewModel::retry, enabled = canRefreshPreview) {
                            Text(stringResource(R.string.usage_refresh))
                        }
                    }
                }
            }
            if (showingSearch) {
                WorkspaceFileSearch(
                    query = state.searchQuery,
                    onQueryChange = viewModel::searchFiles,
                    contentSearchSupported = state.capabilities.textSearch,
                    searchContents = searchContents,
                    onContentSearch = viewModel::setContentSearch,
                    connected = isServerConnected,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            if (!isServerConnected) {
                ServerConnectionBanner(
                    connecting = isServerConnecting,
                    onConnect = onConnectServer,
                )
            }
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when {
                state.error != null -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val availability = state.availability
                        if (availability?.allowsActions == false) dev.minios.ocremote.ui.components.ApiFeatureMessage(availability) else Text(
                            text = state.error ?: stringResource(R.string.workspace_load_failed),
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(
                            onClick = viewModel::retry,
                            enabled = if (preview != null) canRefreshPreview else isServerConnected,
                        ) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
                preview != null -> WorkspaceFileContent(
                    preview = preview,
                    bytes = previewBytes,
                    wordWrap = wordWrap,
                    mode = mode,
                    onOpenLink = viewModel::openLink,
                    modifier = Modifier.fillMaxSize(),
                )
                state.gitStatuses != null -> WorkspaceChangesPane(
                    changes = state.gitStatuses.orEmpty(), mode = state.gitMode,
                    committedSupported = state.capabilities.committedDiff,
                    path = state.gitDiffPath, diff = state.gitDiff,
                    loading = state.gitDiffLoading, error = state.gitDiffError, connected = isServerConnected,
                    onMode = viewModel::loadGitStatus, onSelect = viewModel::openGitDiff,
                    wordWrap = wordWrap, onWordWrapChange = viewModel::setWordWrap,
                    base = state.gitBase, inferredBase = state.gitInferredBase, branches = state.gitBranches,
                    baseError = state.gitBaseError, onBase = viewModel::setGitBase,
                )
                searchContents && state.searchQuery.isNotBlank() -> LazyColumn(Modifier.fillMaxSize()) {
                    items(state.matches) { match ->
                        ListItem(headlineContent = { Text("${match.path}:${match.lineNumber}") },
                            supportingContent = { Text(match.lines.trim(), maxLines = 3, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.clickable(enabled = isServerConnected) {
                                viewModel.open(FileNode(match.path.substringAfterLast('/'), match.path, "file"), match.lineNumber)
                            })
                    }
                }
                state.entries.isEmpty() && !state.isLoading -> {
                    Text(
                        text = stringResource(R.string.workspace_empty_directory),
                        modifier = Modifier.align(Alignment.Center),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> {
                    WorkspaceFileList(state.entries, gridView, isServerConnected, state.searchQuery.isNotBlank(),
                        onOpen = { viewModel.open(it) }, thumbnail = viewModel::thumbnail)
                }
            }

            if (isServerConnected && state.isLoading && preview == null && state.error == null) {
                AppLoadingEdge(
                    active = true,
                    modifier = Modifier.align(Alignment.TopCenter).progressSemantics(),
                )
            }
        }
        }
    }
    if (settingsCapabilities.v1) WorkspacePatchDialog(viewModel, isServerConnected)
    if (uploadSource != null) AppDialog(onDismissRequest = { uploadSource = null }, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        val submitUpload = {
            if (uploadPath.isNotBlank() && isServerConnected) {
                val source = uploadSource
                uploadSource = null
                source?.let { viewModel.upload(android.net.Uri.parse(it), uploadPath) }
            }
        }
        Text(stringResource(R.string.workspace_upload_file), Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
        Column(Modifier.padding(16.dp)) {
            WorkspaceUploadDestinationFields(uploadPath, { uploadPath = it },
                canSubmit = uploadPath.isNotBlank() && isServerConnected, onSubmit = submitUpload,
                onDismiss = { uploadSource = null })
        }
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceBrowserChrome(
    folderName: String?,
    breadcrumbs: List<WorkspaceFolderBreadcrumb>,
    showingChanges: Boolean,
    searchVisible: Boolean,
    gridView: Boolean,
    connected: Boolean,
    canBrowseParent: Boolean,
    onBack: () -> Unit,
    onParent: () -> Unit,
    onBreadcrumb: (String) -> Unit,
    onSearch: () -> Unit,
    onToggleGridView: () -> Unit,
    moreActions: @Composable () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Give the folder title room on narrow screens without shrinking action touch targets.
            val compact = maxWidth < 320.dp
            val parentAction: @Composable () -> Unit = {
                IconButton(enabled = connected && canBrowseParent, onClick = onParent) {
                    Icon(Lucide.FolderUp, stringResource(R.string.workspace_parent_directory))
                }
            }
            val browseActions: @Composable () -> Unit = {
                IconButton(enabled = connected, onClick = onSearch) {
                    Icon(
                        if (searchVisible) Lucide.X else Lucide.Search,
                        stringResource(if (searchVisible) R.string.close else R.string.workspace_search_files),
                    )
                }
                IconButton(onClick = onToggleGridView) {
                    Icon(
                        if (gridView) Lucide.List else Lucide.LayoutGrid,
                        stringResource(if (gridView) R.string.workspace_list_view else R.string.workspace_grid_view),
                    )
                }
            }
            Column {
                TopAppBar(
                    title = {
                        Text(
                            text = when {
                                showingChanges -> stringResource(R.string.workspace_changed_files)
                                folderName != null -> folderName
                                else -> stringResource(R.string.workspace_files_title)
                            },
                            modifier = Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(backIcon(), contentDescription = stringResource(R.string.back))
                        }
                    },
                    actions = {
                        if (showingChanges) parentAction() else if (!compact) browseActions()
                        moreActions()
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                )
                if (!showingChanges) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        parentAction()
                        WorkspaceBreadcrumbTrail(breadcrumbs, connected, onBreadcrumb, Modifier.weight(1f))
                        if (compact) browseActions()
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

@Composable
private fun WorkspaceBreadcrumbTrail(
    breadcrumbs: List<WorkspaceFolderBreadcrumb>,
    connected: Boolean,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // A new location starts at the current folder; swiping back reveals earlier ancestors.
    val scroll = key(breadcrumbs.lastOrNull()?.relativePath) { rememberScrollState() }
    Row(
        modifier.horizontalScroll(scroll, reverseScrolling = true),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        breadcrumbs.forEachIndexed { index, breadcrumb ->
            if (index > 0) {
                Icon(
                    forwardChevronIcon(),
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val current = index == breadcrumbs.lastIndex
            val behavior = if (current) {
                Modifier.semantics(mergeDescendants = true) { selected = true }
            } else {
                Modifier.clickable(enabled = connected, role = Role.Button) {
                    onNavigate(breadcrumb.relativePath)
                }
            }
            val color = when {
                current -> MaterialTheme.colorScheme.onSecondaryContainer
                connected -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Box(
                modifier = behavior.sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier
                        .background(
                            if (current) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            RoundedCornerShape(percent = 50),
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (index == 0) Icon(Lucide.Folder, null, Modifier.size(15.dp), tint = color)
                    Text(
                        text = breadcrumb.name ?: stringResource(R.string.session_menu_workspace),
                        color = color,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspaceFileContent(
    preview: WorkspaceFilePreview,
    bytes: ByteArray?,
    wordWrap: Boolean,
    mode: FileViewMode,
    onOpenLink: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val mime = workspaceFileMimeType(preview.node, preview.content)
    val external = LocalUriHandler.current
    val uriHandler = remember(external, onOpenLink) {
        object : UriHandler {
            override fun openUri(uri: String) {
                if (parseServerFileLink(uri) != null) onOpenLink(uri)
                else if (!uri.startsWith("file:", true)) external.openUri(uri)
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides uriHandler) {
    when {
        mode == FileViewMode.DIFF -> WorkspaceSourcePreview(
            preview.copy(
                content = dev.minios.ocremote.data.api.FileContent("text", preview.content.diff.orEmpty()),
                line = null, endLine = null,
            ), wordWrap, modifier,
        )
        bytes == null -> FilePreviewUnavailable(preview.node, modifier)
        mime.startsWith("image/") -> {
            SubcomposeAsyncImage(
                model = bytes,
                contentDescription = preview.node.name,
                modifier = modifier.padding(12.dp),
                contentScale = ContentScale.Fit,
                error = { FilePreviewUnavailable(preview.node, Modifier.fillMaxSize()) },
            )
        }
        mime == "application/pdf" -> WorkspacePdfPreview(bytes, preview.node, modifier)
        preview.node.name.substringAfterLast('.', "").lowercase() in setOf("html", "htm") && mode == FileViewMode.PREVIEW ->
            WorkspaceHtmlPreview(preview.content.content, modifier)
        preview.content.type != "text" -> FilePreviewUnavailable(preview.node, modifier)
        isWorkspaceMarkdownFile(preview.node.name) && mode == FileViewMode.PREVIEW -> {
            WorkspaceMarkdownPreview(
                markdown = preview.content.content,
                wordWrap = wordWrap,
                modifier = modifier,
            )
        }
        else -> WorkspaceSourcePreview(preview, wordWrap, modifier)
    }
    }
}

@Composable
private fun WorkspaceSourcePreview(preview: WorkspaceFilePreview, wordWrap: Boolean, modifier: Modifier) {
            val language = remember(preview.node.name) { workspaceSyntaxLanguage(preview.node.name) }
            val darkMode = MaterialTheme.colorScheme.surface.luminance() < 0.5f
            val text = remember(preview.content.content, language, darkMode) {
                if (language == null || preview.content.content.length > MAX_HIGHLIGHTED_FILE_CHARS) {
                    AnnotatedString(preview.content.content)
                } else {
                    buildSafeHighlightedAnnotatedString(
                        code = preview.content.content,
                        language = language,
                        highlightsBuilder = Highlights.Builder().theme(SyntaxThemes.default(darkMode)),
                    )
                }
            }
            val vertical = rememberScrollState()
            val selectionColor = MaterialTheme.colorScheme.primaryContainer
            val selectedText = remember(text, preview.line, preview.endLine, selectionColor) {
                val line = preview.line
                if (line == null) text else AnnotatedString.Builder(text).apply {
                    val start = workspaceLineOffset(text.text, line)
                    val end = workspaceLineOffset(text.text, ((preview.endLine ?: line).toLong() + 1)
                        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    if (end > start) addStyle(SpanStyle(background = selectionColor), start, end)
                }.toAnnotatedString()
            }
            var textLayout by remember(preview.node.path) { mutableStateOf<TextLayoutResult?>(null) }
            LaunchedEffect(preview.node.path, preview.line, textLayout?.lineCount) {
                val layout = textLayout ?: return@LaunchedEffect
                val line = preview.line ?: return@LaunchedEffect
                val offset = workspaceLineOffset(preview.content.content, line)
                val visualLine = layout.getLineForOffset(offset)
                vertical.scrollTo(layout.getLineTop(visualLine).toInt())
            }
            Box(
                modifier = modifier
                    .verticalScroll(vertical)
                    .then(
                        if (wordWrap) Modifier else Modifier.horizontalScroll(rememberScrollState()),
                    )
                    .padding(12.dp),
            ) {
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(
                        text = selectedText,
                        onTextLayout = { textLayout = it },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        softWrap = wordWrap,
                        modifier = if (wordWrap) Modifier.fillMaxWidth() else Modifier,
                    )
                }
            }
}

@Composable
private fun WorkspaceMarkdownPreview(
    markdown: String,
    wordWrap: Boolean,
    modifier: Modifier = Modifier,
) {
    val components = remember {
        markdownComponents(
            codeBlock = safeHighlightedCodeBlock,
            codeFence = safeHighlightedCodeFence,
            heading1 = workspaceMarkdownHeading({ h1 }),
            heading2 = workspaceMarkdownHeading({ h2 }),
            heading3 = workspaceMarkdownHeading({ h3 }),
            heading4 = workspaceMarkdownHeading({ h4 }),
            heading5 = workspaceMarkdownHeading({ h5 }),
            heading6 = workspaceMarkdownHeading({ h6 }),
            setextHeading1 = workspaceMarkdownHeading({ h1 }, MarkdownTokenTypes.SETEXT_CONTENT),
            setextHeading2 = workspaceMarkdownHeading({ h2 }, MarkdownTokenTypes.SETEXT_CONTENT),
            table = horizontallyScrollableMarkdownTable,
        )
    }
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 24.sp)
    val typography = markdownTypography(
        h1 = MaterialTheme.typography.headlineMedium.copy(
            fontSize = 28.sp,
            lineHeight = 36.sp,
            fontWeight = FontWeight.Bold,
        ),
        h2 = MaterialTheme.typography.headlineSmall.copy(
            fontSize = 24.sp,
            lineHeight = 32.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        h3 = MaterialTheme.typography.titleLarge.copy(
            fontSize = 21.sp,
            lineHeight = 28.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        h4 = MaterialTheme.typography.titleMedium.copy(
            fontSize = 18.sp,
            lineHeight = 26.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        h5 = MaterialTheme.typography.titleSmall.copy(
            fontSize = 16.sp,
            lineHeight = 24.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        h6 = MaterialTheme.typography.labelLarge.copy(
            fontSize = 14.sp,
            lineHeight = 22.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        text = bodyStyle,
        code = MaterialTheme.typography.bodyMedium.copy(
            fontFamily = FontFamily.Monospace,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        ),
        inlineCode = bodyStyle.copy(fontFamily = FontFamily.Monospace),
        quote = bodyStyle.copy(fontStyle = FontStyle.Italic),
        paragraph = bodyStyle,
        ordered = bodyStyle,
        bullet = bodyStyle,
        list = bodyStyle,
        link = bodyStyle.copy(fontWeight = FontWeight.Medium),
    )
    CompositionLocalProvider(LocalCodeWordWrap provides wordWrap) {
        Box(
            modifier = modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            androidx.compose.foundation.text.selection.SelectionContainer {
                Markdown(
                    content = markdown,
                    annotator = dev.minios.ocremote.ui.components.rememberInteractiveMarkdownLinks(),
                    components = components,
                    typography = typography,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private fun workspaceMarkdownHeading(
    style: MarkdownTypography.() -> androidx.compose.ui.text.TextStyle,
    contentChildType: IElementType = MarkdownTokenTypes.ATX_CONTENT,
): MarkdownComponent = { model ->
    val headingStyle = style(model.typography)
    val headingTypography = model.typography.withInlineCodeSize(headingStyle)
    CompositionLocalProvider(LocalMarkdownTypography provides headingTypography) {
        MarkdownHeader(
            content = model.content,
            node = model.node,
            style = headingStyle,
            contentChildType = contentChildType,
        )
    }
}

private fun MarkdownTypography.withInlineCodeSize(
    headingStyle: androidx.compose.ui.text.TextStyle,
): MarkdownTypography = DefaultMarkdownTypography(
    h1 = h1,
    h2 = h2,
    h3 = h3,
    h4 = h4,
    h5 = h5,
    h6 = h6,
    text = text,
    code = code,
    inlineCode = inlineCode.copy(
        fontSize = headingStyle.fontSize,
        lineHeight = headingStyle.lineHeight,
        fontWeight = headingStyle.fontWeight,
    ),
    quote = quote,
    paragraph = paragraph,
    ordered = ordered,
    bullet = bullet,
    list = list,
    link = link,
)

internal fun workspaceFileIcon(kind: WorkspaceFileKind): ImageVector = when (kind) {
    WorkspaceFileKind.Directory -> Lucide.Folder
    WorkspaceFileKind.Code -> Lucide.Code
    WorkspaceFileKind.Config -> Lucide.Settings
    WorkspaceFileKind.Image -> Lucide.Image
    WorkspaceFileKind.Document -> Lucide.FileText
    WorkspaceFileKind.Pdf -> Lucide.FileType
    WorkspaceFileKind.Archive -> Lucide.Archive
    WorkspaceFileKind.Audio -> Lucide.FileAudio
    WorkspaceFileKind.Video -> Lucide.FileVideo
    WorkspaceFileKind.Table -> Lucide.Table
    WorkspaceFileKind.Generic -> Lucide.File
}

@Composable
internal fun workspaceFileIconColor(kind: WorkspaceFileKind): Color {
    val colors = MaterialTheme.colorScheme
    return when (kind) {
        WorkspaceFileKind.Directory, WorkspaceFileKind.Image, WorkspaceFileKind.Table -> colors.primary
        WorkspaceFileKind.Code, WorkspaceFileKind.Audio, WorkspaceFileKind.Video -> colors.tertiary
        WorkspaceFileKind.Config, WorkspaceFileKind.Archive -> colors.secondary
        WorkspaceFileKind.Pdf -> colors.error
        WorkspaceFileKind.Document, WorkspaceFileKind.Generic -> colors.onSurfaceVariant
    }
}

private const val MAX_HIGHLIGHTED_FILE_CHARS = 500_000

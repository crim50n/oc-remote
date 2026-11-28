package dev.minios.ocremote.ui.screens.files
import kotlinx.coroutines.ensureActive

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.api.FileContent
import dev.minios.ocremote.data.api.FileNode
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.parseServerFileLink
import dev.minios.ocremote.data.api.resolveServerPath
import dev.minios.ocremote.data.api.serverFileRequest
import dev.minios.ocremote.data.api.WorkspaceFileCapabilities
import dev.minios.ocremote.data.api.WorkspaceVcsChange
import dev.minios.ocremote.data.api.WorkspaceDiffMode
import dev.minios.ocremote.data.api.SearchMatch
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.additionalApiFeatureGate
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLConnection
import java.util.Base64

data class WorkspaceFilePreview(
    val node: FileNode,
    val content: FileContent,
    val line: Int? = null,
    val endLine: Int? = null,
    val requiresDownload: Boolean = false,
    val editContext: WorkspaceFileEditContext? = null,
    val navigationVersion: Int = 0,
)

data class WorkspaceFilesUiState(
    val directory: String = "",
    val currentPath: String = "",
    val entries: List<FileNode> = emptyList(),
    val preview: WorkspaceFilePreview? = null,
    val isLoading: Boolean = true,
    val error: String? = null,
    val availability: dev.minios.ocremote.domain.model.FeatureAvailability? = null,
    val searchQuery: String = "",
    val capabilities: WorkspaceFileCapabilities = WorkspaceFileCapabilities(),
    val transfer: WorkspaceTransfer? = null,
    val downloaded: DownloadedWorkspaceFile? = null,
    val transferOutcome: dev.minios.ocremote.domain.model.FileTransfer? = null,
    val searchContents: Boolean = false,
    val matches: List<SearchMatch> = emptyList(),
    val gitStatuses: List<WorkspaceVcsChange>? = null,
    val gitMode: WorkspaceDiffMode = WorkspaceDiffMode.WORKING,
    val gitBase: String? = null,
    val gitInferredBase: String? = null,
    val gitBranches: List<String> = emptyList(),
    val gitBaseError: String? = null,
    val gitDiffPath: String? = null,
    val gitDiff: WorkspaceVcsChange? = null,
    val gitDiffLoading: Boolean = false,
    val gitDiffError: String? = null,
    val fileChanged: Boolean = false,
    val listedDirectoryPath: String? = null,
) {
    internal val folderBreadcrumbs: List<WorkspaceFolderBreadcrumb>
        get() = workspaceFolderBreadcrumbs(directory, listedDirectoryPath?.takeIf { it == currentPath })
}

internal enum class WorkspaceFileKind {
    Directory,
    Code,
    Config,
    Image,
    Document,
    Pdf,
    Archive,
    Audio,
    Video,
    Table,
    Generic,
}

internal fun workspaceFileKind(node: FileNode): WorkspaceFileKind {
    if (node.type == "directory") return WorkspaceFileKind.Directory
    val name = node.name.lowercase()
    val extension = name.substringAfterLast('.', "")
    return when {
        extension in CODE_EXTENSIONS -> WorkspaceFileKind.Code
        extension in CONFIG_EXTENSIONS || name in CONFIG_FILENAMES -> WorkspaceFileKind.Config
        extension in IMAGE_EXTENSIONS -> WorkspaceFileKind.Image
        extension == "pdf" -> WorkspaceFileKind.Pdf
        extension in ARCHIVE_EXTENSIONS -> WorkspaceFileKind.Archive
        extension in AUDIO_EXTENSIONS -> WorkspaceFileKind.Audio
        extension in VIDEO_EXTENSIONS -> WorkspaceFileKind.Video
        extension in TABLE_EXTENSIONS -> WorkspaceFileKind.Table
        extension in DOCUMENT_EXTENSIONS -> WorkspaceFileKind.Document
        else -> WorkspaceFileKind.Generic
    }
}

internal fun workspaceSyntaxLanguage(filename: String): String? {
    return when (filename.lowercase().substringAfterLast('.', "")) {
        "kt", "kts" -> "kotlin"
        "java" -> "java"
        "js", "jsx", "mjs", "cjs" -> "javascript"
        "ts", "tsx" -> "typescript"
        "py" -> "python"
        "rb" -> "ruby"
        "go" -> "go"
        "rs" -> "rust"
        "c", "h" -> "c"
        "cpp", "cc", "cxx", "hpp" -> "cpp"
        "cs" -> "csharp"
        "swift" -> "swift"
        "sh", "bash", "zsh", "fish" -> "bash"
        "json", "jsonl" -> "json"
        "xml", "svg" -> "xml"
        "html", "htm" -> "html"
        "css", "scss", "sass", "less" -> "css"
        "yaml", "yml" -> "yaml"
        "sql" -> "sql"
        "md", "markdown" -> "markdown"
        else -> null
    }
}

internal fun isWorkspaceMarkdownFile(filename: String): Boolean =
    filename.substringAfterLast('.', "").lowercase() in setOf("md", "markdown")

internal fun workspaceLineOffset(text: String, line: Int): Int {
    var remaining = (line - 1).coerceAtLeast(0)
    if (remaining == 0) return 0
    text.forEachIndexed { index, char ->
        if (char == '\n' && --remaining == 0) return index + 1
    }
    return text.length
}

internal fun workspaceParentPath(path: String): String {
    val normalized = if (dev.minios.ocremote.data.api.isWindowsServerPath(path)) path.replace('\\', '/') else path
    val trimmed = normalized.trimEnd('/')
    val slash = trimmed.lastIndexOf('/')
    return when {
        normalized == "/" -> "/"
        Regex("^[A-Za-z]:/?$").matches(trimmed) -> trimmed.take(2) + "/"
        slash == 0 -> "/"
        slash == 2 && trimmed.getOrNull(1) == ':' -> trimmed.take(3)
        else -> trimmed.substringBeforeLast('/', "")
    }
}

/** Return a project-relative directory, or null when navigation would leave the project. */
internal fun workspaceRelativeDirectory(path: String, project: String): String? {
    if (project.isBlank()) return "".takeIf { path.isBlank() || path == "." }
    return try {
        val root = resolveServerPath(".", project).trimEnd('/')
        val target = resolveServerPath(path.ifEmpty { "." }, project).trimEnd('/')
        val windows = dev.minios.ocremote.data.api.isWindowsServerPath(project)
        when {
            target.equals(root, ignoreCase = windows) -> ""
            target.startsWith("$root/", ignoreCase = windows) -> target.substring(root.length + 1)
            else -> null
        }
    } catch (_: IllegalArgumentException) { null }
}

internal fun workspaceFileBytes(content: FileContent): ByteArray? {
    if (content.type == "binary" && content.content.isEmpty()) return null
    return runCatching {
        if (content.encoding == "base64") {
            Base64.getMimeDecoder().decode(content.content)
        } else {
            content.content.toByteArray(Charsets.UTF_8)
        }
    }.getOrNull()
}

internal fun workspaceFileMimeType(node: FileNode, content: FileContent): String {
    return workspaceMime(node.name, content.mimeType, content.type == "text")
}

@HiltViewModel(assistedFactory = WorkspaceFilesViewModel.Factory::class)
class WorkspaceFilesViewModel @AssistedInject constructor(
    savedStateHandle: SavedStateHandle,
    private val api: OpenCodeApi,
    private val settingsRepository: SettingsRepository,
    private val connectionStateRepository: ServerConnectionStateRepository,
    private val eventReducer: dev.minios.ocremote.data.repository.ServerEventStore,
    @ApplicationContext private val context: Context,
    private val globalTransfers: dev.minios.ocremote.data.repository.GlobalFileTransferManager,
    @Assisted server: ServerConfig,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): WorkspaceFilesViewModel
    }

    private val connection = ServerConnection.from(server.url, server.username, server.password)
    // This ViewModel's connection is immutable. Repository snapshot matching proves that an
    // ABA has returned to it; an opaque lifetime-local binding lets drafts recover without secrets.
    private val editEndpointIdentity = java.util.UUID.randomUUID().toString()
    private val directory = savedStateHandle.get<String>("directory").orEmpty()
    private val workspaceId = savedStateHandle.get<String>("workspaceId")?.takeIf { it.isNotBlank() }
    val patchDirectory: String get() = directory
    val patchWorkspace: String? get() = workspaceId
    val openedFromChatLink = !savedStateHandle.get<String>("filePath").isNullOrBlank()
    private var initialLink = savedStateHandle.get<String>("filePath").orEmpty().takeIf { it.isNotBlank() }
    private var requestedFile: FileNode? = null
    private var requestedLink: String? = null
    private var requestedLinkBase: String? = null
    private var browseBoundary = directory
    private val linkResolver = WorkspaceLinkResolver(api, connection, directory, workspaceId)
    private var requestedLine: Int? = null
    private var requestedEndLine: Int? = null
    private data class PreviewNavigation(
        val node: FileNode,
        val line: Int?,
        val endLine: Int?,
        val boundary: String,
    )
    private val fileBackStack = ArrayDeque<PreviewNavigation>()
    private data class SearchOrigin(
        val path: String,
        val boundary: String,
        val listedPath: String?,
        val entries: List<FileNode>,
    )
    private var searchOrigin: SearchOrigin? = null
    private val serverId = server.id
    private val _uiState = MutableStateFlow(WorkspaceFilesUiState(directory = directory))
    val uiState = _uiState.asStateFlow()
    private val _saveResults = MutableSharedFlow<WorkspaceFileEvent>(extraBufferCapacity = 1)
    val saveResults = _saveResults.asSharedFlow()
    val wordWrap = settingsRepository.codeWordWrap.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false,
    )
    private var loadJob: Job? = null
    val transferOwnerId: String = savedStateHandle.get<String>("transferOwnerId")
        ?: java.util.UUID.randomUUID().toString().also { savedStateHandle["transferOwnerId"] = it }
    private var latestTransferId: String? = null
    private var pendingRetryId: String? = null
    private data class TransferPublication(
        val path: String,
        val directoryPath: String,
        val navigation: Int,
        val fileRevision: Long,
        val editContext: WorkspaceFileEditContext?,
        val share: Boolean?,
        val remote: Boolean,
    )
    private val transferPublications = mutableMapOf<String, TransferPublication>()
    private val publishedTransferAttempts = mutableMapOf<String, Int>()
    private var pendingDownload: WorkspaceFilePreview? = null
    private var watchJob: Job? = null
    private var fileChangeRevision = 0L
    private var visible = false
    private var directoryRefreshJob: Job? = null
    private var navigationVersion = 0
    private var directoryRefreshVersion = 0

    private val fileEditor = WorkspaceFileEditorController(
        scope = viewModelScope,
        currentContext = ::currentEditContext,
        currentPreview = ::currentEditPreview,
        writable = { _uiState.value.capabilities.write },
        write = { target, text ->
            val remote = globalTransfers.captureScope(target.location.serverId, connection, target.location.directory,
                target.location.workspaceId) ?: error("Original server is unavailable")
            globalTransfers.writeText(remote, target.path, text)
        },
        publishSavedPreview = { submission ->
            // The controller checked both navigation generation and configuration/connection epochs.
            // Update the current preview, never republish a captured preview from another navigation.
            _uiState.update { state ->
                val preview = state.preview ?: return@update state
                state.copy(preview = preview.copy(content = preview.content.copy(
                    content = submission.text, encoding = null,
                )), downloaded = null)
            }
        },
        logFailure = { Log.e(TAG, "Failed to write server file", it) },
    )
    val editorState = fileEditor.state

    private fun currentEditContext(): WorkspaceFileEditContext? {
        val snapshot = connectionStateRepository.connectionSnapshot(serverId, connection)
        if (!snapshot.connected || !snapshot.matchesConfiguration) return null
        return WorkspaceFileEditContext(
            WorkspaceFileEditLocation(serverId, snapshot.configurationRevision, directory, workspaceId, editEndpointIdentity),
            snapshot.connectionRevision,
        )
    }

    private fun currentEditPreview(): WorkspaceFileEditPreview? {
        val state = _uiState.value
        val preview = state.preview ?: return null
        val capturedContext = preview.editContext ?: return null
        if (state.isLoading || state.error != null || preview.content.type != "text" ||
            preview.navigationVersion != navigationVersion || capturedContext != currentEditContext()) return null
        val text = workspaceFileBytes(preview.content)?.toString(Charsets.UTF_8) ?: return null
        if (text.length > 1_000_000 || workspaceFileMimeType(preview.node, preview.content).startsWith("image/")) return null
        return WorkspaceFileEditPreview(
            WorkspaceFileEditTarget(capturedContext.location, resolveServerPath(preview.node.path, directory)),
            preview.navigationVersion, preview.node.name, text,
        )
    }

    private fun canPublishFileRead(version: Int, capturedContext: WorkspaceFileEditContext?): Boolean {
        if (version != navigationVersion) return false
        if (capturedContext != null && capturedContext == currentEditContext()) return true
        // A conflated configuration ABA need not trigger the existing connectivity collector.
        // End this obsolete read explicitly so the user can retry instead of leaving a spinner.
        _uiState.update { it.copy(isLoading = false,
            error = context.getString(dev.minios.ocremote.R.string.workspace_load_failed), availability = null) }
        return false
    }

    fun openEditor() = fileEditor.open()
    fun closeEditor() = fileEditor.close()
    fun recoverEditorDraft(sourceId: Long, editorId: Long) = fileEditor.recoverDraft(sourceId, editorId)
    fun editText(draftId: Long, text: String) = fileEditor.edit(draftId, text)
    fun closeSavedEditor() = fileEditor.closeSavedEditor()
    fun saveText() = fileEditor.save()

    val patchController = WorkspacePatchController(
        scope = viewModelScope,
        connected = ::isServerConnected,
        configurationRevision = { connectionStateRepository.configurationRevision(serverId) },
        load = { api.workspaceRawPatch(connection, directory, workspaceId) },
        apply = { api.applyWorkspacePatch(connection, directory, workspaceId, it) },
        refresh = ::refreshAfterPatch,
        canOpen = settingsRepository.additionalApiFeatureGate(viewModelScope, connection, AdditionalApiFeature.RAW_PATCH),
    )

    fun importPatch(ticket: Long, uri: Uri) = patchController.importPatch(ticket) {
        context.contentResolver.openInputStream(uri) ?: error("Unable to open patch source")
    }

    fun exportPatch(ticket: Long, uri: Uri) = patchController.exportPatch(ticket) {
        context.contentResolver.openOutputStream(uri, "wt") ?: error("Unable to open patch destination")
    }

    private fun refreshAfterPatch() {
        fileEditor.close()
        navigationVersion++
        directoryRefreshVersion++
        loadJob?.cancel()
        watchJob?.cancel()
        fileChangeRevision++
        requestedFile = null
        fileBackStack.clear()
        searchOrigin = null
        thumbnails.evictAll()
        requestedLink = null
        gitDiffCache = null
        val snapshot = _uiState.value
        val version = navigationVersion
        val revision = connectionStateRepository.configurationRevision(serverId)
        _uiState.update { it.copy(preview = null, downloaded = null, transferOutcome = null,
            gitDiff = null, gitDiffPath = null, gitDiffError = null, gitDiffLoading = false, isLoading = true,
            searchQuery = "", matches = emptyList(), fileChanged = false) }
        loadJob = viewModelScope.launch {
            try {
                val entries = linkResolver.list(snapshot.currentPath)
                val statuses = api.workspaceVcsStatus(connection, directory, workspaceId)
                ensureActive()
                if (version == navigationVersion && revision == connectionStateRepository.configurationRevision(serverId) &&
                    isServerConnected()) {
                    _uiState.update { it.copy(entries = entries, listedDirectoryPath = snapshot.currentPath,
                        gitStatuses = statuses.takeIf { snapshot.gitStatuses != null },
                        gitMode = WorkspaceDiffMode.WORKING, isLoading = false, error = null, availability = null) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "Failed to refresh files after patch application", IllegalStateException(e.javaClass.simpleName))
                if (version == navigationVersion) _uiState.update { it.copy(isLoading = false,
                    error = context.getString(dev.minios.ocremote.R.string.workspace_patch_refresh_failed),
                    availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            } finally {
                if (version == navigationVersion) _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun setVisible(value: Boolean) {
        if (visible == value) return
        visible = value
        if (!value) {
            patchController.cancel()
        }
        directoryRefreshJob?.cancel()
        if (value) requestedFile?.let(::watchFile)
        if (value) directoryRefreshJob = viewModelScope.launch {
            while (visible) {
                refreshDirectorySilently()
                kotlinx.coroutines.delay(5000)
            }
        }
    }

    private suspend fun refreshDirectorySilently() {
        val state = _uiState.value
        if (!visible || state.isLoading || requestedFile != null || state.preview != null || state.gitStatuses != null ||
            state.searchQuery.isNotBlank() || state.transfer != null || !isServerConnected()) return
        val version = navigationVersion
        val refreshVersion = ++directoryRefreshVersion
        try {
            val capturedContext = currentEditContext()
            val entries = linkResolver.list(state.currentPath)
            if (visible && version == navigationVersion && refreshVersion == directoryRefreshVersion && requestedFile == null &&
                capturedContext != null && capturedContext == currentEditContext()) {
                _uiState.update { it.copy(entries = entries, listedDirectoryPath = state.currentPath) }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Log.e(TAG, "Unable to refresh visible directory", e) }
    }

    private fun watchFile(node: FileNode) {
        watchJob?.cancel()
        watchJob = viewModelScope.launch { ensureWatch(node) }
    }

    private suspend fun ensureWatch(node: FileNode) {
        // Watches are shared at the server location, not owned by this screen. Renew its 24h
        // lease when opened/reconnected; do not unwatch on close and disrupt another client.
        if (!visible || !_uiState.value.capabilities.rawDownload || !isServerConnected()) return
        try {
            if (kotlinx.coroutines.withTimeoutOrNull(5_000) { api.watchFile(connection, node.path, directory) } == null) {
                Log.w(TAG, "File watch registration timed out")
            }
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Log.e(TAG, "Unable to register file watch", e) }
    }
    val gridView = settingsRepository.workspaceGrid.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    fun setGridView(enabled: Boolean) { viewModelScope.launch { settingsRepository.setWorkspaceGrid(enabled) } }
    private val thumbnailSlots = kotlinx.coroutines.sync.Semaphore(2)
    private val thumbnails = object : android.util.LruCache<String, android.graphics.Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
    }

    suspend fun thumbnail(node: FileNode): android.graphics.Bitmap? {
        if (workspaceFileKind(node) != WorkspaceFileKind.Image || node.size?.let { it > 1_048_576L } == true) return null
        val key = "${node.path}:${node.modified}"
        thumbnails.get(key)?.let { return it }
        if (!isServerConnected()) return null
        thumbnailSlots.acquire()
        try {
            thumbnails.get(key)?.let { return it }
            return withContext(Dispatchers.IO) {
                val content = api.readFile(connection, node.path, directory, maxResponseBytes = 1_048_576, workspaceId = workspaceId)
                val bytes = workspaceFileBytes(content) ?: return@withContext null
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 384) sample *= 2
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })?.also { thumbnails.put(key, it) }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Log.d(TAG, "Thumbnail unavailable for file: ${e.javaClass.simpleName}"); return null }
        finally { thumbnailSlots.release() }
    }

    init {
        viewModelScope.launch {
            globalTransfers.transfers.collect { items ->
                val retainedIds = items.filter { it.ownerId == transferOwnerId }.mapTo(mutableSetOf()) { it.id }
                transferPublications.keys.retainAll(retainedIds)
                publishedTransferAttempts.keys.retainAll(retainedIds)
                val item = items.lastOrNull { it.ownerId == transferOwnerId }
                latestTransferId = item?.id
                val file = item?.file
                _uiState.update { state -> state.copy(
                    transfer = item?.takeIf { it.active }?.file?.let {
                        WorkspaceTransfer(it.name, it.bytes, it.total,
                            uploading = it.kind == dev.minios.ocremote.domain.model.TransferKind.UPLOAD)
                    },
                    transferOutcome = item?.takeIf { it.status == dev.minios.ocremote.domain.model.GlobalTransferStatus.COMPLETED ||
                        it.status == dev.minios.ocremote.domain.model.GlobalTransferStatus.FAILED }?.file,
                ) }
                if (item?.status == dev.minios.ocremote.domain.model.GlobalTransferStatus.COMPLETED &&
                    publishedTransferAttempts[item.id] != item.attempt) {
                    publishedTransferAttempts[item.id] = item.attempt
                    val publication = transferPublications[item.id] ?: return@collect
                    if (publication.remote && (publication.editContext == null || publication.editContext != currentEditContext())) return@collect
                    if (file?.kind == dev.minios.ocremote.domain.model.TransferKind.UPLOAD) {
                        if (publication.navigation == navigationVersion && publication.directoryPath == _uiState.value.currentPath) {
                            loadDirectory(publication.directoryPath)
                        }
                    } else if (file?.uri != null) {
                        val downloaded = DownloadedWorkspaceFile(file.uri, file.mime ?: "application/octet-stream", file.name, publication.path)
                        if (publication.fileRevision == fileChangeRevision && _uiState.value.preview?.node?.path == publication.path) {
                            _uiState.update { it.copy(downloaded = downloaded) }
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            eventReducer.fileChanges.collect { change ->
                val node = requestedFile
                if (node == null) {
                    val state = _uiState.value
                    if (change.serverId == serverId && change.file.isNotBlank() && change.directory.isNotBlank()) {
                        val parent = runCatching { serverFileRequest(change.file, change.directory).directory }.getOrNull()
                        if (parent != null && dev.minios.ocremote.domain.model.sameWorktreeDirectory(parent,
                                resolveServerPath(state.currentPath.ifEmpty { "." }, directory))) {
                            thumbnails.evictAll()
                            refreshDirectorySilently()
                        }
                    }
                    return@collect
                }
                if (change.serverId == serverId && dev.minios.ocremote.data.api.sameServerFile(
                        node.path, directory, change.file, change.directory)) {
                    fileChangeRevision++
                    thumbnails.evictAll()
                    _uiState.update { it.copy(fileChanged = true, downloaded = null, transferOutcome = null) }
                }
            }
        }
        viewModelScope.launch {
            connectionStateRepository.connectedServerIdsFor(connection)
                .map { serverId in it }
                .distinctUntilChanged()
                .collect { connected ->
                    patchController.connectionChanged()
                    if (connected) {
                        try {
                            val capabilities = api.fileCapabilities(connection, workspaceId)
                            _uiState.update { it.copy(capabilities = capabilities) }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            Log.e(TAG, "Failed to load filesystem capabilities", e)
                            val availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)
                            if (availability?.allowsActions == false) {
                                _uiState.update { it.copy(isLoading = false, error = e.message, availability = availability) }
                                return@collect
                            }
                        }
                        val link = initialLink
                        if (link != null) { initialLink = null; openLink(link) }
                        else if (requestedLink != null) openLink(requestedLink!!, requestedLinkBase)
                        else if (requestedFile != null) open(requestedFile!!, requestedLine, requestedEndLine)
                        else loadDirectory(_uiState.value.currentPath)
                    } else {
                        loadJob?.cancel()
                        _uiState.update { it.copy(isLoading = false, error = null) }
                    }
                }
        }
    }

    private fun isServerConnected(): Boolean = serverId in connectionStateRepository.connectedServerIdsFor(connection).value

    fun loadDirectory(path: String) { navigateDirectory(path) }

    internal fun browseBreadcrumb(relativePath: String): Boolean {
        val state = _uiState.value
        if (state.preview != null || state.gitStatuses != null ||
            state.folderBreadcrumbs.dropLast(1).none { it.relativePath == relativePath }) return false
        return navigateDirectory(relativePath)
    }

    private fun navigateDirectory(path: String): Boolean {
        if (!isServerConnected()) return false
        val absolute = resolveServerPath(path.ifEmpty { "." }, directory)
        if (workspaceRelativeDirectory(absolute, browseBoundary) == null) return false
        val relative = workspaceRelativeDirectory(absolute, directory) ?: absolute
        fileEditor.close()
        navigationVersion++
        val version = navigationVersion
        val editContext = currentEditContext()
        loadJob?.cancel()
        requestedFile = null
        requestedLink = null
        fileBackStack.clear()
        searchOrigin = null
        loadJob = viewModelScope.launch {
            _uiState.update {
                val sameListing = it.listedDirectoryPath == relative
                it.copy(
                    currentPath = relative,
                    listedDirectoryPath = it.listedDirectoryPath?.takeIf { sameListing },
                    entries = if (sameListing && it.searchQuery.isBlank()) it.entries else emptyList(),
                    preview = null,
                    isLoading = true,
                    error = null,
                    availability = null,
                    searchQuery = "",
                    matches = emptyList(),
                    gitStatuses = null,
                )
            }
            try {
                val entries = linkResolver.list(relative)
                ensureActive()
                if (!canPublishFileRead(version, editContext)) return@launch
                _uiState.update { it.copy(entries = entries, listedDirectoryPath = relative, isLoading = false) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!canPublishFileRead(version, editContext)) return@launch
                Log.e(TAG, "Failed to list workspace directory", e)
                _uiState.update { it.copy(isLoading = false, error = e.message, availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            }
        }
        return true
    }

    fun searchFiles(query: String) {
        if (!isServerConnected()) return
        if (query.isBlank()) { dismissSearch(); return }
        fileEditor.close()
        navigationVersion++
        val version = navigationVersion
        loadJob?.cancel()
        requestedFile = null
        // Search is project-scoped even when started from an explicitly opened external folder.
        if (searchOrigin == null) {
            val state = _uiState.value
            searchOrigin = SearchOrigin(state.currentPath, browseBoundary, state.listedDirectoryPath, state.entries)
        }
        browseBoundary = directory
        fileBackStack.clear()
        _uiState.update {
            val path = workspaceRelativeDirectory(it.currentPath, directory) ?: ""
            it.copy(
                currentPath = path,
                listedDirectoryPath = it.listedDirectoryPath?.takeIf { listed -> listed == path },
                entries = if (path == it.currentPath) it.entries else emptyList(),
                searchQuery = query,
                preview = null,
                isLoading = true,
                error = null,
                availability = null,
                gitStatuses = null,
            )
        }
        requestedLink = null
        loadJob = viewModelScope.launch {
            try {
                kotlinx.coroutines.delay(250)
                if (_uiState.value.searchContents && _uiState.value.capabilities.textSearch) {
                    val matches = api.searchText(connection, query, directory, workspaceId)
                    ensureActive()
                    if (version != navigationVersion) return@launch
                    _uiState.update { it.copy(matches = matches, entries = emptyList(), isLoading = false) }
                    return@launch
                }
                val paths = api.findFiles(connection, query, type = "file", directory = directory, limit = 100, workspaceId = workspaceId)
                ensureActive()
                if (version != navigationVersion) return@launch
                _uiState.update { it.copy(entries = paths.distinct().map { path ->
                    FileNode(path.replace('\\', '/').substringAfterLast('/'), path, "file")
                }, isLoading = false) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ensureActive()
                if (version != navigationVersion) return@launch
                Log.e(TAG, "Failed to search workspace files", e)
                _uiState.update { it.copy(isLoading = false, error = e.message, availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            }
        }
    }

    internal fun dismissSearch() {
        val origin = searchOrigin ?: return
        navigationVersion++
        loadJob?.cancel()
        requestedFile = null
        requestedLink = null
        restoreSearchOrigin(origin)
        navigateDirectory(origin.path)
    }

    private fun restoreSearchOrigin(origin: SearchOrigin) {
        searchOrigin = null
        browseBoundary = origin.boundary
        // Restore the folder before another load so its cached listing survives a disconnect.
        _uiState.update {
            it.copy(
                currentPath = origin.path,
                listedDirectoryPath = origin.listedPath,
                entries = origin.entries,
                preview = null,
                searchQuery = "",
                matches = emptyList(),
                error = null,
                availability = null,
                isLoading = false,
            )
        }
    }

    private fun directoryParent() = workspaceDirectoryParent(_uiState.value.currentPath, directory, browseBoundary)

    internal fun canBrowseDirectoryParent(): Boolean = directoryParent() != null

    fun browseParent() {
        val file = _uiState.value.preview?.node
        if (file != null) {
            val parent = serverFileRequest(file.path, directory).directory
            fileBackStack.clear()
            loadDirectory(parent)
            return
        }
        directoryParent()?.let(::loadDirectory)
    }

    fun open(node: FileNode, line: Int? = null, endLine: Int? = null) {
        if (!isServerConnected()) return
        if (node.type == "directory") {
            loadDirectory(node.path)
            return
        }
        val parent = serverFileRequest(node.path, directory).directory
        val boundary = when {
            workspaceRelativeDirectory(parent, directory) != null -> directory
            workspaceRelativeDirectory(parent, browseBoundary) != null -> browseBoundary
            else -> parent
        }
        openPreview(node, line, endLine, boundary)
    }

    private fun openPreview(node: FileNode, line: Int?, endLine: Int?, boundary: String): Boolean {
        if (!isServerConnected()) return false
        browseBoundary = boundary
        fileEditor.close()
        navigationVersion++
        val version = navigationVersion
        val editContext = currentEditContext()
        loadJob?.cancel()
        requestedFile = node
        requestedLink = null
        requestedLine = line
        requestedEndLine = endLine
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, availability = null) }
            val revision = fileChangeRevision
            try {
                ensureWatch(node)
                val content = if (node.name.endsWith(".apk", ignoreCase = true)) {
                    FileContent("binary", "", mimeType = workspaceMime(node.name))
                } else api.readFile(connection, node.path, directory, workspaceId = workspaceId)
                ensureActive()
                if (!canPublishFileRead(version, editContext)) return@launch
                _uiState.update {
                    it.copy(preview = WorkspaceFilePreview(node, content, line, endLine,
                        requiresDownload = node.name.endsWith(".apk", ignoreCase = true),
                        editContext = editContext, navigationVersion = version), isLoading = false,
                        fileChanged = fileChangeRevision != revision)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!canPublishFileRead(version, editContext)) return@launch
                if (e is dev.minios.ocremote.data.api.V2ResponseLimitException) {
                    _uiState.update { it.copy(preview = WorkspaceFilePreview(node, FileContent("binary", ""), line, endLine,
                        requiresDownload = true), isLoading = false, fileChanged = fileChangeRevision != revision) }
                    return@launch
                }
                Log.e(TAG, "Failed to read workspace file", e)
                _uiState.update { it.copy(isLoading = false, error = e.message, availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            }
        }
        return true
    }

    fun openLink(href: String) = openLink(href, null)

    private fun openLink(href: String, retryBase: String?) {
        val link = parseServerFileLink(href) ?: return
        if (currentEditContext() == null) return
        val preview = _uiState.value.preview
        val previousBoundary = browseBoundary
        val base = retryBase ?: preview?.node?.path?.let { serverFileRequest(it, directory).directory }
            ?: resolveServerPath(_uiState.value.currentPath.ifEmpty { "." }, directory)
        fileEditor.close()
        navigationVersion++
        val version = navigationVersion
        val editContext = currentEditContext()
        loadJob?.cancel()
        watchJob?.cancel()
        requestedFile = null
        requestedLink = href
        requestedLinkBase = base
        _uiState.update { it.copy(preview = null, isLoading = true, error = null, availability = null) }
        loadJob = viewModelScope.launch {
            try {
                val node = linkResolver.resolve(link, base, browseBoundary)
                ensureActive()
                if (!canPublishFileRead(version, editContext)) return@launch
                if (node.type == "directory") {
                    val absolute = resolveServerPath(node.path, directory)
                    browseBoundary = if (workspaceRelativeDirectory(absolute, directory) != null) directory else absolute
                    loadDirectory(node.path)
                } else {
                    val parent = serverFileRequest(node.path, directory).directory
                    browseBoundary = if (workspaceRelativeDirectory(parent, directory) != null) directory else parent
                    if (preview != null) {
                        fileBackStack.addLast(PreviewNavigation(preview.node, preview.line, preview.endLine, previousBoundary))
                        if (fileBackStack.size > 20) fileBackStack.removeFirst()
                    }
                    openPreview(node, link.line, link.endLine, browseBoundary)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!canPublishFileRead(version, editContext)) return@launch
                Log.e(TAG, "Failed to resolve workspace link", e)
                _uiState.update { it.copy(isLoading = false, error = e.message,
                    availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            }
        }
    }

    fun navigateUp(): Boolean {
        val state = _uiState.value
        if (state.gitStatuses != null && state.preview == null) {
            loadJob?.cancel()
            if (state.gitDiffPath != null) {
                _uiState.update { it.copy(gitDiffPath = null, gitDiff = null, gitDiffError = null, gitDiffLoading = false) }
            } else if (isServerConnected()) {
                return navigateDirectory(state.currentPath)
            } else {
                _uiState.update { it.copy(gitStatuses = null, error = null, isLoading = false) }
            }
            return true
        }
        if (state.preview != null) {
            if (fileBackStack.isNotEmpty()) {
                val previous = fileBackStack.last()
                if (!openPreview(previous.node, previous.line, previous.endLine, previous.boundary)) return false
                fileBackStack.removeLast()
                return true
            }
            val parent = requestedFile?.path?.let { serverFileRequest(it, directory).directory }
            if (parent != null) return navigateDirectory(parent)
            _uiState.update { it.copy(preview = null, error = null) }
            fileEditor.close()
            navigationVersion++
            return true
        }
        return directoryParent()?.let(::navigateDirectory) ?: false
    }

    fun retry() {
        if (!isServerConnected()) return
        viewModelScope.launch {
            try {
                val capabilities = api.fileCapabilities(connection, workspaceId)
                _uiState.update { it.copy(capabilities = capabilities, availability = null, error = null) }
                val link = initialLink
                if (link != null) { initialLink = null; openLink(link) } else retryCurrentContent()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "Unable to refresh filesystem capabilities", e)
                _uiState.update { it.copy(isLoading = false, error = e.message, availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            }
        }
    }

    private fun retryCurrentContent() {
        requestedLink?.let { openLink(it, requestedLinkBase); return }
        val file = requestedFile
        if (file != null) open(file, requestedLine, requestedEndLine)
        else if (_uiState.value.gitStatuses != null) {
            val path = _uiState.value.gitDiffPath
            if (path != null) { gitDiffCache = null; openGitDiff(path) }
            else loadGitStatus(_uiState.value.gitMode)
        }
        else if (_uiState.value.searchQuery.isNotBlank()) searchFiles(_uiState.value.searchQuery)
        else loadDirectory(_uiState.value.currentPath)
    }

    fun setWordWrap(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setCodeWordWrap(enabled) }
    }

    fun savePreview(uri: Uri) {
        val retryId = pendingRetryId
        pendingRetryId = null
        if (retryId != null) { pendingDownload = null; globalTransfers.retry(retryId, uri); return }
        val preview = pendingDownload ?: _uiState.value.preview ?: return
        pendingDownload = null
        transfer(preview, uri, null)
    }

    fun prepareDownload(): WorkspaceDownloadDestination? {
        val preview = _uiState.value.preview ?: return null
        if (ownTransferActive()) return null
        pendingRetryId = null
        pendingDownload = preview
        return WorkspaceDownloadDestination(preview.node.name, workspaceFileMimeType(preview.node, preview.content))
    }

    fun retryFileTransfer(): WorkspaceDownloadDestination? {
        if (latestTransferId?.let(transferPublications::get)?.remote != false &&
            !isServerConnected()) return null
        val item = globalTransfers.transfers.value.lastOrNull { it.ownerId == transferOwnerId } ?: return null
        if (!item.canRetry) return null
        if (item.requiresDestination) {
            pendingRetryId = item.id
            pendingDownload = _uiState.value.preview
            return WorkspaceDownloadDestination(item.file.name, item.file.mime ?: "application/octet-stream")
        }
        globalTransfers.retry(item.id)
        return null
    }

    fun prepareUpload(uri: Uri) {
        if (!_uiState.value.capabilities.write) return
        viewModelScope.launch {
            try {
            val name = withContext(Dispatchers.IO) {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }.orEmpty().substringAfterLast('/').substringAfterLast('\\').ifBlank { "upload" }
            }
            _saveResults.emit(WorkspaceFileEvent.UploadDestination(uri.toString(),
                resolveServerPath(name, resolveServerPath(_uiState.value.currentPath.ifEmpty { "." }, directory))))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.e(TAG, "Failed to read upload source", e); _saveResults.emit(WorkspaceFileEvent.Error(e.message)) }
        }
    }

    fun upload(source: Uri, path: String) {
        if (!isServerConnected()) return
        if (!_uiState.value.capabilities.write || ownTransferActive() || path.isBlank()) return
        val remote = globalTransfers.captureScope(serverId, connection, directory, workspaceId) ?: return
        val id = globalTransfers.upload(transferOwnerId, remote, source, path) ?: run {
            _uiState.update { it.copy(error = context.getString(dev.minios.ocremote.R.string.global_transfers_not_started)) }
            return
        }
        latestTransferId = id
        transferPublications[id] = publication(path, null)
    }

    fun openExternally(share: Boolean = false) {
        val preview = _uiState.value.preview ?: return
        val downloaded = _uiState.value.downloaded?.takeIf { it.path == preview.node.path }
        if (downloaded != null) {
            viewModelScope.launch {
                if (globalTransfers.retainForSharing(Uri.parse(downloaded.uri))) {
                    globalTransfers.requestOpenUri(downloaded.uri, if (share)
                        dev.minios.ocremote.data.repository.FileOpenAction.SHARE else dev.minios.ocremote.data.repository.FileOpenAction.OPEN)
                } else {
                    _uiState.update { it.copy(downloaded = null) }
                    transfer(preview, null, share)
                }
            }
            return
        }
        transfer(preview, null, share)
    }

    fun editExternally() {
        if (!_uiState.value.capabilities.write) return
        val preview = _uiState.value.preview ?: return
        transfer(preview, null, null, edit = true)
    }

    private fun transfer(preview: WorkspaceFilePreview, destination: Uri?, share: Boolean?, edit: Boolean = false) {
        if (ownTransferActive()) return
        val raw = _uiState.value.capabilities.rawDownload || preview.requiresDownload
        val remote = globalTransfers.captureScope(serverId, connection, directory, workspaceId)
        if ((raw || edit) && remote == null) return
        val id = globalTransfers.download(transferOwnerId, remote, preview.node.name, preview.node.path, preview.content,
            raw, destination, when {
                edit -> dev.minios.ocremote.data.repository.FileOpenAction.EDIT
                share == true -> dev.minios.ocremote.data.repository.FileOpenAction.SHARE
                share == false -> dev.minios.ocremote.data.repository.FileOpenAction.OPEN
                else -> null
            }, allowEdit = _uiState.value.capabilities.write) ?: run {
            _uiState.update { it.copy(error = context.getString(dev.minios.ocremote.R.string.global_transfers_not_started)) }
            return
        }
        latestTransferId = id
        transferPublications[id] = publication(preview.node.path, share, raw)
    }

    private fun ownTransferActive() = globalTransfers.transfers.value.any { it.ownerId == transferOwnerId && it.active }

    private fun publication(path: String, share: Boolean?, remote: Boolean = true) = TransferPublication(path, _uiState.value.currentPath,
        navigationVersion, fileChangeRevision, currentEditContext(), share, remote)

    fun setContentSearch(enabled: Boolean) {
        if (!isServerConnected() || (enabled && !_uiState.value.capabilities.textSearch)) return
        _uiState.update { it.copy(searchContents = enabled, matches = emptyList()) }
        searchFiles(_uiState.value.searchQuery)
    }

    private var gitDiffCache: List<WorkspaceVcsChange>? = null

    fun setGitBase(base: String?) {
        if (!_uiState.value.capabilities.committedDiff) return
        _uiState.update { it.copy(gitBase = base?.trim()?.takeIf(String::isNotEmpty)) }
        loadGitStatus(_uiState.value.gitMode)
    }

    fun loadGitStatus(mode: WorkspaceDiffMode = WorkspaceDiffMode.WORKING) {
        if (!_uiState.value.capabilities.gitStatus || !isServerConnected()) return
        fileEditor.close()
        navigationVersion++
        loadJob?.cancel()
        gitDiffCache = null
        requestedFile = null
        requestedLink = null
        fileBackStack.clear()
        searchOrigin?.let(::restoreSearchOrigin)
        val base = _uiState.value.gitBase
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, preview = null, error = null, availability = null, searchQuery = "", matches = emptyList(),
                gitStatuses = emptyList(), gitMode = mode, gitDiffPath = null, gitDiff = null, gitDiffError = null, gitDiffLoading = false) }
            try {
                val statuses = if (mode == WorkspaceDiffMode.WORKING) api.workspaceVcsStatus(connection, directory, workspaceId)
                    else api.workspaceVcsDiff(connection, directory, mode, workspaceId, base).also { gitDiffCache = it }
                _uiState.update { it.copy(gitStatuses = statuses, isLoading = false) }
                if (_uiState.value.capabilities.committedDiff) {
                    try {
                        val inferred = api.workspaceVcsReviewBase(connection, directory)
                        val branches = api.workspaceVcsBranches(connection, directory)
                        _uiState.update { it.copy(gitInferredBase = inferred?.let { "${it.name} (${it.ref})" }, gitBranches = branches, gitBaseError = null) }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        Log.e(TAG, "Failed to discover review bases", e)
                        _uiState.update { it.copy(gitBaseError = e.message, gitInferredBase = null, gitBranches = emptyList()) }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "Failed to load file status", e)
                _uiState.update { it.copy(gitDiffError = e.message ?: e.javaClass.simpleName, isLoading = false) }
            }
        }
    }

    fun openGitDiff(path: String) {
        if (!isServerConnected()) return
        loadJob?.cancel()
        val mode = _uiState.value.gitMode
        val base = _uiState.value.gitBase
        _uiState.update { it.copy(gitDiffPath = path, gitDiff = null, gitDiffLoading = true, gitDiffError = null) }
        loadJob = viewModelScope.launch {
            try {
                val changes = gitDiffCache ?: api.workspaceVcsDiff(connection, directory, mode, workspaceId, base).also { gitDiffCache = it }
                _uiState.update { it.copy(gitDiff = changes.firstOrNull { change -> change.path == path }, gitDiffLoading = false) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "Failed to load project diff", e)
                _uiState.update { it.copy(gitDiffError = e.message, gitDiffLoading = false) }
            }
        }
    }

    private companion object {
        const val TAG = "WorkspaceFilesVM"
    }
}

private val CODE_EXTENSIONS = setOf(
    "kt", "kts", "java", "js", "jsx", "mjs", "cjs", "ts", "tsx", "py", "rb", "go", "rs",
    "c", "h", "cpp", "cc", "cxx", "hpp", "cs", "swift", "sh", "bash", "zsh", "fish", "sql",
    "html", "htm", "css", "scss", "sass", "less", "vue", "svelte", "dart", "lua", "php",
)
private val CONFIG_EXTENSIONS = setOf(
    "json", "jsonl", "xml", "yaml", "yml", "toml", "ini", "conf", "config", "properties", "gradle",
)
private val CONFIG_FILENAMES = setOf(
    ".env", ".gitignore", ".gitattributes", ".editorconfig", "dockerfile", "makefile",
)
private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "ico", "avif")
private val ARCHIVE_EXTENSIONS = setOf("zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "apk")
private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "ogg", "m4a", "flac", "aac")
private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mkv", "mov", "avi", "m4v")
private val TABLE_EXTENSIONS = setOf("csv", "tsv", "xls", "xlsx")
private val DOCUMENT_EXTENSIONS = setOf("txt", "md", "markdown", "rtf", "doc", "docx", "odt", "log")

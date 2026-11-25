package dev.minios.ocremote.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.api.FileContent
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.TransferFailure
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.FileTransfer
import dev.minios.ocremote.domain.model.GlobalTransferStage
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.RawRangeSource
import dev.minios.ocremote.data.api.RawFileResponse
import dev.minios.ocremote.data.api.V2RawFileRanges
import io.ktor.utils.io.ByteReadChannel
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.service.FileTransferForeground
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.Closeable
import java.io.OutputStream
import java.util.Base64
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private sealed interface FileTransferRequest {
    val remote: FileTransferScope?
    val destination: String?
    data class Upload(override val remote: FileTransferScope, val source: String, val path: String) : FileTransferRequest {
        override val destination: String? = null
    }
    data class LocalUpload(override val remote: FileTransferScope, val file: File, val path: String,
        val edit: ExternalEdit? = null, val hash: String? = null) : FileTransferRequest {
        override val destination: String? = null
    }
    data class LocalSave(val source: String, override val destination: String, val mime: String) : FileTransferRequest {
        override val remote: FileTransferScope? = null
    }
    data class Download(override val remote: FileTransferScope?, val name: String, val path: String,
        override val destination: String?, val content: FileContent, val raw: Boolean,
        val id: String, val ownerId: String, val editorOnly: Boolean = false) : FileTransferRequest
    data class Durable(val id: String, override val remote: FileTransferScope?, val restart: Boolean = false,
        val replacement: String? = null, val restoredGrantMissing: Boolean = false) : FileTransferRequest {
        override val destination: String? = null
    }
    data class Media(override val remote: FileTransferScope, val source: String,
        override val destination: String, val mime: String) : FileTransferRequest
    data class Export(override val remote: FileTransferScope, val sessionId: String,
        override val destination: String) : FileTransferRequest
    data class Image(val bytes: ByteArray, override val destination: String, val mime: String) : FileTransferRequest {
        override val remote: FileTransferScope? = null
    }
}

private data class ResolvedSpoolScope(val scope: FileTransferScope, val savedConfiguration: Boolean)

/** Application-owned streaming operations. Only V2 raw downloads have durable range-resume state. */
@Singleton
class GlobalFileTransferManager internal constructor(
    private val context: Context,
    private val api: OpenCodeApi,
    private val connections: ServerConnectionStateRepository,
    internal val foreground: TransferForeground,
    private val scope: CoroutineScope,
    private val spools: ResumableDownloadStore? = null,
    private val savedServers: ServerRepository? = null,
    private val ranges: V2RawFileRanges? = null,
    private val completedCache: TransferFileCache? = null,
    private val localCatalogue: LocalDownloadStore? = null,
    private val protectedLocalCopies: ProtectedLocalCopies? = null,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        api: OpenCodeApi,
        connections: ServerConnectionStateRepository,
        foreground: FileTransferForeground,
        spools: ResumableDownloadStore,
        savedServers: ServerRepository,
        ranges: V2RawFileRanges,
    ) : this(context, api, connections, foreground, CoroutineScope(SupervisorJob() + Dispatchers.IO), spools, savedServers, ranges)

    private val downloadCache by lazy {
        completedCache ?: TransferFileCache(File(context.cacheDir, "workspace/resumable"), reportError = {
            Log.e("GlobalTransfers", "Could not maintain completed download cache", IllegalStateException(it.javaClass.simpleName))
        }, onEvicted = ::scheduleLocalFilesRefresh)
    }
    private val activeCacheCopies = java.util.concurrent.ConcurrentHashMap<String, TransferFileCache.Lease>()
    private val queue = GlobalTransferQueue(scope, foreground, ::execute, ::renew,
        // Exceptions from network/providers can contain credential-bearing URLs. Keep diagnostics typed.
        onError = { Log.e("GlobalTransfers", "Transfer failed", IllegalStateException(it.javaClass.simpleName)) },
        recovery = ::recovery, settled = ::settled, removed = { scheduleCachePrune() })
    private val restoration = CompletableDeferred<Unit>()
    private val _restoreFailure = MutableStateFlow<TransferFailure?>(null)
    val restoreFailure = _restoreFailure.asStateFlow()
    private val _isRestoring = MutableStateFlow(true)
    val isRestoring = _isRestoring.asStateFlow()
    val transfers = queue.transfers
    private val opens = FileOpenRequests()
    val openRequests = opens.requests
    private val catalogue by lazy { localCatalogue ?: LocalDownloadStore(File(context.noBackupFilesDir, "local-downloads")) }
    private val editStore by lazy { ExternalEditStore(File(context.filesDir, "workspace-edits")) }
    private val protectedCopies by lazy { protectedLocalCopies ?: ProtectedLocalCopies(File(context.filesDir, "workspace-local")) }
    private val localRestoration = CompletableDeferred<Unit>()
    private val catalogueLock = kotlinx.coroutines.sync.Mutex()
    private val _downloads = MutableStateFlow<List<LocalDownload>>(emptyList())
    val downloads = _downloads.asStateFlow()
    private val _localFilesReady = MutableStateFlow(false)
    val localFilesReady = _localFilesReady.asStateFlow()
    private val _edits = MutableStateFlow<List<LocalDownload>>(emptyList())
    val edits = _edits.asStateFlow()
    private val editLock = kotlinx.coroutines.sync.Mutex()
    private val editOriginals = java.util.concurrent.ConcurrentHashMap<String, ExternalEdit>()
    private val liveEditScopes = java.util.concurrent.ConcurrentHashMap<String, FileTransferScope>()
    private val editObservers = java.util.concurrent.ConcurrentHashMap<String, android.os.FileObserver>()
    private val editUploads = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val writeHandles = EditWriteHandles.shared
    private val editSnapshots = StableEditSnapshots(writeHandles)
    private val downloadOriginals = java.util.concurrent.ConcurrentHashMap<String, Pair<FileTransferScope, String>>()
    @Volatile private var appForeground = false
    private val reportedCompletions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val restoredCompletions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val executedTransfers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun transfersForOwner(ownerId: String) = transfers.map { items -> items.filter { it.ownerId == ownerId } }
        .distinctUntilChanged()

    init {
        val closeListener = writeHandles.onClose { id ->
            scope.launch {
                localRestoration.await()
                editLock.lock()
                try {
                    editOriginals[id]?.let { current ->
                        val failed = writeHandles.version(id).saveFailed
                        if (current.externalSaveFailed != failed) {
                            val updated = current.copy(externalSaveFailed = failed)
                            editStore.save(updated); editOriginals[id] = updated
                        }
                    }
                } catch (e: Exception) {
                    Log.e("GlobalTransfers", "Could not retain external editor save status", IllegalStateException(e.javaClass.simpleName))
                } finally { editLock.unlock() }
                if (appForeground) { refreshLocalFiles(); synchronizeEdits() }
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                val restoredDownloads = catalogue.load()
                editStore.load().forEach {
                    if (it.externalSaveFailed) writeHandles.restoreFailure(it.id)
                    val restored = if (writeHandles.version(it.id).saveFailed) it.copy(externalSaveFailed = true) else it
                    editOriginals[it.id] = restored
                    if (restored != it) editStore.save(restored)
                    watchEdit(restored)
                }
                publishEdits()
                refreshLocalFiles(restoredDownloads)
            } catch (e: Exception) {
                Log.e("GlobalTransfers", "Could not restore local files", IllegalStateException(e.javaClass.simpleName))
            } finally { _localFilesReady.value = true; localRestoration.complete(Unit) }
            transfers.collect { items ->
                items.filter { it.status == GlobalTransferStatus.COMPLETED && it.file.uri != null &&
                    it.id !in reportedCompletions }.forEach { item ->
                    try {
                        val local = catalogueLock.withLock {
                            if (!reportedCompletions.add(item.id)) return@withLock null
                            val original = downloadOriginals[item.id]?.let { (remote, path) ->
                                DownloadOriginal(remote.serverId, ExternalEditStore.fingerprint(remote),
                                    remote.directory, remote.workspaceId, path)
                            }
                            val recorded = downloads.value.firstOrNull { it.id == item.id } ?: LocalDownload(item.id,
                                item.file.name, requireNotNull(item.file.uri), item.file.mime ?: "application/octet-stream",
                                available = false, original = original, editorOnly = item.editorOnly,
                                completedAtMillis = System.currentTimeMillis().takeUnless { item.id in restoredCompletions })
                            try { catalogue.save(recorded) }
                            catch (e: Exception) {
                                Log.e("GlobalTransfers", "Could not persist completed local file", IllegalStateException(e.javaClass.simpleName))
                            }
                            // Persistence failure must not hide delivered bytes during this process.
                            // The candidate remains unavailable until refresh validates its actual URI.
                            _downloads.update { it.filterNot { file -> file.id == recorded.id } + recorded }
                            recorded
                        } ?: return@forEach
                        refreshLocalFiles()
                        if (!appForeground && executedTransfers.contains(item.id)) {
                            downloads.value.firstOrNull { it.id == local.id && it.available }?.let(::postCompletion)
                        }
                    } catch (e: Exception) {
                        Log.e("GlobalTransfers", "Could not record completed local file", IllegalStateException(e.javaClass.simpleName))
                    }
                }
            }
        }
        scope.coroutineContext[Job]?.invokeOnCompletion {
            closeListener.close()
            editObservers.values.forEach { it.stopWatching() }
            editObservers.clear()
        }
        scope.launch(Dispatchers.IO) {
            try {
                val store = spools ?: return@launch
                val grants = context.contentResolver.persistedUriPermissions
                    .filter { it.isWritePermission && it.isReadPermission }.map { it.uri.toString() }.toSet()
                store.load().forEach { record ->
                    var cleanupFailed = false
                    if (record.deliveredUri != null) {
                        // Restoring a delivered spool is not a new download completion.
                        restoredCompletions += record.id
                        try { store.delete(record.id) }
                        catch (e: Exception) {
                            cleanupFailed = true
                            Log.e("GlobalTransfers", "Could not remove delivered spool", IllegalStateException(e.javaClass.simpleName))
                        }
                    }
                    queue.restore(record.id, record.ownerId,
                        FileTransfer(record.name, TransferKind.DOWNLOAD, bytes = record.committed, total = record.total,
                            mime = record.mime, uri = record.deliveredUri),
                        FileTransferRequest.Durable(record.id, null, restoredGrantMissing = record.destination != null && record.destination !in grants),
                        paused = record.stage == SpoolStage.PAUSED, completed = record.deliveredUri != null,
                        cleanupIncomplete = cleanupFailed, editorOnly = record.editorOnly)
                }
                downloadCache.prune()
                scheduleLocalFilesRefresh()
            } catch (e: Exception) {
                _restoreFailure.value = TransferFailure.IO
                Log.e("GlobalTransfers", "Could not restore transfers", IllegalStateException(e.javaClass.simpleName))
            } finally { _isRestoring.value = false; restoration.complete(Unit) }
        }
    }

    /** Null means admission rejected (queue full or current connection does not match). */
    fun captureScope(serverId: String, connection: ServerConnection, directory: String = "", workspaceId: String? = null): FileTransferScope? {
        val current = connections.connectionSnapshot(serverId, connection)
        if (!current.matchesConfiguration || !current.connected) return null
        return FileTransferScope(serverId, connection, current.configurationRevision, directory, workspaceId)
    }

    fun upload(ownerId: String, remote: FileTransferScope, source: Uri, path: String): String? {
        if (!valid(remote) || path.isBlank()) return null
        keepGrant(source, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return queue.enqueue(ownerId, path.substringAfterLast('/').substringAfterLast('\\'), TransferKind.UPLOAD,
            FileTransferRequest.Upload(remote, source.toString(), path), false)
    }

    fun download(ownerId: String, remote: FileTransferScope?, name: String, path: String, content: FileContent,
        raw: Boolean, destination: Uri?, openAction: FileOpenAction? = null, allowEdit: Boolean = false): String? {
        if (raw && (remote == null || !valid(remote))) return null
        destination?.let { keepGrant(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        val id = UUID.randomUUID().toString()
        if (allowEdit) remote?.let { downloadOriginals[id] = it to path }
        openAction?.let { opens.request(id, it) }
        val editorOnly = openAction == FileOpenAction.EDIT
        val accepted = queue.enqueue(ownerId, name, TransferKind.DOWNLOAD,
            FileTransferRequest.Download(remote.takeIf { raw }, name, path, destination?.toString(), content, raw, id, ownerId, editorOnly), destination != null,
            fileMime(name, content.mimeType, content.type == "text"), id, editorOnly = editorOnly)
        if (accepted == null) {
            downloadOriginals.remove(id)
            opens.requests.value.firstOrNull { it.id == id }?.let(opens::consume)
        }
        return accepted
    }

    fun requestOpen(id: String, action: FileOpenAction = FileOpenAction.OPEN) = opens.request(id, action)
    fun requestOpenUri(uri: String, action: FileOpenAction): Boolean {
        val id = downloads.value.firstOrNull { it.uri == uri }?.id
            ?: transfers.value.firstOrNull { it.file.uri == uri }?.id ?: return false
        requestOpen(id, action)
        return true
    }
    fun consumeOpen(request: FileOpenRequest) = opens.consume(request)
    suspend fun <T : Any> dispatchOpen(request: FileOpenRequest, prepare: suspend () -> T?,
        resumed: () -> Boolean, launch: (T) -> Unit): Boolean = opens.dispatch(request, prepare, resumed, launch)
    fun localFile(id: String): LocalDownload? = downloads.value.firstOrNull { it.id == id }
        ?: edits.value.firstOrNull { it.id == id }
        ?: transfers.value.firstOrNull { it.id == id && it.file.uri != null }?.let {
            LocalDownload(it.id, it.file.name, requireNotNull(it.file.uri), it.file.mime ?: "application/octet-stream",
                editorOnly = it.editorOnly)
        }

    fun setAppForeground(value: Boolean) {
        appForeground = value
        if (value) scope.launch {
            localRestoration.await()
            if (!appForeground) return@launch
            refreshLocalFiles()
            synchronizeEdits()
        }
    }

    suspend fun refreshLocalFiles() = refreshLocalFiles(null)

    private data class LocalAvailability(
        val uri: String,
        val available: Boolean,
        val missingManaged: File?,
        val sizeBytes: Long? = null,
    )

    private suspend fun refreshLocalFiles(restored: List<LocalDownload>?) = withContext(Dispatchers.IO) {
        // Provider reads may block, so probe outside the catalogue commit lock. A concurrent local
        // save can replace the URI; only apply observations to the exact copy that was inspected.
        val availability = (restored ?: _downloads.value).associate { file ->
            val checked = try {
                val managed = managedLocalFile(file)
                val available = (managed == null || managed.isFile) && localAvailable(file.uri)
                LocalAvailability(file.uri, available,
                    managed?.takeIf { java.nio.file.Files.notExists(it.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) },
                    sizeBytes = if (available) localSize(file.uri, managed) else null)
            } catch (e: Exception) {
                Log.e("GlobalTransfers", "Could not inspect local copy", IllegalStateException(e.javaClass.simpleName))
                LocalAvailability(file.uri, false, null)
            }
            file.id to checked
        }
        val retired = mutableListOf<String>()
        catalogueLock.withLock {
            _downloads.value = (restored ?: _downloads.value).mapNotNull { file ->
                val checked = availability[file.id]?.takeIf { it.uri == file.uri } ?: return@mapNotNull file
                val missing = checked.missingManaged
                val recovering = transfers.value.any { it.id == file.id &&
                    it.status != dev.minios.ocremote.domain.model.GlobalTransferStatus.COMPLETED }
                if (missing != null && !recovering &&
                    java.nio.file.Files.notExists(missing.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        // Retire only metadata for proven-missing app-owned payloads. SAF denial and
                        // external editor delete/recreate cycles must retain their associations.
                        catalogue.remove(file.id)
                        retired += file.id
                        return@mapNotNull null
                    } catch (e: Exception) {
                        Log.e("GlobalTransfers", "Could not retire missing local copy", IllegalStateException(e.javaClass.simpleName))
                    }
                }
                val updated = file.copy(available = checked.available, sizeBytes = checked.sizeBytes ?: file.sizeBytes)
                if (updated.sizeBytes != file.sizeBytes) {
                    try { catalogue.save(updated) }
                    catch (e: Exception) {
                        Log.e("GlobalTransfers", "Could not persist local file size", IllegalStateException(e.javaClass.simpleName))
                    }
                }
                updated
            }
            retired.forEach { id ->
                if (transfers.value.any { it.id == id &&
                    it.status == dev.minios.ocremote.domain.model.GlobalTransferStatus.COMPLETED }) queue.dismiss(id)
            }
        }
        publishEdits()
    }

    private fun scheduleLocalFilesRefresh() {
        scope.launch(Dispatchers.IO) {
            localRestoration.await()
            try { refreshLocalFiles() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("GlobalTransfers", "Could not refresh local downloads", IllegalStateException(e.javaClass.simpleName))
            }
        }
    }

    private fun localSize(uri: String, managed: File?): Long? = try {
        if (managed != null) java.nio.file.Files.size(managed.toPath())
        else {
            val parsed = Uri.parse(uri)
            context.contentResolver.openAssetFileDescriptor(parsed, "r")?.use { it.length.takeIf { size -> size >= 0 } }
                ?: context.contentResolver.query(parsed, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                    val column = it.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (it.moveToFirst() && column >= 0 && !it.isNull(column)) it.getLong(column).takeIf { size -> size >= 0 }
                    else null
                }
        }
    } catch (_: java.io.FileNotFoundException) { null }
    catch (_: SecurityException) { null }
    catch (e: Exception) {
        Log.e("GlobalTransfers", "Could not inspect local file size", IllegalStateException(e.javaClass.simpleName)); null
    }

    private fun localAvailable(uri: String): Boolean = try {
        context.contentResolver.openAssetFileDescriptor(Uri.parse(uri), "r")?.use { true } ?: false
    } catch (_: java.io.FileNotFoundException) { false }
    catch (_: SecurityException) { false }
    catch (e: Exception) {
        Log.e("GlobalTransfers", "Could not check local file", IllegalStateException(e.javaClass.simpleName)); false
    }

    fun saveLocalCopy(file: LocalDownload, destination: Uri): String? {
        keepGrant(destination, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return queue.enqueue("downloads", file.name, TransferKind.SAVE,
            FileTransferRequest.LocalSave(file.uri, destination.toString(), file.mime), true, file.mime)
    }

    suspend fun deleteLocalCopy(file: LocalDownload): Boolean = withContext(Dispatchers.IO) {
        localRestoration.await()
        if (editOriginals.containsKey(file.id)) {
            editLock.lock()
            try {
                val edit = editOriginals[file.id] ?: return@withContext false
                if (transfers.value.any { it.ownerId == "edit:${edit.id}" && it.active }) return@withContext false
                if (!editStore.delete(edit)) return@withContext false
                editObservers.remove(edit.id)?.stopWatching()
                liveEditScopes.remove(edit.id)
                editUploads.remove(edit.id)?.let(queue::dismiss)
                editOriginals.remove(edit.id)
                publishEdits()
                return@withContext true
            } finally { editLock.unlock() }
        }
        // User-owned SAF destinations are never deleted from Downloads.
        catalogueLock.withLock {
            val current = downloads.value.firstOrNull { it.id == file.id } ?: file
            val uri = Uri.parse(current.uri)
            if (uri.authority != "${BuildConfig.APPLICATION_ID}.fileprovider" || editOriginals.containsKey(current.id)) return@withLock false
            val target = managedLocalFile(current) ?: return@withLock false
            if (target.exists() && !target.delete()) return@withLock false
            target.parentFile?.delete()
            val oldCache = downloadCache.file(current.id, current.name)
            if (oldCache != target) {
                if (oldCache.exists() && !oldCache.delete()) return@withLock false
                oldCache.parentFile?.delete()
            }
            catalogue.remove(current.id)
            _downloads.update { it.filterNot { local -> local.id == current.id } }
            queue.dismiss(current.id)
            true
        }
    }

    private fun managedLocalFile(file: LocalDownload): File? {
        if (editOriginals.containsKey(file.id)) return null
        val uri = Uri.parse(file.uri)
        if (uri.authority != "${BuildConfig.APPLICATION_ID}.fileprovider") return null
        return listOf(downloadCache.file(file.id, file.name), protectedCopies.file(file.id, file.name)).firstOrNull {
            FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", it) == uri
        }
    }

    fun ownsLocalCopy(file: LocalDownload): Boolean = managedLocalFile(file) != null
    fun canDeleteLocalCopy(file: LocalDownload): Boolean = ownsLocalCopy(file) ||
        editOriginals.containsKey(file.id) && transfers.value.none { it.ownerId == "edit:${file.id}" && it.active }

    fun canRemoveFromList(file: LocalDownload): Boolean =
        !file.editorOnly && file.originalPath == null && !editOriginals.containsKey(file.id) && !ownsLocalCopy(file) &&
            transfers.value.none {
                it.id == file.id && (it.status != GlobalTransferStatus.COMPLETED ||
                    it.editorOnly || it.ownerId.startsWith("edit:"))
            }

    /** Forget only a completed, non-owned catalogue entry. Never use transfer cancellation or touch its URI. */
    suspend fun removeFromList(file: LocalDownload): Boolean = withContext(Dispatchers.IO) {
        localRestoration.await()
        restoration.await()
        try {
            catalogueLock.withLock {
                val current = downloads.value.firstOrNull { it.id == file.id && it.uri == file.uri }
                    ?: return@withLock false
                if (!canRemoveFromList(current)) return@withLock false
                spools?.let { store ->
                    // A failed cleanup can leave a delivered spool that would recreate the row on restart.
                    // Retire it first; if it cannot be verified or removed, keep the catalogue entry.
                    store.load().firstOrNull { it.id == current.id }?.let { record ->
                        if (record.deliveredUri != current.uri || record.editorOnly || record.ownerId.startsWith("edit:"))
                            return@withLock false
                        store.delete(current.id)
                    }
                }
                catalogue.remove(current.id)
                // A completion already captured by the collector must not repopulate the catalogue.
                reportedCompletions.add(current.id)
                downloadOriginals.remove(current.id)
                opens.requests.value.firstOrNull { it.id == current.id }?.let(opens::consume)
                queue.dismiss(current.id)
                _downloads.update { items -> items.filterNot { it.id == current.id } }
                true
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("GlobalTransfers", "Could not remove download from list", IllegalStateException(e.javaClass.simpleName))
            false
        }
    }

    fun canEditLocalText(file: LocalDownload): Boolean = file.originalPath == null && (
        file.mime.startsWith("text/") || file.mime in setOf("application/json", "application/xml", "application/javascript") ||
            file.name.substringAfterLast('.', "").lowercase() in setOf(
                "kt", "kts", "java", "js", "ts", "tsx", "jsx", "py", "go", "rs", "c", "cpp", "h",
                "md", "txt", "json", "yaml", "yml", "toml", "ini", "conf", "properties", "xml", "html", "css", "sh",
            ))

    suspend fun readLocalText(file: LocalDownload): String? = withContext(Dispatchers.IO) {
        if (!canEditLocalText(file)) return@withContext null
        val input = context.contentResolver.openInputStream(Uri.parse(file.uri)) ?: return@withContext null
        withStream(input) {
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > 1_000_000) return@withStream null
                output.write(buffer, 0, count)
            }
            output.toString(Charsets.UTF_8.name())
        }
    }

    suspend fun saveLocalText(file: LocalDownload, text: String): Boolean = withContext(Dispatchers.IO) {
        localRestoration.await()
        if (!canEditLocalText(file) || text.toByteArray(Charsets.UTF_8).size > 1_000_000) return@withContext false
        try {
            val saved = catalogueLock.withLock {
                // Resolve after admission: a captured dialog must not resurrect an explicitly
                // deleted record. Content and catalogue commit share Delete's critical section.
                val current = downloads.value.firstOrNull { it.id == file.id } ?: return@withLock false
                if (!canEditLocalText(current)) return@withLock false
                val content = protectedCopies.saveText(current.id, current.name, text)
                val local = current.copy(uri = FileProvider.getUriForFile(context,
                    "${BuildConfig.APPLICATION_ID}.fileprovider", content).toString(), available = true)
                catalogue.save(local)
                _downloads.update { items -> items.filterNot { it.id == local.id } + local }
                true
            }
            if (saved) refreshLocalFiles()
            saved
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("GlobalTransfers", "Could not save local text copy", IllegalStateException(e.javaClass.simpleName)); false
        }
    }

    fun canEditOriginal(id: String): Boolean = downloadOriginals.containsKey(id) || editOriginals.containsKey(id) ||
        downloads.value.any { it.id == id && it.original != null }

    /** A fresh, writable file, never the ordinary cached/downloaded copy. */
    suspend fun prepareExternalEdit(id: String): LocalDownload? = withContext(Dispatchers.IO) {
        localRestoration.await()
        editLock.lock()
        try {
            editOriginals[id]?.let { return@withContext editLocal(it) }
            val local = localFile(id) ?: return@withContext null
            val live = downloadOriginals[id]
            val original = local.original ?: live?.let { (remote, path) ->
                DownloadOriginal(remote.serverId, ExternalEditStore.fingerprint(remote), remote.directory, remote.workspaceId, path)
            } ?: return@withContext null
            val existing = editOriginals.values.firstOrNull {
                it.serverId == original.serverId && it.fingerprint == original.fingerprint &&
                    it.directory == original.directory && it.workspaceId == original.workspaceId && it.path == original.path
            }
            if (existing != null) {
                live?.first?.let { liveEditScopes[existing.id] = it }
                return@withContext editLocal(existing)
            }
            val edit = editStore.create(original.serverId, original.fingerprint, original.directory,
                original.workspaceId, original.path, local.name, local.mime) { target ->
                context.contentResolver.openInputStream(Uri.parse(local.uri))!!.use { input ->
                    target.outputStream().use { input.copyTo(it) }
                }
            }
            editOriginals[edit.id] = edit
            live?.first?.let { liveEditScopes[edit.id] = it }
            watchEdit(edit); publishEdits()
            editLocal(edit)
        } finally { editLock.unlock() }
    }

    private fun editLocal(edit: ExternalEdit) = LocalDownload(edit.id, edit.name,
        FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", editStore.file(edit)).toString(),
        edit.mime, editStore.file(edit).isFile, edit.path,
        runCatching { editStore.changed(edit) }.getOrDefault(true),
        saveFailed = edit.externalSaveFailed || writeHandles.version(edit.id).saveFailed)

    private fun publishEdits() { _edits.value = editOriginals.values.sortedBy { it.id }.map(::editLocal) }

    @Suppress("DEPRECATION")
    private fun watchEdit(edit: ExternalEdit) {
        // Watch the private containing directory so a compatible editor's delete/recreate does not
        // strand an observer on the old inode. Metadata close events never authorize uploads.
        val observer = object : android.os.FileObserver(editStore.file(edit).parentFile!!.absolutePath, android.os.FileObserver.CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                // CLOSE_WRITE signals a candidate; resume hashes content, so no-op saves never upload.
                if (path == edit.name && appForeground) scope.launch {
                    localRestoration.await()
                    if (appForeground) { refreshLocalFiles(); synchronizeEdits() }
                }
            }
        }
        editObservers.put(edit.id, observer)?.stopWatching()
        observer.startWatching()
    }

    private suspend fun resolveEditScope(edit: ExternalEdit, explicit: Boolean = false): FileTransferScope? {
        liveEditScopes[edit.id]?.let {
            if (valid(it)) return it
            if (!explicit) return null
            return captureScope(it.serverId, it.connection, it.directory, it.workspaceId)
                ?.takeIf { remote -> ExternalEditStore.fingerprint(remote) == edit.fingerprint }
        }
        val server = savedServers?.servers?.first()?.firstOrNull { it.id == edit.serverId } ?: return null
        val remote = captureScope(server.id, ServerConnection.from(server.url, server.username, server.password),
            edit.directory, edit.workspaceId) ?: return null
        return remote.takeIf { ExternalEditStore.fingerprint(it) == edit.fingerprint }
    }

    /** Return-to-app only; no automatic network retry after an attempted upload fails. */
    private suspend fun synchronizeEdits() {
        editLock.lock()
        try {
            editOriginals.values.forEach { edit ->
                val handles = writeHandles.version(edit.id)
                if (!edit.uploadAttempted && !edit.externalSaveFailed && handles.active == 0 && !handles.saveFailed &&
                    editStore.changed(edit)) enqueueEditUpload(edit)
            }
        } catch (e: Exception) {
            Log.e("GlobalTransfers", "Could not synchronize edited copy", IllegalStateException(e.javaClass.simpleName))
        } finally { editLock.unlock() }
    }

    private suspend fun enqueueEditUpload(edit: ExternalEdit, explicit: Boolean = false, retryId: String? = null): String? {
        if (writeHandles.version(edit.id).active != 0) return null
        val remote = resolveEditScope(edit, explicit) ?: return null
        val snapshot = File(context.noBackupFilesDir, "edit-upload-${UUID.randomUUID()}")
        val stable = editSnapshots.capture(edit.id, editStore.file(edit), snapshot) ?: return null
        var retained = false
        try {
            val id = editSnapshots.admit(stable) {
                // Only a closed, stable version reaches admission/attempt state. Provider opens cannot
                // cross this final check; later saves get their own close/release wake-up.
                val pending = edit.copy(uploadAttempted = true)
                editStore.save(pending); editOriginals[edit.id] = pending
                val request = FileTransferRequest.LocalUpload(remote, snapshot, edit.path, pending, stable.hash)
                val oldSnapshot = retryId?.let { (queue.request(it) as? FileTransferRequest.LocalUpload)?.file }
                val accepted = if (retryId != null) {
                    if (queue.relaunch(retryId, request, resetBytes = true)) retryId else null
                } else queue.enqueue("edit:${edit.id}", edit.name, TransferKind.UPLOAD, request, false, edit.mime)
                if (accepted == null) { editStore.save(edit); editOriginals[edit.id] = edit }
                else if (oldSnapshot != null && oldSnapshot != snapshot) oldSnapshot.delete()
                accepted
            }
            if (id != null) { retained = true; editUploads[edit.id] = id }
            return id
        } finally { if (!retained) snapshot.delete() }
    }

    suspend fun retryEditedCopy(id: String): Boolean = withContext(Dispatchers.IO) {
        editLock.lock()
        try {
            var edit = editOriginals[id] ?: return@withContext false
            val existing = editUploads[id]
            if (existing != null && transfers.value.any { it.id == existing && it.active }) return@withContext false
            if (edit.externalSaveFailed || writeHandles.version(id).saveFailed) {
                if (resolveEditScope(edit, explicit = true) == null || !writeHandles.clearFailureForExplicitRetry(id)) return@withContext false
                edit = edit.copy(externalSaveFailed = false)
                editStore.save(edit); editOriginals[id] = edit
                publishEdits()
            }
            enqueueEditUpload(edit, explicit = true, retryId = existing?.takeIf { queue.request(it) != null }) != null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("GlobalTransfers", "Could not retry edited copy", IllegalStateException(e.javaClass.simpleName))
            false
        } finally { editLock.unlock() }
    }

    /** The built-in editor uses the SAME serial queue as external-edit and manual uploads. */
    suspend fun writeText(remote: FileTransferScope, path: String, text: String) {
        val snapshot = withContext(Dispatchers.IO) {
            File(context.noBackupFilesDir, "text-upload-${UUID.randomUUID()}").apply { writeText(text) }
        }
        val id = queue.enqueue("text-editor", path.substringAfterLast('/'), TransferKind.UPLOAD,
            FileTransferRequest.LocalUpload(remote, snapshot, path), false) ?: run { snapshot.delete(); error("Transfer queue full") }
        val item = transfers.first { items -> items.any { it.id == id && !it.active } }.first { it.id == id }
        check(item.status == dev.minios.ocremote.domain.model.GlobalTransferStatus.COMPLETED) { "Server save failed" }
    }

    suspend fun uploadTargets(): List<Pair<String, FileTransferScope>> = savedServers?.servers?.first().orEmpty().mapNotNull {
        captureScope(it.id, ServerConnection.from(it.url, it.username, it.password))?.let { scope ->
            (it.name?.takeIf(String::isNotBlank) ?: it.id) to scope
        }
    }

    fun uploadLocal(file: LocalDownload, remote: FileTransferScope, directory: String, path: String): String? =
        upload("downloads", FileTransferScope(remote.serverId, remote.connection, remote.configurationRevision, directory, null),
            Uri.parse(file.uri), path)

    private fun postCompletion(file: LocalDownload) {
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) return
        notifications.createNotificationChannel(android.app.NotificationChannel("completed_file_downloads",
            context.getString(dev.minios.ocremote.R.string.downloads_title), android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val requested = opens.requests.value.firstOrNull { it.id == file.id }
        val open = android.app.PendingIntent.getActivity(context, 0,
            Intent(context, dev.minios.ocremote.MainActivity::class.java)
                .setAction(dev.minios.ocremote.service.FileTransferService.ACTION_SHOW_FILE_TRANSFERS)
                .setData(Uri.parse("ocremote-download:${file.id}"))
                .putExtra(dev.minios.ocremote.service.FileTransferService.EXTRA_TRANSFER_ID, file.id)
                .putExtra("file_open_action", requested?.action?.name ?: FileOpenAction.OPEN.name)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        notifications.notify(file.id, 8104, androidx.core.app.NotificationCompat.Builder(context, "completed_file_downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle(file.name)
            .setContentText(context.getString(dev.minios.ocremote.R.string.downloads_local_saved))
            .setContentIntent(open).addAction(0, context.getString(dev.minios.ocremote.R.string.workspace_open_file), open)
            .setAutoCancel(true).setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PRIVATE).build())
        requested?.let(opens::consume)
    }

    fun saveImage(ownerId: String, destination: Uri, bytes: ByteArray, name: String, mime: String): String? {
        keepGrant(destination, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return queue.enqueue(ownerId, name, TransferKind.SAVE,
            FileTransferRequest.Image(bytes.copyOf(), destination.toString(), mime), true, mime)
    }

    fun saveMedia(ownerId: String, remote: FileTransferScope, destination: Uri, source: String, name: String, mime: String): String? {
        if (!valid(remote)) return null
        keepGrant(destination, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return queue.enqueue(ownerId, name, TransferKind.DOWNLOAD,
            FileTransferRequest.Media(remote, source, destination.toString(), mime), true, mime)
    }

    fun exportSession(ownerId: String, remote: FileTransferScope, destination: Uri, sessionId: String, name: String): String? {
        if (!valid(remote)) return null
        keepGrant(destination, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return queue.enqueue(ownerId, name, TransferKind.EXPORT,
            FileTransferRequest.Export(remote, sessionId, destination.toString()), true, "application/json")
    }

    fun cancel(id: String) = queue.cancel(id)
    fun pause(id: String): Boolean = queue.pause(id)
    /** Refresh the sharing grace before dispatching an Open/Share intent. SAF documents are not
     * managed by this cache policy. False means an exported cache result is already unavailable. */
    suspend fun retainForSharing(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        if (uri.authority != "${BuildConfig.APPLICATION_ID}.fileprovider") return@withContext true
        val parts = uri.pathSegments
        if (parts.firstOrNull() in setOf("workspace_edits", "workspace_local")) return@withContext localAvailable(uri.toString())
        val id = parts.getOrNull(parts.size - 2) ?: return@withContext true
        if (!id.matches(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"))) return@withContext true
        val file = downloadCache.file(id, parts.last())
        val expected = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
        if (expected != uri) true else downloadCache.retainForSharing(id)
    }
    fun dismiss(id: String) {
        val item = transfers.value.firstOrNull { it.id == id } ?: return
        if (item.active) return
        if (item.durable) {
            queue.cancel(id)
            scope.launch { transfers.first { items -> items.none { it.id == id && it.active } }; queue.dismiss(id) }
        } else queue.dismiss(id)
    }
    fun resume(id: String, replacementUri: Uri? = null): Boolean = resumeOrRestart(id, replacementUri, restart = false)
    fun restart(id: String, replacementUri: Uri? = null): Boolean {
        if (spools?.get(id) != null) return resumeOrRestart(id, replacementUri, restart = true)
        return retryOrdinary(id, replacementUri)
    }
    /** Explicit only. SAF writes require a fresh picker destination. For uploads replacementUri is
     * an optional replacement source; without it retry reopens the original source. */
    fun retry(id: String, replacementUri: Uri? = null): Boolean {
        if (spools?.get(id) != null) return if (transfers.value.firstOrNull { it.id == id }?.canResume == true)
            resume(id, replacementUri) else restart(id, replacementUri)
        return retryOrdinary(id, replacementUri)
    }

    private fun retryOrdinary(id: String, replacementUri: Uri?): Boolean {
        val item = transfers.value.firstOrNull { it.id == id } ?: return false
        if (!item.canRetry || item.active) return false
        val edit = (queue.request(id) as? FileTransferRequest.LocalUpload)?.edit
        if (edit != null) {
            if (replacementUri != null) return false
            scope.launch { retryEditedCopy(edit.id) }
            return true
        }
        replacementUri?.let { keepGrant(it, if (item.file.kind == TransferKind.UPLOAD)
            Intent.FLAG_GRANT_READ_URI_PERMISSION else Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        return queue.retry(id, replacementUri?.toString())
    }

    private fun resumeOrRestart(id: String, destination: Uri?, restart: Boolean): Boolean {
        val record = spools?.get(id) ?: return false
        val item = transfers.value.firstOrNull { it.id == id } ?: return false
        if (!item.canRetry || item.active || (!restart && !record.resumable)) return false
        val old = queue.request(id)
        val pendingDestination = (old as? FileTransferRequest.Durable)?.replacement?.takeIf { it != record.destination }
        val selectedDestination = destination?.toString() ?: pendingDestination
        if (item.requiresDestination && (selectedDestination == null || selectedDestination == record.destination)) return false
        destination?.let { keepGrant(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        val remote = old?.remote?.let {
            FileTransferScope(it.serverId, it.connection, connections.configurationRevision(it.serverId), it.directory, it.workspaceId)
        }
        return queue.relaunch(id, FileTransferRequest.Durable(id, remote, restart, selectedDestination,
            (old as? FileTransferRequest.Durable)?.restoredGrantMissing == true && selectedDestination == null), resetBytes = restart)
    }
    internal fun failActive(reason: TransferFailure) = queue.failActive(reason)
    internal fun fail(ids: Set<String>, reason: TransferFailure) = queue.fail(ids, reason)
    internal fun stopIfIdle(stop: () -> Unit) = queue.stopIfIdle(stop)

    private fun valid(remote: FileTransferScope): Boolean {
        val current = connections.connectionSnapshot(remote.serverId, remote.connection)
        return current.matchesConfiguration && current.connected && current.configurationRevision == remote.configurationRevision
    }
    private fun validate(remote: FileTransferScope) { if (!valid(remote)) throw TransferConnectionChanged() }
    private fun renew(request: FileTransferRequest, destination: String?): FileTransferRequest? {
        val remote = request.remote?.let {
            captureScope(it.serverId, it.connection, it.directory, it.workspaceId) ?: return null
        }
        return when (request) {
            is FileTransferRequest.Durable -> null // Durable actions must explicitly choose Resume or Restart.
            is FileTransferRequest.Upload -> request.copy(remote = requireNotNull(remote), source = destination ?: request.source)
            is FileTransferRequest.LocalUpload -> {
                // Edit retries must use the same stable-capture admission as automatic write-back.
                if (destination != null || request.edit != null) return null
                request.copy(remote = requireNotNull(remote))
            }
            is FileTransferRequest.LocalSave -> request.copy(destination = destination ?: return null)
            is FileTransferRequest.Download -> request.copy(remote = if (request.raw) requireNotNull(remote) else null,
                destination = destination)
            is FileTransferRequest.Media -> request.copy(remote = requireNotNull(remote), destination = destination ?: return null)
            is FileTransferRequest.Export -> request.copy(remote = requireNotNull(remote), destination = destination ?: return null)
            is FileTransferRequest.Image -> request.copy(destination = destination ?: return null)
        }
    }

    private fun keepGrant(uri: Uri, flags: Int) {
        // OpenDocument/CreateDocument may offer persistable grants; other providers offer only a
        // process-lifetime grant. Never revoke a grant that another feature/user already owns.
        try { context.contentResolver.takePersistableUriPermission(uri, flags) }
        catch (_: SecurityException) { /* Temporary grants are sufficient while this process lives. */ }
        catch (e: Exception) { Log.e("GlobalTransfers", "Could not retain document permission", IllegalStateException(e.javaClass.simpleName)) }
    }

    private fun scheduleCachePrune() {
        scope.launch(Dispatchers.IO) {
            localRestoration.await()
            try { downloadCache.prune(); refreshLocalFiles() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.e("GlobalTransfers", "Could not prune completed downloads", IllegalStateException(e.javaClass.simpleName)) }
        }
    }

    private suspend fun execute(request: FileTransferRequest, progress: (Long, Long?) -> Unit): TransferResult {
        restoration.await()
        spoolId(request)?.let { executedTransfers.add(it) }
        if (request is FileTransferRequest.Durable) return executeDurable(request, progress)
        request.remote?.let(::validate)
        if (request is FileTransferRequest.Download && request.raw && spools != null &&
            api.serverProtocol(requireNotNull(request.remote).connection) == ServerProtocol.V2) {
            val remote = requireNotNull(request.remote)
            validate(remote)
            check(remote.workspaceId == null) { "Legacy workspace IDs are not V2 locations" }
            if (spools.get(request.id) == null) {
                val saved = savedServers?.servers?.first().orEmpty().any { it.id == remote.serverId &&
                    ServerConnection.from(it.url, it.username, it.password) == remote.connection }
                spools.create(DownloadDescriptor(id = request.id, ownerId = request.ownerId,
                    serverId = remote.serverId, exactUrl = remote.connection.baseUrl,
                    configurationFingerprint = spools.fingerprint(remote.connection), savedServer = saved,
                    directory = remote.directory, workspaceId = remote.workspaceId, path = request.path,
                    name = request.name, destination = request.destination,
                    mime = fileMime(request.name, request.content.mimeType, request.content.type == "text"),
                    editorOnly = request.editorOnly))
            }
            val durable = FileTransferRequest.Durable(request.id, remote)
            // Once the descriptor exists, retain only its ID/scope, not the screen's preview bytes.
            queue.replaceRequest(request.id, durable)
            queue.refresh(request.id)
            return executeDurable(durable, progress)
        }
        request.remote?.let(::validate)
        if (request is FileTransferRequest.LocalUpload) {
            request.file.inputStream().use { input ->
                validate(request.remote)
                api.uploadWorkspaceFile(request.remote.connection, request.path, request.remote.directory, input,
                    workspaceId = request.remote.workspaceId, beforeDispatch = { validate(request.remote) }) { progress(it, null) }
            }
            currentCoroutineContext().ensureActive()
            return TransferResult()
        }
        if (request is FileTransferRequest.Upload) {
            val input = context.contentResolver.openInputStream(Uri.parse(request.source)) ?: error("Cannot open source")
            return withStream(input) {
                currentCoroutineContext().ensureActive()
                // Opening a provider can block. Revalidate configuration/ABA immediately before dispatch.
                validate(request.remote)
                api.uploadWorkspaceFile(request.remote.connection, request.path, request.remote.directory, input,
                    workspaceId = request.remote.workspaceId, beforeDispatch = { validate(request.remote) }) { progress(it, null) }
                currentCoroutineContext().ensureActive()
                TransferResult()
            }
        }
        var cache: TransferFileCache.Lease? = null
        var destination: Uri? = null
        var completed = false
        var opened = false
        try {
            val target = request.destination?.let(Uri::parse) ?: run {
                val download = request as FileTransferRequest.Download
                cache = downloadCache.acquire(download.id, download.name, replaceOwnUnpublished = true)
                activeCacheCopies[download.id] = requireNotNull(cache)
                FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", requireNotNull(cache).file)
            }
            destination = target
            if (cache == null) requireEmptyDestination(target)
            currentCoroutineContext().ensureActive()
            request.remote?.let(::validate)
            val output = context.contentResolver.openOutputStream(target, "wt") ?: throw TransferDestinationRequired()
            opened = true
            val mime = withStream(output) {
                currentCoroutineContext().ensureActive()
                request.remote?.let(::validate)
                val type = write(request, cache?.output(output) ?: output, progress)
                output.flush()
                type
            }
            currentCoroutineContext().ensureActive()
            completed = true
            return TransferResult(target.toString(), mime)
        } catch (e: TransferStorageLimit) {
            if (request is FileTransferRequest.Download && request.destination == null) queue.requireRequestDestination(request)
            throw e
        } finally {
            if (!completed) withContext(NonCancellable + Dispatchers.IO) {
                if (cache != null) {
                    if (cache?.abort() == false) queue.warnRequestCleanup(request)
                    (request as? FileTransferRequest.Download)?.let { activeCacheCopies.remove(it.id) }
                } else if (opened && destination?.let(::clearPartial) == false) queue.warnRequestCleanup(request)
            }
        }
    }

    private fun spoolId(request: FileTransferRequest): String? = when (request) {
        is FileTransferRequest.Durable -> request.id
        is FileTransferRequest.Download -> request.id
        else -> null
    }

    private fun recovery(request: FileTransferRequest): TransferRecovery {
        val record = spoolId(request)?.let { spools?.get(it) } ?: return TransferRecovery()
        val pendingDestination = (request as? FileTransferRequest.Durable)?.replacement?.takeIf { it != record.destination }
        return TransferRecovery(durable = true, bytes = record.committed, total = record.total,
            canResume = record.resumable, canPause = record.rangeSupported && record.validator != null && record.total != null &&
                !record.complete && !record.restartRequired,
            restartRequired = record.deliveredUri == null && (record.restartRequired || (record.committed > 0 && !record.resumable)),
            requiresDestination = pendingDestination == null && (record.destinationNeedsReplacement ||
                (record.destination != null && (record.destinationTouched ||
                    (request as? FileTransferRequest.Durable)?.restoredGrantMissing == true))),
            localComplete = record.deliveredUri == null && record.complete && !record.restartRequired,
            stage = if (record.complete) GlobalTransferStage.SAVING else GlobalTransferStage.TRANSFERRING)
    }

    private suspend fun settled(request: FileTransferRequest, stop: TransferStop) {
        if (request is FileTransferRequest.LocalUpload) {
            if (stop == TransferStop.COMPLETE) {
                request.edit?.let { original ->
                    editLock.lock()
                    try {
                        val current = editOriginals[original.id] ?: original
                        val edit = current.copy(uploadedHash = requireNotNull(request.hash), uploadAttempted = false,
                            externalSaveFailed = current.externalSaveFailed || writeHandles.version(original.id).saveFailed)
                        editStore.save(edit)
                        editOriginals[edit.id] = edit
                        editUploads.remove(edit.id)
                        publishEdits()
                    } finally { editLock.unlock() }
                    if (appForeground) scope.launch { synchronizeEdits() }
                }
                request.file.delete()
            }
            return
        }
        val id = spoolId(request) ?: return
        try {
            val store = spools ?: return
            val record = store.get(id) ?: return
            when (stop) {
                TransferStop.COMPLETE -> try { store.delete(id) } catch (e: Exception) {
                    // Delivery was durably acknowledged; cache cleanup must not become a network retry.
                    queue.warnCleanup(id)
                    Log.e("GlobalTransfers", "Could not remove delivered spool", IllegalStateException(e.javaClass.simpleName))
                }
                TransferStop.CANCEL -> {
                    if (!cleanupOwnedDestination(record)) queue.warnCleanup(id)
                    store.delete(id)
                }
                TransferStop.PAUSE -> store.save(record.copy(stage = SpoolStage.PAUSED))
                TransferStop.INTERRUPTED -> store.save(record.copy(stage = if (record.complete) SpoolStage.READY else SpoolStage.INTERRUPTED))
            }
        } finally {
            activeCacheCopies.remove(id)?.let { cache ->
                if (stop == TransferStop.COMPLETE) cache.complete()
                else if (!cache.abort()) queue.warnCleanup(id)
            }
        }
    }

    private suspend fun resolveSpoolScope(record: DownloadDescriptor, live: FileTransferScope?): ResolvedSpoolScope {
        val store = requireNotNull(spools)
        if (live != null && !record.savedServer) {
            val snapshot = connections.connectionSnapshot(live.serverId, live.connection)
            if (snapshot.matchesConfiguration && snapshot.configurationRevision == live.configurationRevision &&
                store.matches(record, live.connection)) return ResolvedSpoolScope(live, false)
        }
        val saved = savedServers?.servers?.first().orEmpty()
        val candidates = saved.filter { server ->
            (!record.savedServer || server.id == record.serverId) &&
                store.matches(record, ServerConnection.from(server.url, server.username, server.password))
        }
        val server = candidates.singleOrNull() ?: throw TransferConnectionChanged()
        val conn = ServerConnection.from(server.url, server.username, server.password)
        val snapshot = connections.connectionSnapshot(server.id, conn)
        // Resume is an explicit network action and does not depend on an SSE connection being open.
        return ResolvedSpoolScope(FileTransferScope(server.id, conn, snapshot.configurationRevision,
            record.directory, record.workspaceId), true)
    }

    private suspend fun validateSpoolScope(record: DownloadDescriptor, remote: FileTransferScope, savedConfiguration: Boolean) {
        val store = requireNotNull(spools)
        val snapshot = connections.connectionSnapshot(remote.serverId, remote.connection)
        if ((!savedConfiguration && !snapshot.matchesConfiguration) || snapshot.configurationRevision != remote.configurationRevision ||
            !store.matches(record, remote.connection)) throw TransferConnectionChanged()
        if (savedConfiguration) {
            val server = savedServers?.servers?.first().orEmpty().firstOrNull { it.id == remote.serverId }
                ?: throw TransferConnectionChanged()
            if (!store.matches(record, ServerConnection.from(server.url, server.username, server.password))) throw TransferConnectionChanged()
        }
    }

    private suspend fun executeDurable(request: FileTransferRequest.Durable, progress: (Long, Long?) -> Unit): TransferResult {
        val store = requireNotNull(spools)
        var record = if (request.restart) requireNotNull(store.get(request.id)) else store.prepare(request.id)
        val resolved = if (!record.complete || request.restart) resolveSpoolScope(record, request.remote) else null
        val remote = resolved?.scope
        if (remote != null) {
            validateSpoolScope(record, remote, requireNotNull(resolved).savedConfiguration)
            if (api.serverProtocol(remote.connection) != ServerProtocol.V2 || record.workspaceId != null) {
                store.save(record.copy(restartRequired = true))
                throw TransferRestartRequired()
            }
        }
        request.replacement?.let { destination ->
            if (destination == record.destination && (record.destinationTouched || record.destinationNeedsReplacement || request.restoredGrantMissing)) {
                throw TransferDestinationRequired()
            }
            if (record.destinationTouched && !cleanupOwnedDestination(record)) queue.warnCleanup(record.id)
            record = store.save(record.copy(destination = destination, destinationTouched = false, destinationNeedsReplacement = false))
        }
        if (record.destination != null && (record.destinationTouched || record.destinationNeedsReplacement ||
                (request.restoredGrantMissing && request.replacement == null))) throw TransferDestinationRequired()
        if (request.restart) record = store.restart(record.id)
        queue.refresh(record.id)
        if (!record.complete) {
            val captured = requireNotNull(remote)
            val source = object : RawRangeSource {
                override suspend fun read(offset: Long?, validator: String?, end: Long?,
                    consume: suspend (RawFileResponse, ByteReadChannel) -> Unit) {
                    validateSpoolScope(requireNotNull(store.get(request.id)), captured, requireNotNull(resolved).savedConfiguration)
                    requireNotNull(ranges).read(captured.connection, record.path, record.directory, offset, validator, end) { head, body ->
                        consume(head, body)
                        queue.refresh(request.id)
                    }
                }
            }
            // Expose the committed cursor; Pause is enabled once range support/validators are known.
            queue.refresh(record.id)
            // A resumed representation already has a validated total. Reserve before its next raw-file request.
            reserveSpoolCache(record)
            ResumableFileDownloader(store) {
                // For a new 200 response this runs after header validation, before reading its body.
                reserveSpoolCache(requireNotNull(store.get(request.id)))
                queue.refresh(request.id)
            }.download(record.id, source, progress)
            record = requireNotNull(store.get(record.id))
        }
        progress(record.committed, record.total)
        queue.refresh(record.id)
        val delivered = copyVerifiedSpool(record)
        store.save(requireNotNull(store.get(record.id)).copy(deliveredUri = delivered.uri, stage = SpoolStage.READY))
        return delivered
    }

    /** Pin the final cache budget during receipt, without exposing or moving the private spool. */
    private fun reserveSpoolCache(record: DownloadDescriptor): TransferFileCache.Lease? {
        if (record.destination != null || record.deliveredUri != null || record.restartRequired) return null
        val total = record.total ?: return null
        activeCacheCopies[record.id]?.let { return it }
        return try {
            downloadCache.acquire(record.id, record.name, total, replaceOwnUnpublished = true).also {
                activeCacheCopies[record.id] = it
            }
        } catch (e: TransferCacheLimit) {
            val store = requireNotNull(spools)
            store.save(requireNotNull(store.get(record.id)).copy(destinationNeedsReplacement = true))
            throw e
        }
    }

    private suspend fun copyVerifiedSpool(initial: DownloadDescriptor): TransferResult {
        val store = requireNotNull(spools)
        check(initial.deliveredUri == null && initial.complete && !initial.restartRequired && initial.total == initial.committed &&
            store.part(initial.id).length() == initial.committed)
        // Reuse the reservation made before receipt; restored complete spools reserve here.
        val cache = reserveSpoolCache(initial)
        var destination: Uri? = null
        var opened = false
        var complete = false
        try {
            val uri = initial.destination?.let(Uri::parse) ?: run {
                FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", requireNotNull(cache).file)
            }
            destination = uri
            if (initial.destination != null) {
                try { requireEmptyDestination(uri) }
                catch (e: TransferDestinationRequired) {
                    store.save(initial.copy(destinationNeedsReplacement = true))
                    throw e
                }
            }
            // A write intent requires a fresh URI after interruption, but is not proof that opening
            // succeeded. Only a returned stream may establish ownership for destination cleanup.
            store.save(initial.copy(stage = SpoolStage.COPYING, destinationTouched = false,
                destinationNeedsReplacement = initial.destination != null))
            queue.refresh(initial.id)
            val input = store.part(initial.id).inputStream()
            withStream(input) {
                currentCoroutineContext().ensureActive()
                val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw TransferDestinationRequired()
                opened = true
                withStream(output) {
                    currentCoroutineContext().ensureActive()
                    store.save(requireNotNull(store.get(initial.id)).copy(destinationTouched = initial.destination != null,
                        destinationNeedsReplacement = false))
                    queue.refresh(initial.id)
                    val guarded = cache?.output(output) ?: output
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        guarded.write(buffer, 0, count); copied += count
                    }
                    check(copied == initial.committed)
                    output.flush()
                }
            }
            currentCoroutineContext().ensureActive()
            complete = true
            return TransferResult(uri.toString(), fileMime(initial.name, initial.mime, false))
        } catch (e: SecurityException) { throw TransferDestinationRequired() }
        finally {
            if (!complete) withContext(NonCancellable + Dispatchers.IO) {
                if (cache != null) {
                    if (!cache.abort()) queue.warnCleanup(initial.id)
                    activeCacheCopies.remove(initial.id)
                }
                else if (opened && destination?.let(::clearPartial) == false) queue.warnCleanup(initial.id)
            }
        }
    }

    private fun spoolCache(record: DownloadDescriptor): File {
        return downloadCache.file(record.id, record.name)
    }

    /** After process death, verify a partial document still matches OUR spool prefix before cleanup.
     * Never delete a full delivered file, a changed user document, or an unreadable/lost-grant URI. */
    private suspend fun cleanupOwnedDestination(record: DownloadDescriptor): Boolean {
        if (record.deliveredUri != null) return true
        if (record.destination == null) {
            val cache = spoolCache(record)
            return (!cache.exists() || cache.delete()).also { cache.parentFile?.delete() }
        }
        if (!record.destinationTouched) return true
        if (!requireNotNull(spools).part(record.id).isFile) return false
        return try {
            val source = requireNotNull(spools).part(record.id).inputStream()
            withStream(source) outer@{
                val actual = context.contentResolver.openInputStream(Uri.parse(record.destination)) ?: return@outer false
                withStream(actual) inner@{
                    val buffer = ByteArray(64 * 1024)
                    val expected = ByteArray(64 * 1024)
                    var count = 0L
                    while (true) {
                        val read = actual.read(buffer)
                        if (read < 0) break
                        if (count + read > record.committed) return@inner false
                        var offset = 0
                        while (offset < read) {
                            val next = source.read(expected, offset, read - offset)
                            if (next < 0) return@inner false
                            offset += next
                        }
                        if (!(0 until read).all { buffer[it] == expected[it] }) return@inner false
                        count += read
                    }
                    if (count == record.committed) true else clearPartial(Uri.parse(record.destination))
                }
            }
        } catch (_: java.io.FileNotFoundException) { true }
        catch (e: Exception) {
            Log.e("GlobalTransfers", "Could not verify partial destination ownership", IllegalStateException(e.javaClass.simpleName)); false
        }
    }

    private suspend fun write(request: FileTransferRequest, output: OutputStream, progress: (Long, Long?) -> Unit): String = when (request) {
        is FileTransferRequest.Durable -> error("Durable download must use its verified spool")
        is FileTransferRequest.Upload -> error("Upload is not a document write")
        is FileTransferRequest.LocalUpload -> error("Upload is not a document write")
        is FileTransferRequest.LocalSave -> {
            val input = context.contentResolver.openInputStream(Uri.parse(request.source)) ?: error("Local file missing")
            withStream(input) {
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count); copied += count; progress(copied, null)
                }
            }
            request.mime
        }
        is FileTransferRequest.Image -> { copyBytes(request.bytes, output, progress); request.mime }
        is FileTransferRequest.Media -> {
            api.downloadMedia(request.remote.connection, request.source, output, onProgress = progress); request.mime
        }
        is FileTransferRequest.Export -> {
            api.exportSessionToStream(request.remote.connection, request.sessionId, output) { progress(it, null) }
            "application/json"
        }
        is FileTransferRequest.Download -> {
            val mime = if (request.raw) {
                val remote = requireNotNull(request.remote)
                api.downloadFile(remote.connection, request.path, remote.directory,
                    output, base64Encoded = request.content.type == "binary" || request.content.encoding == "base64",
                    workspaceId = remote.workspaceId, onProgress = progress)
            }
            else {
                check(request.content.type != "binary" || request.content.content.isNotEmpty())
                val bytes = if (request.content.encoding == "base64") Base64.getMimeDecoder().decode(request.content.content)
                    else request.content.content.toByteArray(Charsets.UTF_8)
                copyBytes(bytes, output, progress)
                request.content.mimeType
            }
            fileMime(request.name, mime ?: request.content.mimeType, request.content.type == "text")
        }
    }

    private fun fileMime(name: String, provided: String?, text: Boolean): String {
        if (name.endsWith(".apk", ignoreCase = true)) return "application/vnd.android.package-archive"
        return provided?.substringBefore(';')?.takeUnless { it.isBlank() || it == "application/octet-stream" }
            ?: java.net.URLConnection.guessContentTypeFromName(name)
            ?: if (text) "text/plain" else "application/octet-stream"
    }

    /** Closing from a sibling coroutine also releases a blocked provider read/write on cancellation.
     * The parent cannot finish (or release the FGS lease) until the non-cancellable close completes. */
    private suspend fun <T : Closeable, R> withStream(stream: T, action: suspend () -> R): R {
        val closing = java.util.concurrent.atomic.AtomicBoolean()
        suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
            if (closing.compareAndSet(false, true)) stream.close()
        }
        try {
            return coroutineScope {
                val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { close() }
                }
                try { action() }
                finally {
                    closer.cancel()
                    withContext(NonCancellable) { closer.join() }
                }
            }
        } finally {
            // A provider may return its stream after cancellation, before coroutineScope admits a
            // child. This fallback still owns and closes that just-returned descriptor exactly once.
            close()
        }
    }

    private suspend fun copyBytes(bytes: ByteArray, output: OutputStream, progress: (Long, Long?) -> Unit) {
        var offset = 0
        progress(0, bytes.size.toLong())
        while (offset < bytes.size) {
            currentCoroutineContext().ensureActive()
            val count = minOf(64 * 1024, bytes.size - offset)
            output.write(bytes, offset, count); offset += count
            progress(offset.toLong(), bytes.size.toLong())
        }
    }

    private suspend fun requireEmptyDestination(uri: Uri) {
        val empty = try {
            val input = context.contentResolver.openInputStream(uri) ?: throw TransferDestinationRequired()
            withStream(input) { currentCoroutineContext().ensureActive(); input.read() == -1 }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("GlobalTransfers", "Could not verify empty destination", IllegalStateException(e.javaClass.simpleName))
            throw TransferDestinationRequired()
        }
        if (!empty) throw TransferDestinationRequired()
    }

    private fun clearPartial(uri: Uri): Boolean {
        try {
            if (DocumentsContract.isDocumentUri(context, uri) && DocumentsContract.deleteDocument(context.contentResolver, uri)) return true
        } catch (e: Exception) { Log.e("GlobalTransfers", "Could not delete partial document", IllegalStateException(e.javaClass.simpleName)) }
        return try { (context.contentResolver.openOutputStream(uri, "wt") ?: error("Cannot clear destination")).close(); true }
        catch (e: Exception) { Log.e("GlobalTransfers", "Could not clear partial document", IllegalStateException(e.javaClass.simpleName)); false }
    }
}

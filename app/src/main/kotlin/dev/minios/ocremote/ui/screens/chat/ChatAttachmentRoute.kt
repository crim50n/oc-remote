package dev.minios.ocremote.ui.screens.chat

import android.Manifest
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.mediaReferenceHash
import dev.minios.ocremote.data.repository.DraftImageDetails
import dev.minios.ocremote.data.repository.imageExtensionForMime
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.screens.files.WorkspaceDownloadContract
import dev.minios.ocremote.ui.screens.files.WorkspaceDownloadDestination
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** The callbacks acknowledge this exact delivery, not whatever is currently waiting in navigation. */
internal class ChatSharedAttachmentDelivery(
    val id: String,
    val uris: List<Uri>,
    val onHandled: (Uri) -> Unit,
    val onConsumed: () -> Unit,
    val text: String? = null,
    val onTextHandled: () -> Unit = {},
    val isCurrent: () -> Boolean = { true },
)

/** The composer owns the effect so it can update the editor before import suspends. */
internal class ChatSharedDraftImport(
    val id: String,
    val importIntoDraft: suspend ((String) -> Unit) -> Unit,
)

internal class ChatAttachmentInput(
    val items: List<ImageAttachment>,
    val isPending: () -> Boolean,
    val pickPhotos: () -> Unit,
    val pickDocuments: () -> Unit,
    val takePhoto: () -> Unit,
    val attachLocation: () -> Unit,
    val receivePastedImage: ReceiveChatImage,
    val locationDraft: State<String?>,
    val consumeLocationDraft: () -> Unit,
    val remove: (Int) -> Unit,
    val clearPreviews: () -> Unit,
    val sharedDraft: ChatSharedDraftImport?,
)

@Composable
internal fun rememberChatAttachmentInput(
    viewModel: ChatViewModel,
    draftUris: List<String>,
    messages: List<ChatMessage>,
    optimization: ChatImageOptimization,
    share: ChatSharedAttachmentDelivery?,
    snackbar: SnackbarHostState,
): ChatAttachmentInput {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val resolver = context.contentResolver
    // A projection of persisted draft URIs, not a second persisted draft or a send queue.
    val attachments = remember(viewModel) { mutableStateListOf<ImageAttachment>() }
    val draftImageDetails by viewModel.draftImageDetails.collectAsState()
    var projectedDraftUris by remember(viewModel) { mutableStateOf(emptyList<String>()) }
    var projectedImageDetails by remember(viewModel) { mutableStateOf(emptyList<DraftImageDetails?>()) }
    var activeRestore by remember(viewModel) { mutableStateOf<Any?>(null) }
    var pendingPicker by rememberSaveable(viewModel.workspaceKey) { mutableStateOf<String?>(null) }
    var pickerImports by remember(viewModel) { mutableIntStateOf(0) }
    val activeShareId by rememberUpdatedState(share?.id)
    var completedShareId by remember(viewModel) { mutableStateOf<String?>(null) }
    var pendingImagePastes by remember(viewModel) { mutableIntStateOf(0) }
    var pendingCameraOutput by rememberSaveable(viewModel.workspaceKey) { mutableStateOf<Uri?>(null) }
    var importingCameraPhoto by remember(viewModel) { mutableStateOf(false) }
    var requestingLocationPermission by rememberSaveable(viewModel.workspaceKey) { mutableStateOf(false) }
    var lookingUpLocation by remember(viewModel) { mutableStateOf(false) }
    val locationDraft = remember(viewModel) { mutableStateOf<String?>(null) }
    fun inputPending() = pendingImagePastes != 0 || pendingCameraOutput != null || importingCameraPhoto ||
        requestingLocationPermission || lookingUpLocation || locationDraft.value != null ||
        pendingPicker != null || pickerImports != 0 || (activeShareId != null && activeShareId != completedShareId) ||
        activeRestore != null || projectedDraftUris != viewModel.draftAttachmentUris.value ||
        projectedImageDetails != viewModel.draftImageDetails.value

    fun notify(message: Int) {
        scope.launch { snackbar.showSnackbar(context.getString(message)) }
    }

    fun addToDraft(attachment: ImageAttachment, temporaryGrant: Boolean = false) {
        // A temporary IME or camera URI cannot be used to restore the draft.
        val stored = if (temporaryGrant) attachment.copy(uri = Uri.parse(attachment.dataUrl)) else attachment
        attachments.add(stored)
        viewModel.addDraftAttachment(stored.uri.toString())
    }

    val camera = rememberLauncherForActivityResult(remember { ChatTakePicture() }) { captured ->
        val output = pendingCameraOutput ?: return@rememberLauncherForActivityResult
        pendingCameraOutput = null
        if (!captured) {
            releaseChatCameraOutput(context, output)
            return@rememberLauncherForActivityResult
        }
        importingCameraPhoto = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val prepared = prepareChatAttachment(resolver, output, optimization, cameraCapture = true)
                if (prepared == null) notify(R.string.chat_attach_camera_failed)
                else addToDraft(prepared.attachment, temporaryGrant = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ChatCamera", "Could not import captured photo", e)
                notify(R.string.chat_attach_camera_failed)
            } finally {
                releaseChatCameraOutput(context, output)
                importingCameraPhoto = false
            }
        }
    }

    fun takePhoto() {
        if (inputPending()) return
        try {
            val output = createChatCameraOutput(context)
            pendingCameraOutput = output
            camera.launch(output)
        } catch (e: Exception) {
            pendingCameraOutput?.let { releaseChatCameraOutput(context, it) }
            pendingCameraOutput = null
            Log.e("ChatCamera", "Could not launch camera", e)
            notify(R.string.chat_attach_camera_unavailable)
        }
    }

    fun requestApproximateCoordinates() {
        if (lookingUpLocation) return
        lookingUpLocation = true
        scope.launch {
            try {
                val coordinates = findChatApproximateCoordinates(context)
                if (coordinates == null) notify(R.string.chat_attach_location_unavailable)
                else locationDraft.value = context.getString(R.string.chat_attach_location_draft, coordinates)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ChatLocation", "Could not obtain approximate location", e)
                notify(R.string.chat_attach_location_unavailable)
            } finally {
                lookingUpLocation = false
            }
        }
    }

    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!requestingLocationPermission) return@rememberLauncherForActivityResult
        requestingLocationPermission = false
        if (granted) requestApproximateCoordinates()
        else notify(R.string.chat_attach_location_permission_needed)
    }

    fun attachLocation() {
        if (inputPending()) return
        if (hasChatLocationPermission(context)) {
            requestApproximateCoordinates()
        } else {
            requestingLocationPermission = true
            try {
                locationPermission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
            } catch (e: Exception) {
                requestingLocationPermission = false
                Log.e("ChatLocation", "Could not request approximate location permission", e)
                notify(R.string.chat_attach_location_permission_needed)
            }
        }
    }

    LaunchedEffect(viewModel, draftUris, draftImageDetails, optimization) {
        val restore = Any()
        activeRestore = restore
        val imageDetails = draftImageDetails
        fun isCurrent() = viewModel.draftAttachmentUris.value == draftUris &&
            viewModel.draftImageDetails.value == imageDetails
        // Check the live draft too: a picker or revert can change it before Compose draws this snapshot.
        try {
            if (attachments.map { it.uri.toString() } == draftUris && projectedImageDetails == imageDetails) {
                if (isCurrent()) projectedDraftUris = draftUris
                return@LaunchedEffect
            }
            val current = attachments.groupBy { it.uri.toString() }.mapValues { (_, items) -> ArrayDeque(items) }
            val invalidIndices = mutableListOf<Int>()
            val restored = draftUris.mapIndexedNotNull { index, rawUri ->
                val existing = current[rawUri]?.removeFirstOrNull()
                imageDetails.getOrNull(index)?.let { details ->
                    return@mapIndexedNotNull ImageAttachment(
                        uri = Uri.parse(rawUri), mime = details.mime, filename = details.filename,
                        dataUrl = rawUri, source = details.source,
                    )
                }
                existing?.let { return@mapIndexedNotNull it }
                try {
                    val uri = Uri.parse(rawUri)
                    when {
                        mediaReferenceHash(rawUri) != null -> {
                            val original = messages.asSequence().flatMap { it.parts.asSequence() }
                                .filterIsInstance<Part.File>().firstOrNull { it.url == rawUri }
                            ImageAttachment(uri, original?.mime ?: "image/*", original?.filename ?: "image", rawUri)
                        }
                        rawUri.startsWith("data:image/", ignoreCase = true) -> {
                            val mime = rawUri.substring(5).substringBefore(';').ifBlank { "image/png" }
                            ImageAttachment(uri, mime, "image.${mime.substringAfter('/', "png")}".lowercase(), rawUri)
                        }
                        else -> prepareChatAttachment(resolver, uri, optimization)?.attachment
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("ChatAttachment", "Could not restore attachment (${e.javaClass.simpleName})")
                    invalidIndices.add(index)
                    null
                }
            }
            // Never let a suspended restore overwrite a new selection, removal or cleared draft.
            coroutineContext.ensureActive()
            if (isCurrent()) {
                invalidIndices.asReversed().forEach(viewModel::removeDraftAttachment)
                attachments.clear()
                attachments.addAll(restored)
                // Some unreadable URIs produce no chip. Mark the attempted snapshot complete too.
                projectedDraftUris = viewModel.draftAttachmentUris.value
                projectedImageDetails = viewModel.draftImageDetails.value
            }
        } finally {
            // A canceled I/O operation may finish after a newer restore started.
            if (activeRestore === restore) activeRestore = null
        }
    }

    suspend fun importUris(
        uris: List<Uri>,
        source: UriSource,
        isCurrent: () -> Boolean = { true },
        onHandled: (Uri) -> Unit = {},
    ): List<String> {
        val comparisons = mutableListOf<AttachmentComparison>()
        var rejected = 0
        for (uri in uris) {
            coroutineContext.ensureActive()
            if (!isCurrent()) return emptyList()
            try {
                // GetContent and some share providers grant only temporary access.
                runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                val prepared = prepareChatAttachment(resolver, uri, optimization)
                coroutineContext.ensureActive()
                if (!isCurrent()) return emptyList()
                if (prepared == null) {
                    rejected++
                } else {
                    addToDraft(prepared.attachment)
                    prepared.comparison?.let(comparisons::add)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (source != UriSource.PHOTOS) Log.w("ChatAttachment", "Could not import attachment (${e.javaClass.simpleName})")
                rejected++
            }
            if (!isCurrent()) return emptyList()
            onHandled(uri)
        }
        return buildList {
            if (source != UriSource.PHOTOS && rejected > 0) {
                add(context.getString(R.string.chat_file_attachment_rejected, rejected))
            }
            if (source != UriSource.DOCUMENTS && comparisons.isNotEmpty()) {
                add(context.getString(
                    R.string.chat_images_optimized_summary,
                    comparisons.size,
                    formatFileSize(comparisons.sumOf { it.originalBytes }),
                    formatFileSize(comparisons.sumOf { it.optimizedBytes }),
                    comparisons.sumOf { it.originalEstimatedTokens },
                    comparisons.sumOf { it.optimizedEstimatedTokens },
                ))
            }
        }
    }

    fun showImportNotices(messages: List<String>) {
        if (messages.isNotEmpty()) scope.launch { messages.forEach { snackbar.showSnackbar(it) } }
    }

    fun launchPicker(source: UriSource, launch: () -> Unit) {
        if (inputPending()) return
        pendingPicker = source.name
        try {
            launch()
        } catch (e: Exception) {
            pendingPicker = null
            Log.e("ChatAttachment", "Could not launch ${source.name.lowercase()} picker", e)
            showImportNotices(listOf(context.getString(R.string.chat_file_attachment_rejected, 1)))
        }
    }

    fun onPickerResult(uris: List<Uri>, source: UriSource) {
        if (pendingPicker != source.name) return
        pendingPicker = null
        if (uris.isEmpty()) return
        // Enter the guard in the result callback, before scheduling the first URI read.
        pickerImports++
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val messages = try {
                importUris(uris, source)
            } finally {
                pickerImports--
            }
            showImportNotices(messages)
        }
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        onPickerResult(uris, UriSource.PHOTOS)
    }
    val documentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        onPickerResult(uris, UriSource.DOCUMENTS)
    }
    val sharedDraft = share?.let { delivery ->
        ChatSharedDraftImport(delivery.id) { onTextAppended ->
            if (!delivery.isCurrent()) return@ChatSharedDraftImport
            delivery.text?.let { text ->
                // Persist and acknowledge the text together so rotation during URI I/O
                // restores the merged draft, not another copy of the caption.
                onTextAppended(viewModel.appendSharedDraftText(text))
                delivery.onTextHandled()
            }
            val messages = importUris(delivery.uris, UriSource.SHARE, delivery.isCurrent, delivery.onHandled)
            coroutineContext.ensureActive()
            if (!delivery.isCurrent()) return@ChatSharedDraftImport
            delivery.onConsumed()
            completedShareId = delivery.id
            // Neither releasing Send nor clearing this delivery depends on dismissing a snackbar.
            showImportNotices(messages)
        }
    }

    val receivePastedImage: ReceiveChatImage = { uri, mime, release ->
        if (!scope.isActive) false else {
            pendingImagePastes++
            scope.launch {
                val prepared = try {
                    prepareChatAttachment(resolver, uri, optimization, pastedImage = true, declaredImageMime = mime)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("ChatAttachment", "Could not read pasted image (${e.javaClass.simpleName})")
                    null
                }
                // Don't keep the keyboard's URI grant alive while a snackbar is visible.
                if (prepared == null) {
                    scope.launch {
                        snackbar.showSnackbar(context.getString(R.string.chat_file_attachment_rejected, 1))
                    }
                } else {
                    addToDraft(prepared.attachment, temporaryGrant = true)
                }
            }.invokeOnCompletion {
                try {
                    release()
                } finally {
                    pendingImagePastes--
                }
            }
            true
        }
    }

    return ChatAttachmentInput(
        items = attachments,
        isPending = ::inputPending,
        pickPhotos = { launchPicker(UriSource.PHOTOS) { photoPicker.launch("image/*") } },
        pickDocuments = { launchPicker(UriSource.DOCUMENTS) { documentPicker.launch(arrayOf("*/*")) } },
        takePhoto = ::takePhoto,
        attachLocation = ::attachLocation,
        receivePastedImage = receivePastedImage,
        locationDraft = locationDraft,
        consumeLocationDraft = { locationDraft.value = null },
        remove = { index ->
            if (index in attachments.indices) {
                // A rejected persisted URI may not have a visible chip.
                val uri = attachments[index].uri
                val ordinal = attachments.take(index).count { it.uri == uri }
                val persistedIndex = viewModel.draftAttachmentUris.value.withIndex()
                    .filter { it.value == uri.toString() }.getOrNull(ordinal)?.index
                attachments.removeAt(index)
                if (persistedIndex != null) viewModel.removeDraftAttachment(persistedIndex)
            }
        },
        clearPreviews = { attachments.clear() },
        sharedDraft = sharedDraft,
    )
}

private enum class UriSource { PHOTOS, DOCUMENTS, SHARE }

internal class ChatDocumentActions(
    val exportSession: (String) -> Unit,
    val saveMedia: (Part.File) -> Unit,
    val saveImage: (ByteArray, String, String?) -> Unit,
    val loadMediaImage: suspend (String) -> String?,
)

private data class ImageSaveRequest(val bytes: ByteArray, val mime: String, val filename: String)

@Composable
internal fun rememberChatDocumentActions(
    viewModel: ChatViewModel,
    connected: Boolean,
): ChatDocumentActions {
    val context = LocalContext.current
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) viewModel.exportSession(context.applicationContext, uri)
    }
    var pendingMedia by remember(viewModel) { mutableStateOf<Part.File?>(null) }
    val saveMedia = rememberLauncherForActivityResult(WorkspaceDownloadContract()) { uri ->
        val file = pendingMedia
        pendingMedia = null
        if (uri != null && file != null) viewModel.saveMediaFile(uri, file)
    }
    var pendingImage by remember(viewModel) { mutableStateOf<ImageSaveRequest?>(null) }
    val saveImage = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/*")) { uri ->
        val request = pendingImage
        pendingImage = null
        if (uri != null && request != null) viewModel.saveImage(uri, request.bytes, request.filename, request.mime)
    }
    val loadMediaImage = remember(viewModel) { viewModel::loadMediaImage }
    return ChatDocumentActions(
        exportSession = { title ->
            val slug = title.take(30).replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "session" }
            export.launch("$slug.json")
        },
        saveMedia = { file ->
            if (viewModel.fileTransfers.state.value?.active != true && connected) {
                pendingMedia = file
                saveMedia.launch(WorkspaceDownloadDestination(file.filename ?: "attachment", file.mime))
            }
        },
        saveImage = { bytes, mime, hint ->
            val base = hint?.substringAfterLast('/')?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
                ?: "image_${System.currentTimeMillis()}"
            val filename = "$base.${imageExtensionForMime(mime)}"
            pendingImage = ImageSaveRequest(bytes, mime, filename)
            saveImage.launch(filename)
        },
        loadMediaImage = loadMediaImage,
    )
}

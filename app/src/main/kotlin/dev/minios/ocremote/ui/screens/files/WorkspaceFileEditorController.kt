package dev.minios.ocremote.ui.screens.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Credential-free identities. Drafts live only for the owning ViewModel's lifetime. */
data class WorkspaceFileEditLocation(
    val serverId: String,
    val configurationRevision: Long,
    val directory: String,
    val workspaceId: String?,
    // Opaque binding to an immutable connection, not credentials or a persisted fingerprint.
    val endpointIdentity: String = "",
)

data class WorkspaceFileEditContext(
    val location: WorkspaceFileEditLocation,
    val connectionRevision: Long,
)

data class WorkspaceFileEditTarget(val location: WorkspaceFileEditLocation, val path: String)

data class WorkspaceFileEditPreview(
    val target: WorkspaceFileEditTarget,
    val navigationVersion: Int,
    val name: String,
    val text: String,
)

enum class WorkspaceFileSaveStatus { IDLE, PENDING, SUCCESS, ERROR }

data class WorkspaceFileDraft(
    val id: Long,
    val target: WorkspaceFileEditTarget,
    val name: String,
    val text: String,
    val revision: Long = 0,
    val saveStatus: WorkspaceFileSaveStatus = WorkspaceFileSaveStatus.IDLE,
    val savedSubmission: WorkspaceFileSubmission? = null,
    val recoveredFromDraftId: Long? = null,
)

data class WorkspaceFileEditorSession(
    val id: Long,
    val draftId: Long,
    val target: WorkspaceFileEditTarget,
    val navigationVersion: Int,
)

data class WorkspaceFileSubmission(
    val editor: WorkspaceFileEditorSession,
    val context: WorkspaceFileEditContext,
    val revision: Long,
    val text: String,
)

data class WorkspaceFileEditorState(
    val drafts: Map<WorkspaceFileEditTarget, WorkspaceFileDraft> = emptyMap(),
    val editor: WorkspaceFileEditorSession? = null,
    val pending: WorkspaceFileSubmission? = null,
) {
    val draft: WorkspaceFileDraft? get() = editor?.let { drafts[it.target]?.takeIf { draft -> draft.id == it.draftId } }
    val recoverableDrafts: List<WorkspaceFileDraft> get() {
        val target = draft?.target ?: return emptyList()
        val location = target.location
        if (location.endpointIdentity.isEmpty()) return emptyList()
        return drafts.values.filter { previous ->
            previous.target != target && previous.revision > 0 &&
                previous.saveStatus != WorkspaceFileSaveStatus.SUCCESS &&
                previous.target.path == target.path && previous.target.location.let {
                    it.serverId == location.serverId && it.directory == location.directory &&
                        it.workspaceId == location.workspaceId && it.endpointIdentity == location.endpointIdentity
                }
        }.sortedByDescending { it.id }
    }
}

/** All entry points run on the ViewModel/UI dispatcher, including the synchronous submission guard. */
class WorkspaceFileEditorController(
    private val scope: CoroutineScope,
    private val currentContext: () -> WorkspaceFileEditContext?,
    private val currentPreview: () -> WorkspaceFileEditPreview?,
    private val writable: () -> Boolean,
    private val write: suspend (WorkspaceFileEditTarget, String) -> Unit,
    private val publishSavedPreview: (WorkspaceFileSubmission) -> Unit,
    private val logFailure: (Exception) -> Unit,
) {
    private val _state = MutableStateFlow(WorkspaceFileEditorState())
    val state = _state.asStateFlow()
    private var nextId = 0L

    fun open() {
        val preview = currentPreview() ?: return
        if (!writable() || currentContext()?.location != preview.target.location) return
        val state = _state.value
        val retained = state.drafts[preview.target]
        val draft = retained?.takeUnless { it.saveStatus == WorkspaceFileSaveStatus.SUCCESS }
            ?: WorkspaceFileDraft(++nextId, preview.target, preview.name, preview.text)
        _state.value = state.copy(
            drafts = state.drafts + (draft.target to draft),
            editor = WorkspaceFileEditorSession(++nextId, draft.id, draft.target, preview.navigationVersion),
        )
    }

    fun close() {
        _state.value = _state.value.copy(editor = null)
    }

    /** Explicitly copy into a fresh current-scope draft; never re-authorize the old submission. */
    fun recoverDraft(sourceId: Long, editorId: Long) {
        val state = _state.value
        val editor = state.editor ?: return
        val draft = state.draft ?: return
        val source = state.recoverableDrafts.firstOrNull { it.id == sourceId } ?: return
        if (editor.id != editorId || state.pending != null || draft.revision != 0L || !writable() ||
            currentContext()?.location != draft.target.location || !matchesPreview(editor)) return
        val recovered = draft.copy(id = ++nextId, text = source.text, revision = 1,
            saveStatus = WorkspaceFileSaveStatus.IDLE, savedSubmission = null, recoveredFromDraftId = source.id)
        _state.value = state.copy(drafts = state.drafts + (draft.target to recovered),
            editor = editor.copy(id = ++nextId, draftId = recovered.id))
    }

    fun edit(draftId: Long, text: String) {
        val state = _state.value
        val draft = state.draft ?: return
        if (draft.id != draftId || draft.saveStatus == WorkspaceFileSaveStatus.PENDING || text == draft.text) return
        _state.value = state.copy(drafts = state.drafts + (draft.target to draft.copy(
            text = text, revision = draft.revision + 1, saveStatus = WorkspaceFileSaveStatus.IDLE,
            savedSubmission = null,
        )))
    }

    fun save() {
        val state = _state.value
        val editor = state.editor ?: return
        val draft = state.draft ?: return
        // Reserve before launch: two clicks queued before the coroutine starts still produce one write.
        if (state.pending != null || !writable()) return
        val context = currentContext()
        if (context == null || context.location != draft.target.location || !matchesPreview(editor)) {
            failDraft(draft)
            return
        }
        val submission = WorkspaceFileSubmission(editor, context, draft.revision, draft.text)
        _state.value = state.copy(
            pending = submission,
            drafts = state.drafts + (draft.target to draft.copy(
                saveStatus = WorkspaceFileSaveStatus.PENDING, savedSubmission = null,
            )),
        )
        scope.launch {
            try {
                // Configuration/connection ABA between the click and launch must not send a write.
                if (currentContext() != submission.context) {
                    finish(submission, success = false)
                    return@launch
                }
                write(draft.target, submission.text)
                ensureActive()
                finish(submission, success = currentContext() == submission.context)
            } catch (e: CancellationException) {
                finish(submission, success = false)
                throw e
            } catch (e: Exception) {
                logFailure(e)
                finish(submission, success = false)
            }
        }
    }

    private fun finish(submission: WorkspaceFileSubmission, success: Boolean) {
        val state = _state.value
        if (state.pending != submission) return
        val draft = state.drafts[submission.editor.target]
        val exactDraft = draft != null && draft.id == submission.editor.draftId && draft.revision == submission.revision
        if (success && matchesPreview(submission.editor)) publishSavedPreview(submission)
        _state.value = state.copy(
            pending = null,
            drafts = if (exactDraft) state.drafts + (draft!!.target to draft.copy(
                saveStatus = if (success) WorkspaceFileSaveStatus.SUCCESS else WorkspaceFileSaveStatus.ERROR,
                savedSubmission = submission.takeIf { success },
            )) else state.drafts,
        )
    }

    /** Called by the UI after observing success; never closes a reopened or different editor. */
    fun closeSavedEditor() {
        val state = _state.value
        val draft = state.draft ?: return
        val saved = draft.savedSubmission ?: return
        if (draft.saveStatus == WorkspaceFileSaveStatus.SUCCESS && state.editor == saved.editor &&
            draft.id == saved.editor.draftId && draft.revision == saved.revision &&
            currentContext() == saved.context && matchesPreview(saved.editor)) close()
    }

    private fun matchesPreview(editor: WorkspaceFileEditorSession): Boolean {
        val preview = currentPreview() ?: return false
        return preview.target == editor.target && preview.navigationVersion == editor.navigationVersion
    }

    private fun failDraft(draft: WorkspaceFileDraft) {
        _state.value = _state.value.copy(drafts = _state.value.drafts + (draft.target to draft.copy(
            saveStatus = WorkspaceFileSaveStatus.ERROR, savedSubmission = null,
        )))
    }
}

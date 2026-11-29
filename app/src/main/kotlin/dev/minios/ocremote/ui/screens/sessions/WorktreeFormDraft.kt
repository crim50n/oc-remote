package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.sameWorktreeDirectory
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal data class ProjectMetadataFields(
    val name: String = "",
    val icon: String = "",
    val color: String = "",
    val start: String = "",
    val canonical: String = "",
) {
    fun merge(previous: ProjectMetadataFields, remote: ProjectMetadataFields) = ProjectMetadataFields(
        name = if (name == previous.name) remote.name else name,
        icon = if (icon == previous.icon) remote.icon else icon,
        color = if (color == previous.color) remote.color else color,
        start = if (start == previous.start) remote.start else start,
        canonical = if (canonical == previous.canonical) remote.canonical else canonical,
    )

    fun savedValues() = listOf(name, icon, color, start, canonical)

    companion object {
        fun from(project: Project?) = ProjectMetadataFields(
            name = project?.name.orEmpty(),
            icon = project?.icon?.get("override")?.jsonPrimitive?.contentOrNull.orEmpty(),
            color = project?.icon?.get("color")?.jsonPrimitive?.contentOrNull.orEmpty(),
            start = project?.commands?.get("start")?.jsonPrimitive?.contentOrNull.orEmpty(),
            canonical = project?.worktree.orEmpty(),
        )

        fun restore(values: List<String>) = ProjectMetadataFields(values[0], values[1], values[2], values[3], values[4])
    }
}

/** Baseline and local values travel together, including across automatic project-ID migration. */
internal data class WorktreeFormDraft(
    val selectionRevision: Int,
    val editRevision: Int,
    val baseline: ProjectMetadataFields,
    val metadata: ProjectMetadataFields = baseline,
    val name: String = "",
    val branch: String = "",
    val from: String = "",
    val parent: String = "",
) {
    val hasEdits: Boolean get() = metadata != baseline ||
        name.isNotEmpty() || branch.isNotEmpty() || from.isNotEmpty() || parent.isNotEmpty()

    fun clearCreation() = copy(name = "", branch = "", from = "", parent = "")

    fun rebase(state: WorktreeUiState) = copy(
        selectionRevision = state.projectSelectionRevision,
        editRevision = state.projectEditRevision,
    ).reconcile(state)

    fun savedValues(): List<Any> = listOf(selectionRevision, editRevision) + baseline.savedValues() +
        metadata.savedValues() + listOf(name, branch, from, parent)

    fun reconcile(state: WorktreeUiState): WorktreeFormDraft {
        if (selectionRevision != state.projectSelectionRevision) return from(state)
        val project = state.project ?: return this
        val remote = ProjectMetadataFields.from(project)
        return copy(
            editRevision = state.projectEditRevision,
            baseline = remote,
            metadata = if (editRevision != state.projectEditRevision) remote else metadata.merge(baseline, remote),
        )
    }

    companion object {
        const val SAVED_SIZE = 16

        fun from(state: WorktreeUiState) = WorktreeFormDraft(
            selectionRevision = state.projectSelectionRevision,
            editRevision = state.projectEditRevision,
            baseline = ProjectMetadataFields.from(state.project),
        )

        fun restore(values: List<Any>): WorktreeFormDraft {
            val strings = values.drop(2).map { it as String }
            return WorktreeFormDraft(
                values[0] as Int, values[1] as Int,
                ProjectMetadataFields.restore(strings.take(5)), ProjectMetadataFields.restore(strings.drop(5).take(5)),
                strings[10], strings[11], strings[12], strings[13],
            )
        }
    }
}

internal data class WorktreeDraftScope(val projectId: String, val root: String) {
    fun matches(id: String, directory: String) = projectId == id &&
        (root == directory || root.isNotBlank() && directory.isNotBlank() && sameWorktreeDirectory(root, directory))
}

/** Retains drafts by project, not by display name, and follows authoritative identity migration. */
internal data class WorktreeDraftBook(
    val drafts: Map<WorktreeDraftScope, List<WorktreeFormDraft>> = emptyMap(),
    val scope: WorktreeDraftScope? = null,
    val openRevision: Int = -1,
    val selectionRevision: Int = -1,
    val creationRevision: Int = 0,
) {
    private val currentDrafts get() = drafts[scope].orEmpty()
    val active: WorktreeFormDraft? get() = currentDrafts.firstOrNull()
    val alternatives: List<WorktreeFormDraft> get() = currentDrafts.drop(1)

    fun edit(draft: WorktreeFormDraft): WorktreeDraftBook =
        scope?.let { copy(drafts = drafts + (it to (listOf(draft) + alternatives))) } ?: this

    fun useAlternative(draft: WorktreeFormDraft, state: WorktreeUiState): WorktreeDraftBook {
        val book = reconcile(state)
        if (scope != book.scope || openRevision != book.openRevision || selectionRevision != book.selectionRevision ||
            !state.visible || state.project == null || state.movingSession != null ||
            state.loading || state.working || state.identityResolutionPending
        ) return book
        val key = book.scope ?: return book
        if (draft !in book.alternatives) return book
        val remaining = (listOfNotNull(book.active) + (book.alternatives - draft)).filter { it.hasEdits }
        return book.copy(drafts = book.drafts + (key to (listOf(draft.rebase(state)) + remaining)))
    }

    fun reconcile(state: WorktreeUiState): WorktreeDraftBook {
        if (state.movingSession != null) return this
        val project = state.project ?: return this
        val id = project.id
        val root = project.worktree.ifBlank { project.path }.ifBlank { state.operationDirectory.orEmpty() }
        if (id.isBlank() || root.isBlank()) return copy(scope = null)
        val target = drafts.keys.firstOrNull { it.matches(id, root) } ?: WorktreeDraftScope(id, root)
        val sameSelection = openRevision == state.openRevision && selectionRevision == state.projectSelectionRevision
        val migrated = scope != null && sameSelection && scope.projectId != id &&
            state.previousProjectIdentity == scope.projectId
        val acknowledgedRootChange = scope != null && sameSelection && scope.projectId == id && scope != target &&
            active?.let { it.editRevision < state.projectEditRevision } == true
        val transfer = migrated || acknowledgedRootChange
        val continued = sameSelection && (scope == target || transfer)
        val targetDrafts = drafts[target].orEmpty()
        // Both sets of edits now belong to the verified destination. Keep the in-progress form
        // active and leave the destination's existing edits available as a separate draft.
        val group = if (transfer) currentDrafts + targetDrafts else targetDrafts
        var draft = group.firstOrNull()?.let { if (continued) it.reconcile(state) else it.rebase(state) }
            ?: WorktreeFormDraft.from(state)
        if (continued && creationRevision != state.creationRevision) draft = draft.clearCreation()
        val retained = if (transfer) drafts - requireNotNull(scope) else drafts
        return WorktreeDraftBook(
            retained + (target to (listOf(draft) + group.drop(1).filter { it.hasEdits })),
            target, state.openRevision, state.projectSelectionRevision, state.creationRevision,
        )
    }

    fun savedValues(): List<Any> =
        listOf(1, openRevision, selectionRevision, creationRevision, scope != null,
            scope?.projectId.orEmpty(), scope?.root.orEmpty()) +
            drafts.flatMap { (key, group) ->
                group.flatMap { listOf(key.projectId, key.root) + it.savedValues() }
            }

    companion object {
        fun restore(values: List<Any>): WorktreeDraftBook {
            if (values[0] is Boolean) return restoreLegacy(values)
            return WorktreeDraftBook(
                values.drop(7).chunked(2 + WorktreeFormDraft.SAVED_SIZE).groupBy(
                    keySelector = { WorktreeDraftScope(it[0] as String, it[1] as String) },
                    valueTransform = { WorktreeFormDraft.restore(it.drop(2)) },
                ),
                if (values[4] as Boolean) WorktreeDraftScope(values[5] as String, values[6] as String) else null,
                values[1] as Int, values[2] as Int, values[3] as Int,
            )
        }

        private fun restoreLegacy(values: List<Any>): WorktreeDraftBook {
            val projectId = (values[1] as String).takeIf { values[0] as Boolean }
            val draftId = (values[6] as String).takeIf { values[5] as Boolean }
            val saved = values.drop(7).chunked(1 + WorktreeFormDraft.SAVED_SIZE)
                .associate { (it.first() as String) to WorktreeFormDraft.restore(it.drop(1)) }
            val active = saved[draftId]
            val scope = if (projectId != null && active != null) WorktreeDraftScope(projectId, active.baseline.canonical) else null
            val drafts = buildMap<WorktreeDraftScope, List<WorktreeFormDraft>> {
                if (scope != null && active != null) put(scope, listOf(active))
                saved.forEach { (id, draft) ->
                    if (id != draftId || scope == null) {
                        val root = draft.baseline.canonical
                        val key = keys.firstOrNull { it.matches(id, root) } ?: WorktreeDraftScope(id, root)
                        put(key, get(key).orEmpty() + draft)
                    }
                }
            }
            return WorktreeDraftBook(drafts, scope, values[2] as Int, values[3] as Int, values[4] as Int)
        }
    }
}

internal enum class WorktreePage(val action: WorktreeAction? = null) {
    LIST,
    CREATE(WorktreeAction.CREATE),
    PROJECT(WorktreeAction.SAVE_PROJECT),
    INITIALIZE(WorktreeAction.INITIALIZE),
    REMOVE(WorktreeAction.REMOVE),
    RESET(WorktreeAction.RESET),
}

internal data class WorktreeVisit(
    val openRevision: Int,
    val projectSelectionRevision: Int,
    val step: WorktreePage = WorktreePage.LIST,
    val advancedCreate: Boolean = false,
    val advancedProjectEdit: Boolean = false,
    val provider: String = "git",
    val confirmationDirectory: String? = null,
)

/** The session-list owner keeps the draft book and current visit when the presentation changes. */
internal class WorktreeEditorState(
    initialDrafts: WorktreeDraftBook = WorktreeDraftBook(),
    private val saveDrafts: (WorktreeDraftBook) -> Unit = {},
    private val onVisitChanged: () -> Unit = {},
) {
    var drafts by mutableStateOf(initialDrafts)
        private set

    private var currentVisit by mutableStateOf<WorktreeVisit?>(null)
    var visit: WorktreeVisit?
        get() = currentVisit
        set(value) {
            if (currentVisit == value) return
            currentVisit = value
            onVisitChanged()
        }
    private var lastObserved: WorktreeUiState? = null

    fun visitFor(state: WorktreeUiState): WorktreeVisit =
        visit?.takeIf {
            it.openRevision == state.openRevision && it.projectSelectionRevision == state.projectSelectionRevision
        } ?: WorktreeVisit(state.openRevision, state.projectSelectionRevision)

    fun reconcile(state: WorktreeUiState) {
        val before = lastObserved
        if (before == state) return
        lastObserved = state
        updateDrafts(drafts.reconcile(state))

        val current = visitFor(state)
        val action = current.step.action
        if (before == null || action == null || state.working) return
        val completed = state.completedOperation?.action == action &&
            (before.completedOperation != state.completedOperation || before.working ||
                before.creationRevision != state.creationRevision)
        val awaitingProject = action == WorktreeAction.INITIALIZE && state.identityResolutionPending
        if (completed || awaitingProject) {
            visit = current.copy(
                step = WorktreePage.LIST,
                advancedCreate = current.advancedCreate && action != WorktreeAction.CREATE,
            )
        }
    }

    fun updateDrafts(book: WorktreeDraftBook) {
        if (drafts == book) return
        drafts = book
        saveDrafts(book)
    }
}

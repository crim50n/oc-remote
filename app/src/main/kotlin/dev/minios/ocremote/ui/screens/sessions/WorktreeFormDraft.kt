package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.domain.model.Project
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
    fun clearCreation() = copy(name = "", branch = "", from = "", parent = "")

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

/** Retains drafts by project, not by display name, and follows authoritative identity migration. */
internal data class WorktreeDraftBook(
    val drafts: Map<String, WorktreeFormDraft> = emptyMap(),
    val projectId: String? = null,
    val openRevision: Int = -1,
    val selectionRevision: Int = -1,
    val creationRevision: Int = 0,
    val draftId: String? = projectId,
) {
    val active: WorktreeFormDraft? get() = drafts[draftId]

    fun edit(draft: WorktreeFormDraft): WorktreeDraftBook =
        draftId?.let { copy(drafts = drafts + (it to draft)) } ?: this

    fun reconcile(state: WorktreeUiState): WorktreeDraftBook {
        if (state.movingSession != null) return this
        val id = state.project?.id ?: return this
        val sameSelection = openRevision == state.openRevision && selectionRevision == state.projectSelectionRevision
        val migrated = sameSelection && projectId != null && projectId != id && state.previousProjectIdentity == projectId
        val continued = sameSelection && (projectId == id || migrated)
        // A markerless directory can resolve to an already-known project; don't replace its
        // separately saved draft while the current directory's draft follows the migration.
        val activeId = when {
            migrated && id in drafts -> draftId ?: id
            continued && !migrated -> draftId ?: id
            else -> id
        }
        var draft = if (continued) active else drafts[id]?.copy(
            selectionRevision = state.projectSelectionRevision,
            editRevision = state.projectEditRevision,
        )
        draft = draft?.reconcile(state) ?: WorktreeFormDraft.from(state)
        if (continued && creationRevision != state.creationRevision) draft = draft.clearCreation()
        val retained = if (migrated && activeId != draftId) drafts - requireNotNull(draftId) else drafts
        return WorktreeDraftBook(
            retained + (activeId to draft), id, state.openRevision, state.projectSelectionRevision,
            state.creationRevision, activeId,
        )
    }

    fun savedValues(): List<Any> =
        listOf(projectId != null, projectId.orEmpty(), openRevision, selectionRevision, creationRevision,
            draftId != null, draftId.orEmpty()) +
            drafts.flatMap { (id, draft) -> listOf(id) + draft.savedValues() }

    companion object {
        fun restore(values: List<Any>): WorktreeDraftBook = WorktreeDraftBook(
            values.drop(7).chunked(1 + WorktreeFormDraft.SAVED_SIZE)
                .associate { (it.first() as String) to WorktreeFormDraft.restore(it.drop(1)) },
            (values[1] as String).takeIf { values[0] as Boolean },
            values[2] as Int, values[3] as Int, values[4] as Int,
            (values[6] as String).takeIf { values[5] as Boolean },
        )
    }
}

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
        fun from(state: WorktreeUiState) = WorktreeFormDraft(
            selectionRevision = state.projectSelectionRevision,
            editRevision = state.projectEditRevision,
            baseline = ProjectMetadataFields.from(state.project),
        )
    }
}

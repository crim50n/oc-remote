package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.sameWorktreeDirectory

internal fun Project.worktreeDraftScope(): WorktreeDraftScope? {
    val root = worktree.ifBlank { path }
    return if (id.isNotBlank() && root.isNotBlank()) WorktreeDraftScope(id, root) else null
}

internal fun WorktreeDraftScope.resolve(projects: List<Project>): Project? =
    projects.singleOrNull { it.id == projectId }?.takeIf { project ->
        project.worktreeDraftScope()?.let { matches(it.projectId, it.root) } == true
    }

/** Saved presentation only: never a queued write, response or copy of server metadata. */
internal data class WorktreeVisitSnapshot(
    val project: WorktreeDraftScope?,
    val includeArchived: Boolean,
    val form: WorktreeVisit,
) {
    fun savedValues(serverId: String, revision: String?): ArrayList<Any> = arrayListOf(
        1, serverId, revision.orEmpty(), includeArchived, project?.projectId.orEmpty(), project?.root.orEmpty(),
        form.step.name, form.advancedCreate, form.advancedProjectEdit, form.provider, form.confirmationDirectory.orEmpty(),
    )

    fun validatedForm(state: WorktreeUiState): WorktreeVisit {
        val list = WorktreeVisit(state.openRevision, state.projectSelectionRevision)
        val resolved = project?.resolve(state.projects) ?: return list
        if (!state.visible || state.movingSession != null || state.project != resolved ||
            !state.catalogLoaded || !state.entriesLoaded
        ) return list
        val target = form.confirmationDirectory?.let { directory ->
            state.worktrees.singleOrNull { sameWorktreeDirectory(it.directory, directory) }
                ?.directory?.takeUnless { sameWorktreeDirectory(it, resolved.worktree.ifBlank { resolved.path }) }
        }
        val step = when (form.step) {
            WorktreePage.INITIALIZE -> form.step.takeIf { resolved.vcs.isNullOrBlank() && state.initializedProvider == null }
            WorktreePage.REMOVE -> form.step.takeIf { target != null }
            WorktreePage.RESET -> form.step.takeIf { target != null && !state.v2 }
            else -> form.step
        } ?: WorktreePage.LIST
        return list.copy(
            step = step,
            advancedCreate = state.v2 && form.advancedCreate,
            advancedProjectEdit = state.v2 && form.advancedProjectEdit,
            provider = if (state.v2 && form.provider == "hg") "hg" else "git",
            confirmationDirectory = target.takeIf { step == WorktreePage.REMOVE || step == WorktreePage.RESET },
        )
    }

    companion object {
        fun restore(values: List<Any>?, serverId: String, revision: String?): WorktreeVisitSnapshot? {
            if (values == null || values.size != 11 || values[0] != 1 ||
                values[1] != serverId || values[2] != revision.orEmpty()
            ) return null
            val projectId = (values[4] as? String).takeUnless { it.isNullOrBlank() || it.any(Char::isISOControl) }
            val root = (values[5] as? String).takeUnless { it.isNullOrBlank() || it.any(Char::isISOControl) }
            val project = if (projectId != null && root != null) WorktreeDraftScope(projectId, root) else null
            val step = WorktreePage.entries.firstOrNull { it.name == values[6] } ?: WorktreePage.LIST
            return WorktreeVisitSnapshot(
                project, values[3] as? Boolean ?: false,
                WorktreeVisit(
                    openRevision = 0,
                    projectSelectionRevision = 0,
                    step = step.takeIf { project != null } ?: WorktreePage.LIST,
                    advancedCreate = values[7] as? Boolean ?: false,
                    advancedProjectEdit = values[8] as? Boolean ?: false,
                    provider = (values[9] as? String).takeIf { it == "hg" } ?: "git",
                    confirmationDirectory = (values[10] as? String)
                        .takeUnless { it.isNullOrBlank() || it.any(Char::isISOControl) },
                ),
            )
        }
    }
}

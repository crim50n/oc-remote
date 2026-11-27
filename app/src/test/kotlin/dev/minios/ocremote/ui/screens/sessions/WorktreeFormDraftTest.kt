package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.projectMetadataPatch
import dev.minios.ocremote.domain.model.Project
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class WorktreeFormDraftTest {
    private fun project(id: String = "p", canonical: String = "/before", name: String = "Before",
        icon: String = "old icon", color: String = "blue", start: String = "old start") = Project(
        id = id, worktree = canonical, name = name,
        icon = buildJsonObject { put("override", icon); put("color", color); put("url", "server url"); put("future", 7) },
        commands = buildJsonObject { put("start", start); put("future", true) },
    )

    private fun state(project: Project) = WorktreeUiState(projects = listOf(project), projectId = project.id)

    @Test fun refreshPreservesExplicitClearsAndDirtyCanonicalWhileUpdatingUntouchedNestedFields() {
        val before = state(project())
        var draft = WorktreeFormDraft.from(before).let { it.copy(
            metadata = it.metadata.copy(icon = "", start = "", canonical = "/local"),
        ) }
        val remote = project(canonical = "/remote", name = "Remote", icon = "remote icon", color = "red", start = "remote start")
        draft = draft.reconcile(state(remote))
        assertEquals("Remote", draft.metadata.name)
        assertEquals("red", draft.metadata.color)
        val patch = with(draft.metadata) { projectMetadataPatch(remote, name, icon, color, start, canonical) }
        assertEquals(setOf("canonical", "icon", "commands"), patch.keys)
        assertEquals(JsonPrimitive("/local"), patch["canonical"])
        assertEquals(JsonPrimitive(""), patch["icon"]!!.jsonObject["override"])
        assertEquals(JsonPrimitive("red"), patch["icon"]!!.jsonObject["color"])
        assertEquals(JsonPrimitive("server url"), patch["icon"]!!.jsonObject["url"])
        assertEquals(JsonPrimitive(7), patch["icon"]!!.jsonObject["future"])
        assertEquals(JsonPrimitive(""), patch["commands"]!!.jsonObject["start"])
        assertEquals(JsonPrimitive(true), patch["commands"]!!.jsonObject["future"])
        val later = remote.copy(name = "Later")
        draft = draft.reconcile(state(later))
        assertEquals("Later", draft.metadata.name)
        assertEquals("", draft.metadata.start)
        assertEquals("/local", draft.metadata.canonical)
    }

    @Test fun returningFieldToCurrentBaselineMakesItFollowNextRefresh() {
        var draft = WorktreeFormDraft.from(state(project())).let { it.copy(metadata = it.metadata.copy(name = "Local")) }
        draft = draft.reconcile(state(project(name = "Remote")))
        assertEquals("Local", draft.metadata.name)
        draft = draft.copy(metadata = draft.metadata.copy(name = "Remote"))
            .reconcile(state(project(name = "Latest")))
        assertEquals("Latest", draft.metadata.name)
    }

    @Test fun automaticIdentityMigrationAndTemporaryMissingReadsKeepDraftButExplicitSelectionResetsIt() {
        val before = state(project())
        val draft = WorktreeFormDraft.from(before).let { it.copy(
            metadata = it.metadata.copy(name = "Local", start = "local start"),
            name = "checkout", branch = "feature", from = "main", parent = "/worktrees",
        ) }
        assertEquals(draft, draft.reconcile(before.copy(projects = emptyList(), readError = "Read failed")))
        val migratedState = state(project(id = "global", canonical = "/first", start = "global start"))
        val migrated = draft.reconcile(migratedState)
        assertEquals("Local", migrated.metadata.name)
        assertEquals("local start", migrated.metadata.start)
        assertEquals("/first", migrated.metadata.canonical)
        assertEquals(listOf("checkout", "feature", "main", "/worktrees"),
            listOf(migrated.name, migrated.branch, migrated.from, migrated.parent))
        val selected = migrated.reconcile(migratedState.copy(projectSelectionRevision = 1))
        assertEquals("Before", selected.metadata.name)
        assertEquals("global start", selected.metadata.start)
        assertEquals(listOf("", "", "", ""), listOf(selected.name, selected.branch, selected.from, selected.parent))
    }

    @Test fun acknowledgedSaveReplacesMetadataWithServerNormalizationButRetainsCreationDraft() {
        val before = state(project())
        val draft = WorktreeFormDraft.from(before).let { it.copy(metadata = it.metadata.copy(name = " local "), name = "checkout") }
        assertEquals(draft, draft.reconcile(before.copy(readError = "Save failed")))
        val acknowledged = draft.reconcile(state(project(name = "local")).copy(projectEditRevision = 1, readError = "Worktree read failed"))
        assertEquals("local", acknowledged.metadata.name)
        assertEquals(acknowledged.baseline, acknowledged.metadata)
        assertEquals("checkout", acknowledged.name)
        assertEquals("Next remote", acknowledged.reconcile(state(project(name = "Next remote"))
            .copy(projectEditRevision = 1)).metadata.name)
    }

    @Test fun sameNamedProjectsKeepIndependentDraftsAcrossSwitchesAndRestoration() {
        val first = project(id = "first", name = "Shared", canonical = "/source/one")
        val second = project(id = "second", name = "Shared", canonical = "/source/two")
        val initial = state(first)
        var book = WorktreeDraftBook().reconcile(initial)
        book = book.edit(requireNotNull(book.active).let {
            it.copy(name = "one", branch = "feature/one", metadata = it.metadata.copy(start = "local start"))
        })

        book = book.reconcile(state(second).copy(projectSelectionRevision = 1))
        assertEquals("", book.active?.name)
        book = book.edit(requireNotNull(book.active).copy(name = "two", parent = "/parent"))
        assertEquals(book, WorktreeDraftBook.restore(book.savedValues()))

        val remote = first.copy(name = "Remote")
        book = WorktreeDraftBook.restore(book.savedValues())
            .reconcile(state(remote).copy(projectSelectionRevision = 2, projectEditRevision = 1))
        assertEquals("one", book.active?.name)
        assertEquals("feature/one", book.active?.branch)
        assertEquals("Remote", book.active?.metadata?.name)
        assertEquals("local start", book.active?.metadata?.start)

        book = book.reconcile(state(second).copy(openRevision = 1))
        assertEquals("two", book.active?.name)
        assertEquals("/parent", book.active?.parent)
    }

    @Test fun authoritativeMigrationRetainsDraftAndOnlyAcknowledgedCreateClearsItsCreationFields() {
        val before = state(project())
        var book = WorktreeDraftBook().reconcile(before)
        book = book.edit(requireNotNull(book.active).let {
            it.copy(name = "checkout", from = "/source", metadata = it.metadata.copy(name = "Local"))
        })
        val failed = before.copy(operationFailure = WorktreeOperationFailure(
            WorktreeOperation(WorktreeAction.CREATE, "/before"), "Fixture failure",
        ))
        assertEquals(book, book.reconcile(failed))

        val migrated = state(project(id = "repository", canonical = "/remote")).copy(previousProjectIdentity = "p")
        book = book.reconcile(migrated)
        assertEquals("checkout", book.active?.name)
        assertEquals("/source", book.active?.from)
        assertEquals("/remote", book.active?.metadata?.canonical)

        book = book.reconcile(migrated.copy(creationRevision = 1, createdDirectory = "/created"))
        assertEquals("", book.active?.name)
        assertEquals("", book.active?.from)
        assertEquals("Local", book.active?.metadata?.name)
    }
}

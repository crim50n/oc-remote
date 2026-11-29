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

    private fun state(project: Project) = WorktreeUiState(visible = true, projects = listOf(project), projectId = project.id)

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

    @Test fun collidingMigrationRetainsBothDraftsAcrossReopenAndChoosingEither() {
        val destination = project(id = "repository", canonical = "/first")
        val origin = project(id = "markerless", canonical = "/second")
        var book = WorktreeDraftBook().reconcile(state(destination))
        book = book.edit(requireNotNull(book.active).let {
            it.copy(name = "destination checkout", metadata = it.metadata.copy(icon = "", name = "Destination edit"))
        })
        book = book.reconcile(state(origin).copy(projectSelectionRevision = 1))
        book = book.edit(requireNotNull(book.active).let {
            it.copy(name = "origin checkout", branch = "feature/origin", metadata = it.metadata.copy(start = "origin start"))
        })
        book = book.reconcile(state(destination).copy(
            projectSelectionRevision = 1,
            previousProjectIdentity = origin.id,
            operationDirectory = origin.worktree,
        ))
        assertEquals("origin checkout", book.active?.name)
        assertEquals("destination checkout", book.alternatives.single().name)

        val reopened = state(destination.copy(name = "Remote rename", commands = buildJsonObject { put("start", "latest") }))
            .copy(openRevision = 1, projectEditRevision = 2)
        book = WorktreeDraftBook.restore(book.savedValues()).reconcile(reopened)
        assertEquals("origin checkout", book.active?.name)
        assertEquals("Remote rename", book.active?.metadata?.name)
        assertEquals("origin start", book.active?.metadata?.start)

        book = book.useAlternative(book.alternatives.single(), reopened)
        assertEquals("destination checkout", book.active?.name)
        assertEquals("Destination edit", book.active?.metadata?.name)
        assertEquals("", book.active?.metadata?.icon)
        assertEquals("latest", book.active?.metadata?.start)
        assertEquals("", book.active?.branch)

        book = WorktreeDraftBook.restore(book.savedValues()).reconcile(reopened.copy(openRevision = 2))
        assertEquals("destination checkout", book.active?.name)
        book = book.useAlternative(book.alternatives.single(), reopened.copy(openRevision = 2))
        assertEquals("origin checkout", book.active?.name)
        assertEquals("feature/origin", book.active?.branch)
        assertEquals("origin start", book.active?.metadata?.start)
        assertEquals("destination checkout", book.alternatives.single().name)

        book = book.reconcile(reopened.copy(openRevision = 2, creationRevision = 1))
        assertEquals("", book.active?.name)
        assertEquals("destination checkout", book.alternatives.single().name)
    }

    @Test fun migratedDraftsOnlyFollowTheVerifiedProjectAndRootAcrossSwitches() {
        val destination = project(id = "target", canonical = "/one", name = "Shared")
        val origin = project(id = "old", canonical = "/two", name = "Shared")
        val other = project(id = "unrelated", canonical = destination.worktree, name = "Shared")
        var book = WorktreeDraftBook().reconcile(state(destination))
        book = book.edit(requireNotNull(book.active).copy(name = "existing"))
        book = book.reconcile(state(origin).copy(projectSelectionRevision = 1))
        book = book.edit(requireNotNull(book.active).copy(name = "migrated"))
        book = book.reconcile(state(destination).copy(projectSelectionRevision = 1, previousProjectIdentity = origin.id))
        val staleOption = book.alternatives.single()

        fun assertFresh(project: Project, revision: Int) {
            book = book.useAlternative(staleOption, state(project).copy(projectSelectionRevision = revision))
            assertEquals("", book.active?.name)
            assertTrue(book.alternatives.isEmpty())
        }
        assertFresh(origin, 2) // The old catalog entry may remain visible even after migration.
        assertFresh(other, 3) // Same display name and directory do not establish an identity.
        assertFresh(destination.copy(worktree = "/unrelated-root"), 4) // A recycled ID cannot see the old root's drafts.
        val switchedBack = state(destination.copy(worktree = "/one/")).copy(projectSelectionRevision = 5)
        book = book.reconcile(switchedBack)
        assertEquals("migrated", book.active?.name)
        book = book.useAlternative(book.alternatives.single(), switchedBack)
        assertEquals("existing", book.active?.name)
        assertEquals("migrated", book.alternatives.single().name)
    }

    @Test fun legacySavedCollisionCanRecoverBothDraftsUnderTheVerifiedDestination() {
        val destination = project(id = "target", canonical = "/destination")
        val selected = state(destination)
        val baseline = WorktreeFormDraft.from(selected)
        val oldSavedValues = listOf(true, destination.id, 0, 0, 0, true, "old") +
            (listOf(destination.id) + baseline.copy(name = "existing").savedValues()) +
            (listOf("old") + baseline.copy(name = "migrated").savedValues())
        val reopened = selected.copy(openRevision = 1)
        var book = WorktreeDraftBook.restore(oldSavedValues).reconcile(reopened)
        assertEquals("migrated", book.active?.name)
        book = book.useAlternative(book.alternatives.single(), reopened)
        assertEquals("existing", book.active?.name)
        assertEquals("migrated", book.alternatives.single().name)
    }

    @Test fun savedVisitOnlyRebindsAnExactProfileAndFreshUnambiguousRepository() {
        val repository = project(id = "last-project", canonical = "/saved/checkout")
        val form = WorktreeVisit(7, 5, step = WorktreePage.CREATE, advancedCreate = true)
        val saved = WorktreeVisitSnapshot(repository.worktreeDraftScope(), includeArchived = true, form = form)
            .savedValues("profile", "revision")
        assertNull(WorktreeVisitSnapshot.restore(saved, "other-profile", "revision"))
        assertNull(WorktreeVisitSnapshot.restore(saved, "profile", "other-revision"))
        val restored = requireNotNull(WorktreeVisitSnapshot.restore(saved, "profile", "revision"))
        assertTrue(restored.includeArchived)

        val live = state(repository).copy(
            v2 = true, catalogLoaded = true, entriesLoaded = true, openRevision = 1, projectSelectionRevision = 0,
        )
        assertEquals(form.copy(openRevision = 1, projectSelectionRevision = 0), restored.validatedForm(live))
        val fallback = WorktreeVisit(openRevision = 1, projectSelectionRevision = 0)
        assertEquals(fallback, restored.validatedForm(live.copy(entriesLoaded = false)))
        val recycled = repository.copy(worktree = "/different/checkout")
        assertEquals(fallback, restored.validatedForm(live.copy(projects = listOf(recycled))))
        assertEquals(fallback, restored.validatedForm(live.copy(projects = listOf(repository, recycled))))
    }
}

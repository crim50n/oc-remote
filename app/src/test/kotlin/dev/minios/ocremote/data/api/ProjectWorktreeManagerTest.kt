package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.WorkspaceWorktree
import dev.minios.ocremote.domain.model.sameWorktreeDirectory
import dev.minios.ocremote.ui.screens.sessions.WorktreeManager
import dev.minios.ocremote.ui.screens.sessions.WorktreeUiState
import dev.minios.ocremote.ui.screens.sessions.WorktreeDraftBook
import dev.minios.ocremote.ui.screens.sessions.WorktreeFormDraft
import dev.minios.ocremote.ui.screens.sessions.WorktreeAction
import dev.minios.ocremote.ui.screens.sessions.WorktreeMoveOutcome
import dev.minios.ocremote.ui.screens.sessions.WorktreeOperation
import dev.minios.ocremote.ui.screens.sessions.WorktreeRead
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectWorktreeManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://project-manager.example", "Bearer fixture")
    private val original = """{"id":"p","canonical":"/old","name":"Keep","icon":{"url":"original","override":"custom","color":"blue","future":7},"commands":{"start":"run","future":true}}"""

    private suspend fun withManager(
        v2: Boolean = true,
        onMoved: (Session) -> Unit = {},
        handler: suspend (HttpRequestData) -> FixtureResponse,
        block: suspend (WorktreeManager, FixtureEngine, List<Pair<Project, Project>>) -> Unit,
    ) {
        ServerProtocolRegistry.clear()
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> if (v2) FixtureResponse("""{"version":"2.2.5"}""") else FixtureResponse("", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                else -> handler(request)
            }
        }
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
            val updates = mutableListOf<Pair<Project, Project>>()
            val manager = WorktreeManager(scope, api, conn, { true },
                onProjectUpdated = { previous, next -> updates += previous to next },
                canEditCanonical = { true }, onMoved = onMoved)
            try { block(manager, engine, updates) }
            finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    private suspend fun WorktreeManager.idle(): WorktreeUiState = withTimeout(5_000) {
        state.first { !it.loading && !it.working }
    }

    @Test fun acknowledgedCanonicalUpdateRefreshesRootAndSelectorsButFailedSaveKeepsEditorRevision() = runBlocking {
        var reject = true
        val patchStarted = CompletableDeferred<Unit>()
        val acknowledge = CompletableDeferred<Unit>()
        val canonical = "C:\\Projects\\new checkout"
        val updated = json.parseToJsonElement(original).jsonObject.let {
            JsonObject(it + ("canonical" to JsonPrimitive(canonical)))
        }.toString()
        withManager(handler = { request ->
            when {
                request.method == HttpMethod.Patch -> {
                    assertEquals(buildJsonObject { put("canonical", canonical) }, request.jsonBody(json))
                    if (reject) FixtureResponse("""{"_tag":"InvalidRequestError"}""", 400)
                    else { patchStarted.complete(Unit); acknowledge.await(); FixtureResponse(updated) }
                }
                request.url.encodedPath == "/api/project" -> FixtureResponse("[$original]")
                request.url.encodedPath == "/api/worktree" -> {
                    assertEquals("p", request.url.parameters["projectID"])
                    FixtureResponse("""[{"directory":"/sandbox"}]""")
                }
                else -> error("Unexpected project route: ${request.url.encodedPath}")
            }
        }) { manager, engine, updates ->
            manager.open()
            val before = manager.idle()
            manager.updateProject("Keep", "custom", "blue", "run", canonical)
            val failed = manager.idle()
            assertNotNull(failed.error)
            assertEquals(before.project, failed.project)
            assertEquals(before.projectEditRevision, failed.projectEditRevision)
            assertTrue(updates.isEmpty())
            reject = false
            manager.updateProject("Keep", "custom", "blue", "run", canonical)
            withTimeout(5_000) { patchStarted.await() }
            assertEquals("/old", manager.state.value.project?.worktree)
            acknowledge.complete(Unit)
            val saved = manager.idle()
            assertNull(saved.error)
            assertEquals(canonical, saved.project?.worktree)
            assertEquals(canonical, saved.project?.directory)
            assertEquals(before.projectEditRevision + 1, saved.projectEditRevision)
            assertEquals(JsonPrimitive(7), saved.project?.icon?.get("future"))
            assertEquals(JsonPrimitive(true), saved.project?.commands?.get("future"))
            assertEquals(listOf("/sandbox"), saved.worktrees.map { it.directory })
            assertEquals(canonical, updates.single().second.worktree)
            assertEquals("/api/worktree", engine.requests.last().url.encodedPath)
        }
    }

    @Test fun acknowledgedUpdateSurvivesDependentReadFailureAndRefreshRetriesOnlyReads() = runBlocking {
        var patched = false
        var failRead = true
        val updated = original.replace("/old", "/new")
        withManager(handler = { request ->
            when {
                request.method == HttpMethod.Patch -> { patched = true; FixtureResponse(updated) }
                request.url.encodedPath == "/api/project" -> FixtureResponse("[${if (patched) updated else original}]")
                request.url.encodedPath == "/api/worktree" ->
                    if (patched && failRead) FixtureResponse("{}", 500) else FixtureResponse("[]")
                else -> error("Unexpected route")
            }
        }) { manager, engine, updates ->
            manager.open(); manager.idle()
            manager.updateProject("Keep", "custom", "blue", "run", "/new")
            val failedRead = manager.idle()
            assertNotNull(failedRead.error)
            assertEquals("/new", failedRead.project?.worktree)
            assertEquals("/new", updates.single().second.directory)
            assertTrue(failedRead.worktrees.isEmpty())
            failRead = false
            manager.refresh()
            assertNull(manager.idle().error)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Patch })
        }
    }

    @Test fun archivedToggleKeepsSelectionThenFallsBackWhenArchivedProjectIsExcluded() = runBlocking {
        val archived = """{"id":"archived","canonical":"/gone","time":{"archived":123}}"""
        withManager(handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> FixtureResponse(if (request.url.parameters["archived"] == "true") "[$original,$archived]" else "[$original]")
                "/api/worktree" -> FixtureResponse("[]")
                else -> error("Unexpected route")
            }
        }) { manager, engine, _ ->
            manager.open(); manager.idle()
            manager.includeArchived(true)
            val included = manager.idle()
            assertEquals("p", included.projectId)
            assertTrue(included.projects.last().isArchived)
            manager.select(included.projects.last()); manager.idle()
            manager.includeArchived(false)
            val excluded = manager.idle()
            assertEquals("p", excluded.projectId)
            assertFalse(excluded.includeArchived)
            assertEquals(1, excluded.projects.size)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }

    @Test fun mercurialInitReconcilesChangedProjectIdAndRefreshesWorktrees() = runBlocking {
        var initialized = false
        withManager(handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> FixtureResponse(if (initialized) """[{"id":"repo","canonical":"/old","vcs":"hg"}]""" else "[$original]")
                "/api/location" -> FixtureResponse("""{"directory":"/old","project":{"id":"repo","directory":"/old","canonical":"/old"}}""")
                "/api/vcs/init" -> {
                    assertEquals("hg", request.url.parameters["provider"])
                    assertEquals("/old", request.headers["x-opencode-directory"])
                    initialized = true
                    FixtureResponse("", 204)
                }
                "/api/worktree" -> {
                    assertEquals(if (initialized) "repo" else "p", request.url.parameters["projectID"])
                    FixtureResponse("[]")
                }
                else -> error("Unexpected route")
            }
        }) { manager, _, updates ->
            manager.open(); manager.idle()
            manager.initializeVcs("hg")
            val result = manager.idle()
            assertNull(result.error)
            assertEquals("repo", result.projectId)
            assertEquals("hg", result.project?.vcs)
            assertEquals("p", updates.single().first.id)
            assertEquals("repo", updates.single().second.id)
        }
    }

    @Test fun initAcknowledgementWithFailedCatalogReadCanRefreshWithoutReinitializing() = runBlocking {
        var initialized = false
        var failCatalog = true
        withManager(handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> when {
                    !initialized -> FixtureResponse("[$original]")
                    failCatalog -> FixtureResponse("{}", 500)
                    // An unrelated project precedes the newly initialized one.
                    else -> FixtureResponse("""[{"id":"other","canonical":"/other"},{"id":"repo","canonical":"/old","vcs":"hg"}]""")
                }
                "/api/vcs/init" -> { initialized = true; FixtureResponse("", 204) }
                "/api/location" -> FixtureResponse("""{"directory":"/old","project":{"id":"repo","directory":"/old","canonical":"/old"}}""")
                "/api/worktree" -> FixtureResponse("[]")
                else -> error("Unexpected route")
            }
        }) { manager, engine, _ ->
            manager.open(); manager.idle()
            manager.initializeVcs("hg")
            assertNotNull(manager.idle().error)
            assertEquals("hg", manager.state.value.initializedProvider)
            manager.initializeVcs("hg"); manager.idle()
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            failCatalog = false
            manager.refresh()
            assertEquals("repo", manager.idle().projectId)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        }
    }

    @Test fun legacyFacadeIgnoresArchivedFilterAndRejectsCanonicalAndMercurial() = runBlocking {
        withManager(v2 = false, handler = { request ->
            when (request.url.encodedPath) {
                "/project" -> {
                    assertNull(request.url.parameters["archived"])
                    FixtureResponse("""[{"id":"p","worktree":"/old"}]""")
                }
                "/experimental/worktree" -> FixtureResponse("[]")
                else -> error("Unexpected V1 mutation: ${request.url.encodedPath}")
            }
        }) { manager, engine, _ ->
            manager.open(Session(id = "s", projectId = "p", time = Session.Time(1, 1))); manager.idle()
            // Move-dialog refresh asks the facade to include archived projects. V1 must
            // continue sending its original list contract without an archived query.
            manager.refresh(); manager.idle()
            assertEquals(2, engine.requests.count { it.url.encodedPath == "/project" })
            assertFalse(manager.state.value.v2)
            manager.includeArchived(true)
            assertFalse(manager.state.value.includeArchived)
            manager.updateProject("", "", "", "", "C:\\new")
            assertNotNull(manager.idle().error)
            assertEquals("/old", manager.state.value.project?.worktree)
            manager.initializeVcs("hg")
            assertNotNull(manager.idle().error)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }

    @Test fun missingInitializedProjectKeepsItsDirectoryInsteadOfSelectingAnUnrelatedProject() = runBlocking {
        var initialized = false
        var catalogReady = false
        withManager(handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> FixtureResponse(when {
                    !initialized -> "[$original]"
                    !catalogReady -> """[{"id":"other","canonical":"/other"}]"""
                    else -> """[{"id":"other","canonical":"/other"},{"id":"repo","canonical":"/old","vcs":"hg"}]"""
                })
                "/api/vcs/init" -> { initialized = true; FixtureResponse("", 204) }
                "/api/location" -> FixtureResponse("""{"directory":"/old","project":{"id":"repo","directory":"/old","canonical":"/old"}}""")
                "/api/worktree" -> FixtureResponse("[]")
                else -> error("Unexpected route")
            }
        }) { manager, engine, _ ->
            manager.open(); manager.idle()
            manager.initializeVcs("hg"); manager.idle()
            assertEquals("/old", manager.state.value.project?.worktree)
            assertEquals("hg", manager.state.value.initializedProvider)
            manager.refresh(); manager.idle()
            assertEquals("p", manager.state.value.projectId)
            catalogReady = true
            manager.refresh()
            assertEquals("repo", manager.idle().projectId)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        }
    }

    @Test fun failedArchiveListRefreshRetainsSelectionAndEditorRevision() = runBlocking {
        withManager(handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> if (request.url.parameters["archived"] == "true") FixtureResponse("{}", 500)
                    else FixtureResponse("[$original]")
                "/api/worktree" -> FixtureResponse("[]")
                else -> error("Unexpected route")
            }
        }) { manager, engine, _ ->
            manager.open()
            val before = manager.idle()
            manager.includeArchived(true)
            val failed = manager.idle()
            assertNotNull(failed.error)
            assertEquals(before.projects, failed.projects)
            assertEquals(before.projectId, failed.projectId)
            assertEquals(before.projectEditRevision, failed.projectEditRevision)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }

    @Test fun markerlessInitUsesLocationIdentityWithAnotherCanonicalAndKeepsOperationDirectoryAndDrafts() = runBlocking {
        for (provider in listOf("git", "hg")) {
            var initialized = false
            var failLocation = true
            var expectedWorktreeId = "second"
            val second = """{"id":"second","canonical":"/second","name":"Before"}"""
            val global = """{"id":"global","canonical":"/first","name":"Global","vcs":"$provider","commands":{"start":"remote start"}}"""
            withManager(handler = { request ->
                when (request.url.encodedPath) {
                    // Keep the obsolete identity and a canonical-match decoy in the catalog.
                    // Neither ordering nor canonical equality can identify the initialized project.
                    "/api/project" -> FixtureResponse(if (initialized)
                        """[$second,{"id":"decoy","canonical":"/second","vcs":"$provider"},$global]""" else "[$second,$global]")
                    "/api/vcs/init" -> {
                        assertEquals("/second", request.headers["x-opencode-directory"])
                        assertEquals(provider, request.url.parameters["provider"])
                        initialized = true
                        FixtureResponse("", 204)
                    }
                    "/api/location" -> {
                        assertEquals("Bearer fixture", request.headers["Authorization"])
                        assertEquals("/second", request.headers["x-opencode-directory"])
                        if (failLocation) FixtureResponse("{}", 500)
                        else FixtureResponse("""{"directory":"/second","project":{"id":"global","directory":"/second","canonical":"/first"}}""")
                    }
                    "/api/worktree" -> {
                        assertEquals(expectedWorktreeId, request.url.parameters["projectID"])
                        FixtureResponse("[]")
                    }
                    else -> error("Unexpected route: ${request.url}")
                }
            }) { manager, engine, updates ->
                manager.open()
                val opened = manager.idle()
                var draft = WorktreeFormDraft.from(opened).let { it.copy(
                    metadata = it.metadata.copy(name = "Local name", start = "local start"),
                    name = "checkout", branch = "feature", from = "main", parent = "/worktrees",
                ) }
                manager.initializeVcs(provider)
                val failedRead = manager.idle()
                assertNotNull(failedRead.error)
                assertEquals("second", failedRead.projectId)
                assertEquals(provider, failedRead.initializedProvider)
                assertEquals(draft, draft.reconcile(failedRead))
                assertTrue(updates.isEmpty())
                manager.initializeVcs(provider); manager.idle()
                failLocation = false
                expectedWorktreeId = "global"
                manager.refresh()
                val migrated = manager.idle()
                assertNull(migrated.error)
                assertEquals("global", migrated.projectId)
                assertEquals("/first", migrated.project?.worktree)
                assertEquals("/second", migrated.operationDirectory)
                assertEquals(opened.projectSelectionRevision, migrated.projectSelectionRevision)
                assertEquals("global", updates.single().second.id)
                draft = draft.reconcile(migrated)
                assertEquals("Local name", draft.metadata.name)
                assertEquals("local start", draft.metadata.start)
                assertEquals("/first", draft.metadata.canonical)
                assertEquals(listOf("checkout", "feature", "main", "/worktrees"), listOf(draft.name, draft.branch, draft.from, draft.parent))
                manager.refresh(); assertNull(manager.idle().error)
                assertEquals("/second", manager.state.value.operationDirectory)
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
                expectedWorktreeId = "second"
                manager.select(migrated.projects.first { it.id == "second" })
                val selected = manager.idle()
                val switched = draft.reconcile(selected)
                assertEquals("Before", switched.metadata.name)
                assertEquals("", switched.name)
                assertEquals("", switched.metadata.start)
                assertNotEquals(migrated.projectSelectionRevision, selected.projectSelectionRevision)
            }
        }
    }

    @Test fun refreshMergesUntouchedMetadataAndNameOnlySaveCannotRollItBackEvenAfterFailures() = runBlocking {
        var refreshed = false
        var rejectSave = true
        var patched = false
        // Metadata changes in the same repository; a different root is a different draft scope.
        val remote = """{"id":"p","canonical":"/old","name":"Remote","icon":{"url":"new-url","override":"new-icon","color":"red","future":8},"commands":{"start":"new start","future":false}}"""
        withManager(handler = { request ->
            when {
                request.method == HttpMethod.Patch -> {
                    assertEquals(buildJsonObject { put("name", "Local name") }, request.jsonBody(json))
                    if (rejectSave) FixtureResponse("{}", 409)
                    else { patched = true; FixtureResponse(remote.replace("Remote", "Local name")) }
                }
                request.url.encodedPath == "/api/project" -> FixtureResponse("[${if (refreshed) remote else original}]")
                request.url.encodedPath == "/api/worktree" -> if (patched) FixtureResponse("{}", 500) else FixtureResponse("[]")
                else -> error("Unexpected route: ${request.url}")
            }
        }) { manager, engine, _ ->
            manager.open()
            val initial = manager.idle()
            var draft = WorktreeFormDraft.from(initial).let {
                it.copy(metadata = it.metadata.copy(name = "Local name"), name = "keep checkout")
            }
            refreshed = true
            manager.refresh()
            val latest = manager.idle()
            assertEquals(initial.projectSelectionRevision, latest.projectSelectionRevision)
            draft = draft.reconcile(latest)
            assertEquals("/old", draft.metadata.canonical)
            assertEquals("new start", draft.metadata.start)
            assertEquals("new-icon", draft.metadata.icon)
            assertEquals("red", draft.metadata.color)
            fun save() = with(draft.metadata) { manager.updateProject(name, icon, color, start, canonical) }
            save()
            val failedSave = manager.idle()
            assertNotNull(failedSave.error)
            assertEquals(draft, draft.reconcile(failedSave))
            rejectSave = false
            save()
            val failedDependentRead = manager.idle()
            assertNotNull(failedDependentRead.error)
            draft = draft.reconcile(failedDependentRead)
            assertEquals("Local name", draft.baseline.name)
            assertEquals(draft.baseline, draft.metadata)
            assertEquals("keep checkout", draft.name)
            assertEquals(JsonPrimitive(8), failedDependentRead.project?.icon?.get("future"))
            assertEquals("/old", failedDependentRead.project?.worktree)
            assertEquals(2, engine.requests.count { it.method == HttpMethod.Patch })
        }
    }

    @Test fun refreshedRootWithReusedIdDoesNotInheritUnsavedEdits() = runBlocking {
        var projectPayload = original
        withManager(handler = { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/project" -> FixtureResponse("[$projectPayload]")
                "/api/worktree" -> FixtureResponse("[]")
                else -> error("Unexpected route: ${request.url}")
            }
        }) { manager, _, _ ->
            manager.open()
            val before = manager.idle()
            var drafts = WorktreeDraftBook().reconcile(before)
            drafts = drafts.edit(requireNotNull(drafts.active).let {
                it.copy(name = "private checkout", metadata = it.metadata.copy(name = "Local name"))
            })

            projectPayload = original.replace("/old", "/new").replace("\"Keep\"", "\"Replacement repo\"")
            manager.refresh()
            val changed = manager.idle()
            assertNull(changed.error)
            assertEquals(before.projectId, changed.projectId)
            assertEquals("/new", changed.project?.worktree)
            assertEquals(before.projectSelectionRevision + 1, changed.projectSelectionRevision)
            drafts = drafts.reconcile(changed)
            val fresh = requireNotNull(drafts.active)
            assertEquals("", fresh.name)
            assertEquals("Replacement repo", fresh.metadata.name)
            assertEquals("/new", fresh.metadata.canonical)

            projectPayload = original
            manager.refresh()
            val returned = manager.idle()
            assertNull(returned.error)
            val recovered = requireNotNull(drafts.reconcile(returned).active)
            assertEquals("private checkout", recovered.name)
            assertEquals("Local name", recovered.metadata.name)
            assertEquals("/old", recovered.metadata.canonical)
        }
    }

    @Test fun failedInitKeepsDraftAndAcknowledgedIdentitySurvivesWorktreeReadFailureOnBothProtocols() = runBlocking {
        for (v2 in listOf(false, true)) {
            var rejectInit = true
            var initialized = false
            var failWorktrees = true
            val rootField = if (v2) "canonical" else "worktree"
            val before = """{"id":"p","$rootField":"/second","name":"Before","commands":{"start":"before start"}}"""
            val after = """{"id":"repo","$rootField":"/second","name":"Remote","vcs":"git","commands":{"start":"remote start"}}"""
            withManager(v2, handler = { request ->
                when (request.url.encodedPath) {
                    "/api/project", "/project" -> FixtureResponse("[${if (initialized) after else before}]")
                    "/api/vcs/init", "/project/git/init" -> {
                        assertEquals("/second", request.headers["x-opencode-directory"])
                        if (rejectInit) FixtureResponse("{}", 400)
                        else { initialized = true; FixtureResponse(if (v2) "" else after, if (v2) 204 else 200) }
                    }
                    "/api/location" -> {
                        assertTrue(v2)
                        assertEquals("/second", request.headers["x-opencode-directory"])
                        FixtureResponse("""{"directory":"/second","project":{"id":"repo","directory":"/second","canonical":"/second"}}""")
                    }
                    "/project/current" -> {
                        assertFalse(v2)
                        assertEquals("/second", request.headers["x-opencode-directory"])
                        assertEquals("/second", request.url.parameters["directory"])
                        FixtureResponse(after)
                    }
                    "/api/worktree", "/experimental/worktree" -> {
                        if (initialized && failWorktrees) FixtureResponse("{}", 500) else FixtureResponse("[]")
                    }
                    else -> error("Unexpected project route: ${request.url}")
                }
            }) { manager, engine, updates ->
                manager.open()
                val opened = manager.idle()
                var draft = WorktreeFormDraft.from(opened).let { it.copy(
                    metadata = it.metadata.copy(name = "Local", start = "local start"), name = "checkout",
                ) }
                manager.initializeGit()
                val failedInit = manager.idle()
                assertNotNull(failedInit.error)
                assertNull(failedInit.initializedProvider)
                assertFalse(failedInit.identityResolutionPending)
                assertEquals(draft, draft.reconcile(failedInit))
                assertTrue(updates.isEmpty())
                rejectInit = false
                manager.initializeGit()
                val failedRead = manager.idle()
                assertNotNull(failedRead.error)
                assertEquals("repo", failedRead.projectId)
                assertEquals("git", failedRead.initializedProvider)
                assertFalse(failedRead.identityResolutionPending)
                assertEquals(opened.projectSelectionRevision, failedRead.projectSelectionRevision)
                assertEquals(opened.projectEditRevision, failedRead.projectEditRevision)
                assertEquals("repo", updates.single().second.id)
                draft = draft.reconcile(failedRead)
                assertEquals("Local", draft.metadata.name)
                assertEquals("local start", draft.metadata.start)
                assertEquals("checkout", draft.name)
                failWorktrees = false
                manager.refresh()
                val recovered = manager.idle()
                assertNull(recovered.error)
                assertEquals(draft, draft.reconcile(recovered))
                assertEquals(2, engine.requests.count { it.method == HttpMethod.Post })
            }
        }
    }

    @Test fun pendingIdentityBlocksOldProjectMutationsAndPreservesDraftUntilAuthoritativeRefreshAllowsSave() = runBlocking {
        for (v2 in listOf(false, true)) for (failure in listOf("location", "catalog", "missing")) {
            var initialized = false
            var unresolved = true
            val rootField = if (v2) "canonical" else "worktree"
            val before = original.replace("canonical", rootField).replace("/old", "/second")
            val after = before.replace("\"p\"", "\"global\"").replace("/second", "/first")
                .replace("\"Keep\"", "\"Remote\"")
            val savedResponse = after.replace("\"Remote\"", "\"Local\"").replace("\"run\"", "\"local start\"")
            val resolutionStarted = CompletableDeferred<Unit>()
            val allowResolution = CompletableDeferred<Unit>()
            withManager(v2, handler = { request ->
                when {
                    request.method == HttpMethod.Patch -> {
                        // A buggy manager would accept this response and mark the draft clean on the old ID.
                        if (request.url.encodedPath.endsWith("/p")) FixtureResponse(before)
                        else {
                            assertEquals(if (v2) "/api/project/global" else "/project/global", request.url.encodedPath)
                            assertEquals(buildJsonObject {
                                put("name", "Local")
                                putJsonObject("commands") { put("start", "local start"); put("future", true) }
                            }, request.jsonBody(json))
                            FixtureResponse(savedResponse)
                        }
                    }
                    request.url.encodedPath in listOf("/api/project", "/project") -> when {
                        initialized && unresolved && failure == "catalog" -> FixtureResponse("{}", 500)
                        !initialized || unresolved && failure == "missing" -> FixtureResponse("[$before]")
                        else -> FixtureResponse("[$before,$after]")
                    }
                    request.url.encodedPath in listOf("/api/vcs/init", "/project/git/init") -> {
                        initialized = true
                        FixtureResponse(if (v2) "" else after, if (v2) 204 else 200)
                    }
                    request.url.encodedPath in listOf("/api/location", "/project/current") -> {
                        assertEquals("/second", request.headers["x-opencode-directory"])
                        resolutionStarted.complete(Unit)
                        allowResolution.await()
                        if (unresolved && failure == "location") FixtureResponse("{}", 500)
                        else FixtureResponse(if (v2)
                            """{"directory":"/second","project":{"id":"global","directory":"/second","canonical":"/first"}}"""
                            else after)
                    }
                    request.url.encodedPath in listOf("/api/worktree", "/experimental/worktree") ->
                        // Failure after identity acceptance must not leave mutations blocked.
                        if (initialized && !unresolved) FixtureResponse("{}", 500) else FixtureResponse("[]")
                    else -> FixtureResponse("{}", 500)
                }
            }) { manager, engine, updates ->
                manager.open()
                val opened = manager.idle()
                var draft = WorktreeFormDraft.from(opened).let { it.copy(
                    metadata = it.metadata.copy(name = "Local", start = "local start"),
                    name = "checkout", branch = "feature", from = "main", parent = "/worktrees",
                ) }
                fun save() = with(draft.metadata) { manager.updateProject(name, icon, color, start, canonical) }
                manager.initializeGit()
                withTimeout(5_000) { resolutionStarted.await() }
                assertTrue(manager.state.value.working)
                assertTrue(manager.state.value.identityResolutionPending)
                allowResolution.complete(Unit)
                val pending = manager.idle()
                assertTrue(pending.identityResolutionPending)
                assertEquals("git", pending.initializedProvider)
                assertEquals("p", pending.projectId)
                assertNotNull(pending.error)
                val requestsBeforeBlockedOperations = engine.requests.size
                save()
                manager.idle()
                manager.create(draft.name, draft.branch, draft.from, draft.parent)
                manager.idle()
                manager.remove(WorkspaceWorktree("/sandbox"))
                manager.idle()
                manager.reset(WorkspaceWorktree("/sandbox"))
                manager.idle()
                manager.initializeGit()
                manager.idle()
                assertEquals(requestsBeforeBlockedOperations, engine.requests.size)
                assertEquals(opened.projectEditRevision, manager.state.value.projectEditRevision)
                assertEquals(draft, draft.reconcile(manager.state.value))
                assertTrue(updates.isEmpty())
                // A failed refresh keeps the guard; the next successful resolution clears it.
                manager.refresh()
                assertTrue(manager.idle().identityResolutionPending)
                manager.close()
                manager.open()
                val reopened = manager.idle()
                assertTrue(reopened.visible)
                assertTrue(reopened.identityResolutionPending)
                assertEquals(draft, draft.reconcile(reopened))
                assertEquals(opened.projectEditRevision, reopened.projectEditRevision)
                unresolved = false
                manager.refresh()
                val resolved = manager.idle()
                assertNotNull(resolved.error) // only the dependent worktree read failed
                assertFalse(resolved.identityResolutionPending)
                assertEquals("git", resolved.initializedProvider)
                assertEquals("global", resolved.projectId)
                assertEquals("/second", resolved.operationDirectory)
                assertEquals(opened.projectEditRevision, resolved.projectEditRevision)
                draft = draft.reconcile(resolved)
                assertEquals("Local", draft.metadata.name)
                assertEquals("local start", draft.metadata.start)
                assertEquals("/first", draft.metadata.canonical)
                assertEquals(listOf("checkout", "feature", "main", "/worktrees"),
                    listOf(draft.name, draft.branch, draft.from, draft.parent))
                save()
                val saved = manager.idle()
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Patch })
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
                assertEquals(opened.projectEditRevision + 1, saved.projectEditRevision)
                assertEquals("Local", saved.project?.name)
                assertFalse(saved.identityResolutionPending)
                draft = draft.reconcile(saved)
                assertEquals(draft.baseline, draft.metadata)
                assertEquals("checkout", draft.name)
            }
        }
    }

    @Test fun pendingIdentityCannotBeBypassedByReselectingTheStaleProject() = runBlocking {
        var initialized = false
        withManager(handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> if (initialized) FixtureResponse("{}", 500) else FixtureResponse("[$original]")
                "/api/vcs/init" -> { initialized = true; FixtureResponse("", 204) }
                "/api/location" -> FixtureResponse("{}", 500)
                "/api/worktree" -> FixtureResponse("[]")
                else -> FixtureResponse("{}", 500)
            }
        }) { manager, engine, _ ->
            manager.open(Session(id = "s", projectId = "p", directory = "/old", time = Session.Time(1, 1)))
            val opened = manager.idle()
            assertTrue(opened.canMove)
            manager.initializeGit()
            assertTrue(manager.idle().identityResolutionPending)
            val beforeMove = engine.requests.size
            manager.move("/destination")
            manager.idle()
            assertEquals(beforeMove, engine.requests.size)
            assertFalse(manager.state.value.moveQueued)
            manager.select(opened.project!!)
            assertTrue(manager.state.value.identityResolutionPending)
            val selected = manager.idle()
            assertNotNull(selected.error)
            assertTrue(selected.identityResolutionPending)
            assertEquals("git", selected.initializedProvider)
            assertEquals(opened.projectSelectionRevision, selected.projectSelectionRevision)
            val beforeSave = engine.requests.size
            manager.updateProject("Do not write", "", "", "")
            manager.idle()
            assertEquals(beforeSave, engine.requests.size)
            assertEquals(opened.projectEditRevision, manager.state.value.projectEditRevision)
        }
    }

    @Test fun failedFirstCatalogIsNotEmptyAndRetryFinishesWithRealEmptyResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var failCatalog = true
        withManager(handler = { request ->
            assertEquals("/api/project", request.url.encodedPath)
            if (failCatalog) {
                started.complete(Unit)
                finish.await()
                FixtureResponse("{}", 500)
            } else {
                FixtureResponse("[]")
            }
        }) { manager, engine, _ ->
            manager.open()
            withTimeout(5_000) { started.await() }
            assertEquals(WorktreeRead.LOAD, manager.state.value.read)
            assertFalse(manager.state.value.entriesLoaded)
            finish.complete(Unit)
            val failed = manager.idle()
            assertNotNull(failed.readError)
            assertFalse(failed.catalogLoaded)
            assertFalse(failed.entriesLoaded)
            failCatalog = false

            manager.refresh()
            val empty = manager.idle()
            assertTrue(empty.v2)
            assertTrue(empty.catalogLoaded)
            assertTrue(empty.entriesLoaded)
            assertTrue(empty.projects.isEmpty())
            assertNull(empty.readError)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }

    @Test fun listFailureAfterSuccessfulDiscoveryRetriesOnlyTheRead() = runBlocking {
        var discovered = false
        var failList = true
        withManager(handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> FixtureResponse("[$original]")
                "/api/worktree/refresh" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(buildJsonObject { put("projectID", "p") }, request.jsonBody(json))
                    discovered = true
                    FixtureResponse("", 204)
                }
                "/api/worktree" -> if (discovered && failList) FixtureResponse("{}", 500)
                    else FixtureResponse("""[{"directory":"/sandbox"}]""")
                else -> error("Unexpected route: ${request.url}")
            }
        }) { manager, engine, _ ->
            manager.open()
            val before = manager.idle()
            manager.refresh(discover = true)
            val failed = manager.idle()
            assertNotNull(failed.readError)
            assertTrue(failed.entriesLoaded)
            assertEquals(before.worktrees, failed.worktrees)
            failList = false
            manager.retryRead()
            assertNull(manager.idle().readError)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        }
    }

    @Test fun retryRepeatsFailedDiscoveryAndPreservesProjectSelectionForUnknownSourceProject() = runBlocking {
        var attempts = 0
        withManager(handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> FixtureResponse("[$original]")
                "/api/worktree" -> FixtureResponse("""[{"directory":"/target"}]""")
                "/api/worktree/refresh" -> if (++attempts == 1) FixtureResponse("{}", 500) else FixtureResponse("", 204)
                else -> error("Unexpected route: ${request.url}")
            }
        }) { manager, _, _ ->
            manager.open()
            manager.idle()
            manager.refresh(discover = true)
            assertEquals(WorktreeRead.DISCOVER, manager.idle().failedRead)
            manager.retryRead()
            assertNull(manager.idle().readError)
            assertEquals(2, attempts)
            manager.open(Session(id = "s", projectId = "", directory = "/old", time = Session.Time(1, 1)))
            val initial = manager.idle()
            manager.select(checkNotNull(initial.project))
            assertEquals(initial.projects, manager.idle().projects)
        }
    }

    @Test fun directoryComparisonKeepsLiteralPosixBackslashesAndWindowsAliases() {
        assertFalse(sameWorktreeDirectory("/repo/a\\b", "/repo/a/b"))
        assertTrue(sameWorktreeDirectory("C:\\Repo\\Work", "c:/repo/work/"))
        assertTrue(sameWorktreeDirectory("\\\\server\\Share\\Work", "//SERVER/share/work"))
    }

    @Test fun createStatusKeepsTheTargetAndOnlyAcknowledgementHighlightsTheReturnedDirectory() = runBlocking {
        var rejectCreate = true
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        withManager(handler = { request ->
            when {
                request.url.encodedPath == "/api/project" -> FixtureResponse("[$original]")
                request.url.encodedPath == "/api/worktree" && request.method == HttpMethod.Get ->
                    FixtureResponse("""[{"directory":"/existing"}]""")
                request.url.encodedPath == "/api/worktree" && request.method == HttpMethod.Post -> {
                    assertEquals(buildJsonObject { put("projectID", "p") }, request.jsonBody(json))
                    if (rejectCreate) {
                        started.complete(Unit)
                        finish.await()
                        FixtureResponse("""{"message":"Fixture creation rejected"}""", 400)
                    } else {
                        FixtureResponse("""{"directory":"/created","name":"Generated"}""")
                    }
                }
                else -> error("Unexpected route: ${request.url}")
            }
        }) { manager, engine, _ ->
            manager.open(); manager.idle()
            manager.create("")
            withTimeout(5_000) { started.await() }
            val create = WorktreeOperation(WorktreeAction.CREATE, "/old")
            assertEquals(create, manager.state.value.operation)
            assertNull(manager.state.value.createdDirectory)
            manager.create("") // Coalesced while the first request is in flight.
            finish.complete(Unit)
            val failed = manager.idle()
            assertEquals(create, failed.operationFailure?.operation)
            assertNull(failed.completedOperation)
            assertNull(failed.createdDirectory)
            assertEquals(0, failed.creationRevision)
            rejectCreate = false
            manager.create("")
            val created = manager.idle()
            assertNull(created.operationFailure)
            assertEquals("/created", created.createdDirectory)
            assertEquals(create.copy(directory = "/created"), created.completedOperation)
            assertEquals(1, created.creationRevision)
            assertEquals(listOf("/old", "/created", "/existing"), created.entries.map { it.directory })
            assertEquals(2, engine.requests.count { it.method == HttpMethod.Post })
            assertTrue(engine.requests.none { it.url.encodedPath.contains("session") })
        }
    }

    @Test fun v2ShowsRequestedDestinationAndDoesNotVerifyOrResubmitIt() = runBlocking {
        val moved = mutableListOf<Session>()
        val session = Session(id = "s", projectId = "p", directory = "/old", time = Session.Time(1, 1))
        withManager(onMoved = { moved += it }, handler = { request ->
            when (request.url.encodedPath) {
                "/api/project" -> FixtureResponse("[$original]")
                "/api/worktree" -> FixtureResponse("""[{"directory":"/target"}]""")
                "/api/session/s/move" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(buildJsonObject { put("directory", "/target"); put("delivery", "queue") },
                        request.jsonBody(json))
                    FixtureResponse("", 204)
                }
                else -> error("Unexpected route: ${request.url}")
            }
        }) { manager, engine, _ ->
            manager.open(session); manager.idle()
            manager.move("/target")
            val requested = manager.idle()
            assertEquals(WorktreeMoveOutcome.REQUESTED, requested.moveOutcome)
            assertEquals("/old", requested.currentDirectory)
            assertEquals("/target", requested.completedOperation?.directory)
            assertTrue(moved.isEmpty())
            manager.move("/target")
            manager.close(); manager.open(); manager.idle()
            manager.close(); manager.open(session); manager.idle()
            manager.move("/target"); manager.idle()
            assertEquals(WorktreeMoveOutcome.REQUESTED, manager.state.value.moveOutcome)
            assertEquals(1, engine.requests.count { it.url.encodedPath.contains("session") })
        }
    }

    @Test fun v1AcknowledgementWithoutVerifiedLocationRetriesTheGetNotTheMove() = runBlocking {
        val moved = mutableListOf<Session>()
        var confirmed = false
        val session = Session(id = "s", projectId = "p", directory = "/old", time = Session.Time(1, 1))
        withManager(false, onMoved = { moved += it }, handler = { request ->
            when (request.url.encodedPath) {
                "/project" -> FixtureResponse("""[{"id":"p","worktree":"/old"}]""")
                "/experimental/worktree" -> FixtureResponse("""["/target"]""")
                "/experimental/control-plane/move-session" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(buildJsonObject {
                        put("sessionID", "s")
                        putJsonObject("destination") { put("directory", "/target") }
                        put("moveChanges", true)
                    }, request.jsonBody(json))
                    FixtureResponse("", 204)
                }
                "/session/s" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    assertEquals("/target", request.headers["x-opencode-directory"])
                    FixtureResponse(json.encodeToString(Session.serializer(),
                        session.copy(directory = if (confirmed) "/target" else "/old")))
                }
                else -> error("Unexpected route: ${request.url}")
            }
        }) { manager, engine, _ ->
            manager.open(session); manager.idle()
            manager.move("/old/"); manager.idle()
            manager.move("/target", moveChanges = true)
            val waiting = manager.idle()
            assertNotNull(waiting.readError)
            assertNull(waiting.moveOutcome)
            assertEquals("/target", waiting.moveVerificationDirectory)
            assertTrue(moved.isEmpty())
            manager.move("/target"); manager.idle()
            confirmed = true
            manager.close(); manager.open(); manager.idle()
            manager.close(); manager.open(session)
            val verified = manager.idle()
            assertEquals(WorktreeMoveOutcome.CONFIRMED, verified.moveOutcome)
            assertFalse(verified.moveQueued)
            assertEquals("/target", verified.currentDirectory)
            assertEquals("/target", moved.single().directory)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            assertEquals(2, engine.requests.count { it.url.encodedPath == "/session/s" })
        }
    }
}

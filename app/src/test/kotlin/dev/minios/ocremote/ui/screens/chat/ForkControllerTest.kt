package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.MessagePage
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ForkControllerTest {
    private fun fixtureTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val job = SupervisorJob(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + job)
        try { scope.block() } finally { job.cancelAndJoin() }
    }
    private val initial = ForkTarget("server-a", "source", 3, 5, "/work/source", "workspace-a")
    private val created = Session("fork-created", directory = "/work/source", workspaceId = "workspace-a", time = Session.Time(10, 10))
    private fun user(id: String, text: String = "Prompt $id", session: String = "source", time: Long = 1) =
        MessageWithParts(Message.User(id, session, time = TimeInfo(time)),
            listOf(Part.Text("part-$id", session, id, text)))
    private suspend fun ForkController.loaded() = withTimeout(5000) { state.first { !it.loading } }
    private suspend fun ForkController.finished() = withTimeout(5000) { state.first { !it.busy } }
    private fun ForkController.choose() { select(state.value.sources.first().id) }

    @Test fun eligibilityAndDraftExcludeAssistantSyntheticIgnoredAndForeignHistory() = fixtureTest {
        val prompt = user("chosen", "real prompt").copy(parts = listOf(
            Part.Text("synthetic", "source", "chosen", "secret synthetic context", synthetic = true),
            Part.Text("ignored", "source", "chosen", "ignored", ignored = true),
            Part.Text("real", "source", "chosen", "real prompt"),
            Part.File("image", "source", "chosen", "image/png", url = "data:image/png;base64,AQ=="),
        ))
        val assistant = MessageWithParts(Message.Assistant("assistant", "source", time = TimeInfo(2), parentId = "chosen"),
            listOf(Part.Text("answer", "source", "assistant", "An answer")))
        val controller = ForkController(this, { initial }, { true }, { true },
            { _, _ -> MessagePage(listOf(prompt, assistant, user("foreign", session = "other")), null) },
            { _, _ -> error("No mutation on search") }, { _, _, _ -> })
        controller.open()
        controller.loaded()
        assertEquals(listOf("chosen"), controller.state.value.sources.map { it.id })
        controller.setQuery("REAL PROMPT")
        assertEquals(1, controller.state.value.matches.size)
        assertEquals("real prompt", controller.state.value.matches.single().draft.text)
        assertEquals(listOf("data:image/png;base64,AQ=="), controller.state.value.matches.single().draft.imageUris)
        assertNull(forkSource(user("empty").copy(parts = listOf(Part.Text("s", "source", "empty", "hidden", synthetic = true)))))
    }

    @Test fun searchUsesFullTextAndOlderOpaqueCursorWithoutDiscardingNewerHistory() = fixtureTest {
        val cursors = mutableListOf<String?>()
        val controller = ForkController(this, { initial }, { true }, { true },
            { target, cursor ->
                assertEquals(initial, target)
                cursors += cursor
                if (cursor == null) MessagePage(listOf(user("recent", time = 9)), "opaque+/=cursor")
                else MessagePage(listOf(user("old", "a".repeat(250) + " needle", time = 1), user("recent", time = 9)), null)
            }, { _, _ -> error("Search must not mutate") }, { _, _, _ -> })
        controller.open(); controller.loaded()
        controller.select("recent")
        controller.setQuery("NEEDLE")
        assertNull(controller.state.value.selectedId) // no hidden selected row can be submitted
        assertTrue(controller.state.value.matches.isEmpty())
        controller.loadOlder(); controller.loaded()
        assertEquals(listOf(null, "opaque+/=cursor"), cursors)
        assertEquals(listOf("old"), controller.state.value.matches.map { it.id })
        assertEquals(listOf("recent", "old"), controller.state.value.sources.map { it.id })
        controller.close(); controller.open()
        assertEquals("NEEDLE", controller.state.value.query)
        assertEquals(2, cursors.size)
    }

    @Test fun multipartPromptSearchAndDraftKeepEveryRealPartInOriginalOrder() = fixtureTest {
        val first = "First genuine instruction, longer than the final part"
        val last = "Final needle"
        val prompt = user("multipart").copy(parts = listOf(
            Part.Text("first", "source", "multipart", first),
            Part.Text("synthetic", "source", "multipart", "Synthetic context must never return", synthetic = true),
            Part.Text("ignored", "source", "multipart", "Ignored context must never return", ignored = true),
            Part.Text("last", "source", "multipart", last),
        ))
        var draft: Draft? = null
        val controller = ForkController(this, { initial }, { true }, { true },
            { _, _ -> MessagePage(listOf(prompt), null) }, { _, _ -> created },
            { _, _, restored -> draft = restored })
        controller.open(); controller.loaded()
        controller.setQuery("final needle")
        assertEquals("$first\n$last", controller.state.value.matches.single().text)
        controller.setQuery("first genuine")
        assertEquals(1, controller.state.value.matches.size)
        controller.select("multipart"); controller.submit(); controller.finished()
        assertEquals("$first\n$last", draft!!.text)
        assertFalse(draft!!.text.contains("Synthetic"))
        assertFalse(draft!!.text.contains("Ignored"))
    }

    @Test fun draftRestoresSourceModelImagesAndFileContextWithoutSendingSelectedPrompt() {
        val info = Message.User("selected", "source", time = TimeInfo(1), agent = "build",
            model = Message.User.Model("provider", "model"), variant = "fast")
        val source = MessageWithParts(info, listOf(
            Part.Text("text", "source", "selected", "Review this file"),
            Part.File("file", "source", "selected", "text/plain", url = "file:///work/source/src/main.kt",
                source = kotlinx.serialization.json.buildJsonObject {
                    put("type", kotlinx.serialization.json.JsonPrimitive("uri"))
                    put("uri", kotlinx.serialization.json.JsonPrimitive("file:///work/source/src/main.kt"))
                }),
            Part.File("image", "source", "selected", "image/png", url = "data:image/png;base64,AQ=="),
        ))
        val draft = forkSource(source, "/work/source")!!.draft
        assertEquals("Review this file\n@src/main.kt", draft.text)
        assertEquals(listOf("src/main.kt"), draft.confirmedFilePaths)
        assertEquals(listOf("data:image/png;base64,AQ=="), draft.imageUris)
        assertEquals("provider", draft.selectedProviderId)
        assertEquals("model", draft.selectedModelId)
        assertEquals("fast", draft.selectedVariant)
        assertEquals("build", draft.selectedAgent)
    }

    @Test fun acknowledgedForkPublishesAndNavigatesWithoutSseThenDelayedSseDoesNotDuplicateSession() = fixtureTest {
        val reducer = EventReducer()
        val release = CompletableDeferred<Unit>()
        var creates = 0
        var restored: Draft? = null
        val controller = ForkController(this, { initial }, { true }, { true },
            { _, _ -> MessagePage(listOf(user("selected")), null) },
            { target, id -> assertEquals(initial, target); assertEquals("selected", id); creates++; release.await(); created },
            { target, session, draft -> reducer.upsertSession(target.serverId, session); restored = draft })
        controller.open(); controller.loaded(); controller.choose()
        controller.submit(); controller.submit()
        yield()
        assertTrue(controller.state.value.busy)
        assertEquals(1, creates)
        release.complete(Unit); controller.finished()
        assertEquals(created, reducer.sessions.value.single())
        assertEquals("Prompt selected", restored!!.text)
        var destination: String? = null
        controller.close()
        controller.openCreated { destination = it; true } // stale queued Compose effect after dismissal
        assertNull(destination)
        controller.open()
        controller.openCreated { destination = it; true }
        assertEquals(created.id, destination)
        assertFalse(controller.state.value.visible)
        reducer.processEvent(SseEvent.SessionCreated(created), initial.serverId)
        assertEquals(1, reducer.sessions.value.count { it.id == created.id })
        assertEquals(1, creates)
    }

    @Test fun boundaryIsSelectedUserIdAndSelectedPromptIsOnlyADraft() = fixtureTest {
        val history = listOf(user("first", time = 1), user("selected", time = 2), user("after", time = 3))
        var copied: List<String> = emptyList()
        var draft: Draft? = null
        val controller = ForkController(this, { initial }, { true }, { true },
            { _, _ -> MessagePage(history, null) },
            { _, id -> copied = history.takeWhile { it.info.id != id }.map { it.info.id }; created },
            { _, _, restored -> draft = restored })
        controller.open(); controller.loaded(); controller.select("selected"); controller.submit(); controller.finished()
        assertEquals(listOf("first"), copied)
        assertEquals("Prompt selected", draft!!.text)
        assertFalse(copied.contains("selected"))
        assertFalse(copied.contains("after"))
    }

    @Test fun rejectedRequestCanRetryExplicitlyButTransportUncertaintyCannotReissueEvenAfterReopen() = fixtureTest {
        var count = 0
        val controller = ForkController(this, { initial }, { true }, { true },
            { _, _ -> MessagePage(listOf(user("chosen")), null) },
            { _, _ -> count++; if (count == 1) throw OpenCodeHttpException(400); throw IOException("connection lost after dispatch") },
            { _, _, _ -> })
        controller.open(); controller.loaded(); controller.choose(); controller.submit(); controller.finished()
        assertTrue(controller.state.value.rejected)
        assertFalse(controller.state.value.uncertain)
        assertEquals("chosen", controller.state.value.selectedId)
        controller.submit(); controller.finished()
        assertTrue(controller.state.value.uncertain)
        controller.close(); controller.open(); controller.choose(); controller.submit(); yield()
        assertEquals(2, count)
        assertFalse(controller.state.value.canCreate)
    }

    @Test fun configurationAndLocationAbaSuppressStalePublicationAndNavigationButKeepAcknowledgedId() = fixtureTest {
        for (configMove in listOf(true, false)) {
            var target = initial
            val release = CompletableDeferred<Unit>()
            var publications = 0
            var navigations = 0
            val controller = ForkController(this, { target }, { true }, { true },
                { _, _ -> MessagePage(listOf(user("chosen")), null) },
                { _, _ -> release.await(); created }, { _, _, _ -> publications++ })
            controller.open(); controller.loaded(); controller.choose(); controller.submit(); yield()
            target = if (configMove) initial.copy(configurationRevision = 5)
                else initial.copy(locationRevision = 7) // same strings after A -> B -> A
            controller.contextChanged()
            release.complete(Unit); controller.finished()
            assertTrue(controller.state.value.contextChanged)
            assertEquals(created.id, controller.state.value.created!!.id)
            assertFalse(controller.state.value.autoOpenPending)
            controller.openCreated { navigations++; true }
            assertEquals(0, publications)
            assertEquals(0, navigations)
        }
    }

    @Test fun staleOlderHistoryIsDiscardedAcrossSourceMove() = fixtureTest {
        var target = initial
        val release = CompletableDeferred<Unit>()
        val controller = ForkController(this, { target }, { true }, { true },
            { _, _ -> withContext(NonCancellable) { release.await() }; MessagePage(listOf(user("stale")), "old-cursor") },
            { _, _ -> error("No mutation") }, { _, _, _ -> })
        controller.open(); yield()
        target = initial.copy(directory = "/moved", locationRevision = 6)
        controller.contextChanged()
        release.complete(Unit); yield()
        assertTrue(controller.state.value.sources.isEmpty())
        assertNull(controller.state.value.nextCursor)
        assertFalse(controller.state.value.loading)
    }

    @Test fun cancellingMutationIsUncertainNotRejectedAndCannotRetry() = fixtureTest {
        val job = SupervisorJob()
        val mutationScope = CoroutineScope(coroutineContext + job)
        var creates = 0
        val started = CompletableDeferred<Unit>()
        val controller = ForkController(mutationScope, { initial }, { true }, { true },
            { _, _ -> MessagePage(listOf(user("chosen")), null) },
            { _, _ -> creates++; started.complete(Unit); awaitCancellation() }, { _, _, _ -> })
        controller.open(); controller.loaded(); controller.choose(); controller.submit(); started.await()
        job.cancelAndJoin()
        assertFalse(controller.state.value.busy)
        assertFalse(controller.state.value.rejected)
        assertTrue(controller.state.value.uncertain)
        controller.submit()
        assertEquals(1, creates)
    }

    @Test fun publicationFailureAndNavigationFailureRetryOnlyOpeningKnownId() = fixtureTest {
        var creates = 0
        var prepareFails = true
        var prepareCount = 0
        val controller = ForkController(this, { initial }, { true }, { true },
            { _, _ -> MessagePage(listOf(user("chosen")), null) },
            { _, _ -> creates++; created },
            { _, _, _ -> prepareCount++; if (prepareFails) throw IOException("draft publication failed") })
        controller.open(); controller.loaded(); controller.choose(); controller.submit(); controller.finished()
        assertEquals(created.id, controller.state.value.created!!.id)
        assertTrue(controller.state.value.openError)
        controller.submit(); assertEquals(1, creates)
        prepareFails = false
        controller.openCreated { false }
        assertTrue(controller.state.value.openError)
        assertEquals(2, prepareCount)
        controller.close(); controller.open()
        controller.openCreated { assertEquals(created.id, it); true }
        assertFalse(controller.state.value.visible)
        assertEquals(2, prepareCount)
        assertEquals(1, creates)
    }

    @Test fun hiddenCompletionAndCancelledNavigationKeepCreatedIdForExplicitOpen() = fixtureTest {
        var active = true
        val release = CompletableDeferred<Unit>()
        var creates = 0
        val controller = ForkController(this, { initial }, { true }, { active },
            { _, _ -> MessagePage(listOf(user("chosen")), null) },
            { _, _ -> creates++; release.await(); created }, { _, _, _ -> })
        controller.open(); controller.loaded(); controller.choose(); controller.submit(); yield()
        active = false; controller.close(); release.complete(Unit); controller.finished()
        assertFalse(controller.state.value.autoOpenPending)
        active = true; controller.open()
        try { controller.openCreated { throw CancellationException("Navigation lifecycle stopped") }; fail() }
        catch (_: CancellationException) { }
        assertEquals(created.id, controller.state.value.created!!.id)
        assertFalse(controller.state.value.uncertain)
        controller.openCreated { true }
        assertEquals(1, creates)
    }
}

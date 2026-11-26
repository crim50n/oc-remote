package dev.minios.ocremote.service

import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundConnectionStartsTest {
    private val saved = ServerConfig("saved", "https://server.test", "user", "secret")

    @Test fun `in-memory connection snapshots require the exact saved owner without inventing auth`() {
        val passwordless = saved.copy(password = null)
        assertSame(passwordless, exactSavedConnectionOwner(passwordless, listOf(passwordless)))
        assertNull(exactSavedConnectionOwner(passwordless.copy(password = ""), listOf(passwordless)))
        assertNull(exactSavedConnectionOwner(saved.copy(username = "different"), listOf(saved)))
        assertNull(exactSavedConnectionOwner(passwordless.copy(password = "old"), listOf(passwordless)))
        assertNull(exactSavedConnectionOwner(saved.copy(localConnectionRevision = "original"),
            listOf(saved.copy(localConnectionRevision = "replacement"))))
    }

    @Test fun `ID start uses the current passwordless profile when another profile shares its URL`() = runTest {
        val ready = CompletableDeferred<Unit>()
        val sibling = saved.copy(id = "other", username = "other-user", password = "other-pass")
        val cleared = saved.copy(password = null)
        var configurations = listOf(sibling, saved)
        val events = mutableListOf<String>()
        val accepted = mutableListOf<ServerConfig>()
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), { events += "foreground" },
            { ready.await() }, { request -> exactSavedConnectionOwner(request, configurations)?.let(accepted::add) },
            {}, { throw it })

        starter.startSaved(saved.id) { id ->
            events += "repository"
            exactSavedConnectionById(id, configurations)
        }
        assertEquals(listOf("foreground"), events)
        runCurrent()
        assertEquals(listOf("foreground"), events)

        configurations = listOf(sibling, cleared)
        ready.complete(Unit)
        runCurrent()
        assertEquals(listOf("foreground", "repository"), events)
        assertSame(cleared, accepted.single())
        assertNull(accepted.single().password)
    }

    @Test fun `ID start cannot use a deleted profile's URL or a stale service snapshot`() = runTest {
        val ready = CompletableDeferred<Unit>()
        val sibling = saved.copy(id = "other")
        val changed = saved.copy(url = "https://new.test", password = null)
        val observedConfigurations = listOf(saved, sibling)
        var repositoryConfigurations = listOf(sibling)
        val resolvedIds = mutableListOf<String>()
        val admitted = mutableListOf<ServerConfig>()
        var stops = 0
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), {}, { ready.await() },
            { request -> exactSavedConnectionOwner(request, observedConfigurations)?.let(admitted::add) },
            { stops++ }, { throw it })
        val resolve: suspend (String) -> ServerConfig? = { id ->
            resolvedIds += id
            exactSavedConnectionById(id, repositoryConfigurations)
        }

        starter.startSaved("", resolve = resolve)
        starter.startSaved(saved.id, resolve = resolve)
        ready.complete(Unit)
        runCurrent()
        assertEquals(listOf(saved.id), resolvedIds)
        assertTrue(admitted.isEmpty())
        assertEquals(1, stops)

        repositoryConfigurations = listOf(changed, sibling)
        starter.startSaved(saved.id, resolve = resolve)
        runCurrent()
        assertTrue(admitted.isEmpty())
        assertEquals(2, stops)
        assertNull(exactSavedConnectionById(saved.id, listOf(saved, changed)))
    }

    @Test fun `disconnect cancels an ID start during the repository read`() = runTest {
        val readStarted = CompletableDeferred<Unit>()
        val loaded = CompletableDeferred<ServerConfig>()
        val admitted = mutableListOf<String>()
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), {}, {}, { admitted += it.id }, {}, { throw it })

        starter.startSaved(saved.id) {
            readStarted.complete(Unit)
            loaded.await()
        }
        runCurrent()
        assertTrue(readStarted.isCompleted)
        starter.cancelPending(saved.id)
        loaded.complete(saved)
        runCurrent()
        assertTrue(admitted.isEmpty())

        starter.startSaved(saved.id) { saved }
        runCurrent()
        assertEquals(listOf(saved.id), admitted)
    }

    @Test fun `fresh read rejection finishes only that admission and leaves an accepted connection running`() = runTest {
        val allowRejectedRead = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val active = mutableSetOf<String>()
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), {}, {},
            { active += it.id; events += "accepted" },
            { if (active.isEmpty()) events += "stop" },
            { events += "failed:${it.javaClass.simpleName}" })

        starter.startSaved(saved.id, onFinished = { events += "finished:old" }) {
            allowRejectedRead.await()
            throw IOException("fixture")
        }
        starter.startSaved(saved.id, onFinished = { events += "finished:new" }) { saved }
        runCurrent()
        assertEquals(listOf("accepted", "finished:new"), events)

        allowRejectedRead.complete(Unit)
        runCurrent()
        assertEquals(listOf("accepted", "finished:new", "failed:IOException", "finished:old"), events)
        assertEquals(setOf(saved.id), active)
    }

    @Test fun `canceled pending admission acknowledges exactly its own command`() = runTest {
        val completed = mutableListOf<String>()
        val allowOtherRead = CompletableDeferred<Unit>()
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), {}, {}, {}, {}, { throw it })
        starter.startSaved(saved.id, onFinished = { completed += saved.id }) {
            error("Canceled before its registry read")
        }
        starter.startSaved("other", onFinished = { completed += "other" }) {
            allowOtherRead.await()
            saved.copy(id = it)
        }
        starter.cancelPending(saved.id)
        runCurrent()
        assertEquals(listOf(saved.id), completed)
        allowOtherRead.complete(Unit)
        runCurrent()
        assertEquals(listOf(saved.id, "other"), completed)
    }

    @Test fun `foreground ack precedes delayed config and ownership is resolved only after wait`() = runTest {
        val ready = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), { events += "foreground" },
            { events += "waiting"; ready.await() }, { events += "connect:${it.id}" }, { events += "finish" }, { throw it })
        starter.start(saved)
        assertEquals(listOf("foreground"), events)
        runCurrent()
        assertEquals(listOf("foreground", "waiting"), events)
        advanceTimeBy(10_000)
        assertFalse(events.any { it.startsWith("connect") })
        ready.complete(Unit)
        runCurrent()
        assertEquals(listOf("foreground", "waiting", "connect:saved", "finish"), events)
    }

    @Test fun `empty deleted or stale connection auth cannot start a socket and idle service stops`() = runTest {
        val ready = CompletableDeferred<Unit>()
        var configurations = listOf(saved)
        var acks = 0
        var stops = 0
        val active = mutableSetOf<String>()
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), { acks++ }, { ready.await() },
            { request -> exactSavedConnectionOwner(request, configurations)?.let { active += it.id } },
            { if (active.isEmpty()) stops++ }, { throw it })
        val stale = saved.copy(url = "https://old.test")
        starter.start(saved.copy(id = ""))
        starter.start(saved.copy(id = "deleted"))
        starter.start(stale)
        starter.start(saved.copy(password = "old-secret"))
        // Deletion while config IO is pending cannot resurrect the old request.
        starter.start(saved)
        configurations = emptyList()
        runCurrent()
        assertEquals(5, acks)
        assertEquals(0, stops) // Other pending foreground starts still count as work.
        ready.complete(Unit)
        runCurrent()
        assertTrue(active.isEmpty())
        assertEquals(1, stops)
        assertNull(exactSavedConnectionOwner(stale, listOf(saved)))
        assertNull(exactSavedConnectionOwner(saved.copy(password = "other"), listOf(saved)))
    }

    @Test fun `rejected or timed-out starts preserve another ongoing connection`() = runTest {
        val ready = CompletableDeferred<Unit>()
        val active = mutableSetOf("ongoing")
        var stops = 0
        var failures = 0
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), {}, { ready.await() },
            { error("No unresolved request may be admitted") }, { if (active.isEmpty()) stops++ }, { failures++ })
        starter.start(saved.copy(id = ""))
        starter.start(saved)
        runCurrent()
        advanceTimeBy(15_001)
        runCurrent()
        assertEquals(setOf("ongoing"), active)
        assertEquals(0, stops)
        assertEquals(1, failures)
    }

    @Test fun `configuration timeout releases an otherwise empty foreground service`() = runTest {
        var acknowledged = false
        var stopped = false
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), { acknowledged = true },
            { CompletableDeferred<Unit>().await() }, { error("No configuration") }, { stopped = true }, {})
        starter.start(saved)
        assertTrue(acknowledged)
        runCurrent()
        assertFalse(stopped)
        advanceTimeBy(15_001)
        runCurrent()
        assertTrue(stopped)
    }

    @Test fun `disconnect cancels only that server pending starts and allows a later explicit reconnect`() = runTest {
        val ready = CompletableDeferred<Unit>()
        val admitted = mutableListOf<String>()
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), {}, { ready.await() },
            { admitted += it.id }, {}, { throw it })
        starter.start(saved)
        starter.start(saved.copy(id = "other"))
        starter.cancelPending(saved.id)
        ready.complete(Unit)
        runCurrent()
        assertEquals(listOf("other"), admitted)
        starter.start(saved)
        runCurrent()
        assertEquals(listOf("other", saved.id), admitted)
    }

    @Test fun `exit timeout cancellation cannot reconnect after late configuration completion`() = runTest {
        val ready = CompletableDeferred<Unit>()
        var admitted = 0
        var stopped = 0
        val starter = ForegroundConnectionStarts(backgroundScope, Any(), {}, { ready.await() },
            { admitted++ }, { stopped++ }, { throw it })
        starter.start(saved)
        starter.cancelPending() // Includes a LAZY admission that has not entered its coroutine yet.
        starter.finishIfIdle()
        ready.complete(Unit)
        runCurrent()
        assertEquals(0, admitted)
        assertTrue(stopped > 0)
    }
}

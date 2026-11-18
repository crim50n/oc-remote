package dev.minios.ocremote.service

import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundConnectionStartsTest {
    private val saved = ServerConfig("saved", "https://server.test", "user", "secret")

    @Test fun `passwordless navigation intent retains the exact saved owner without inventing auth`() {
        val passwordless = saved.copy(password = null)
        assertSame(passwordless, exactSavedConnectionOwner(passwordless.copy(password = ""), listOf(passwordless)))
        assertNull(exactSavedConnectionOwner(passwordless.copy(password = "", username = "different"), listOf(passwordless)))
        assertNull(exactSavedConnectionOwner(passwordless.copy(password = "old"), listOf(passwordless)))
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

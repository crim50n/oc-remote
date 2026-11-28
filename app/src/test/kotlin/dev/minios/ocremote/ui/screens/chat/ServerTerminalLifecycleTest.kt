package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.ui.screens.chat.ServerTerminalWorkspace.PtyHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@OptIn(ExperimentalCoroutinesApi::class)
class ServerTerminalLifecycleTest {
    @Test fun `retained V2 exit stops reconnects and restart deletes the old handle`() = runTest {
        val initial = FakeSocket(confirmsAttachment = true).apply { cursor(0) }
        val exited = FakeSocket(confirmsAttachment = true).apply { finish(4404) }
        val replacement = FakeSocket(confirmsAttachment = true).apply { cursor(0) }
        val fake = FakeTransport(initial, exited, replacement)
        val workspace = workspace(fake)

        workspace.createTab("/start", "/scope")
        runCurrent()
        val tabId = workspace.tabList.value.single().id
        initial.finish(1000)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(TerminalTabState.Exited, workspace.tabList.value.single().state)
        assertEquals(TerminalRecoveryAction.Restart, workspace.tabList.value.single().recoveryAction)
        assertTrue(workspace.tabList.value.single().hasPty)
        assertFalse(workspace.activeConnected.value)
        workspace.setServerAvailable(false)
        workspace.setServerAvailable(true)
        advanceTimeBy(60_000)
        assertEquals(2, fake.connects.size)

        val results = mutableListOf<Boolean>()
        workspace.recoverTab(tabId) { results += it }
        runCurrent()
        assertEquals(listOf(true), results)
        assertEquals(listOf(PtyHandle("pty-1", "/scope")), fake.deletes)
        assertEquals(listOf("/start" to "/scope", "/start" to "/scope"), fake.creates)
        assertEquals(PtyHandle("pty-2", "/scope") to 0L, fake.connects.last())
        assertEquals(tabId, workspace.tabList.value.single().id)
        workspace.disposeTransport()
    }

    @Test fun `V2 upgrades without confirmation share one backoff budget until manual recovery`() = runTest {
        val initial = FakeSocket(confirmsAttachment = true).apply { cursor(12) }
        val recovery = FakeSocket(confirmsAttachment = true).apply { cursor(12) }
        val unconfirmed = List(5) { FakeSocket(confirmsAttachment = true).apply { finish(1011) } }
        val fake = FakeTransport(initial, *unconfirmed.toTypedArray(), recovery)
        val workspace = workspace(fake)
        workspace.createTab(null, "/scope")
        runCurrent()
        val tab = workspace.tabList.value.single().id
        initial.finish(1011)
        runCurrent()

        for ((index, delay) in listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L).withIndex()) {
            advanceTimeBy(delay - 1)
            assertEquals(index + 1, fake.connects.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(index + 2, fake.connects.size)
        }

        assertEquals(TerminalTabState.Disconnected, workspace.tabList.value.single().state)
        assertEquals(TerminalRecoveryAction.Reconnect, workspace.tabList.value.single().recoveryAction)
        workspace.setServerAvailable(false)
        workspace.setServerAvailable(true)
        workspace.ensureActiveTab(null, "/scope")
        advanceTimeBy(60_000)
        assertEquals(6, fake.connects.size)

        val result = mutableListOf<Boolean>()
        workspace.recoverTab(tab) { result += it }
        runCurrent()
        assertEquals(listOf(true), result)
        assertTrue(workspace.activeConnected.value)
        assertEquals(PtyHandle("pty-1", "/scope") to 12L, fake.connects.last())
        assertEquals(7, fake.connects.size)
        workspace.disposeTransport()
    }

    @Test fun `truncated V2 replay commits only after its marker and resumes from absolute end`() = runTest {
        val initial = FakeSocket(confirmsAttachment = true).apply {
            cursor(5)
            text("base")
        }
        val interrupted = FakeSocket(confirmsAttachment = true)
        val complete = FakeSocket(confirmsAttachment = true)
        val fake = FakeTransport(initial, interrupted, complete, FakeSocket(confirmsAttachment = true))
        val workspace = workspace(fake)
        workspace.createTab(null, "/scope")
        runCurrent()
        val committedVersion = workspace.activeVersion.value

        workspace.setServerAvailable(false)
        workspace.setServerAvailable(true)
        runCurrent()
        interrupted.text("incomplete-")
        interrupted.text("replay")
        runCurrent()
        assertFalse(workspace.activeConnected.value)
        assertEquals(committedVersion, workspace.activeVersion.value)
        interrupted.finish(1011)
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf(0L, 9L, 9L), fake.connects.map { it.second })

        complete.text("kept-")
        complete.text("suffix")
        runCurrent()
        assertEquals("base", workspace.activeEmulator().renderSelectionText().lineSequence().first())
        assertFalse(workspace.activeConnected.value)
        val end = Int.MAX_VALUE.toLong() + 500
        complete.cursor(end) // The retained window skipped far more than the replay contains.
        runCurrent()
        assertTrue(workspace.activeConnected.value)
        assertEquals("basekept-suffix", workspace.activeEmulator().renderSelectionText().lineSequence().first())
        complete.text("é🙂")
        runCurrent()

        workspace.setServerAvailable(false)
        workspace.setServerAvailable(true)
        runCurrent()
        assertEquals(end + 3, fake.connects.last().second)
        workspace.disposeTransport()
    }

    @Test fun `oversize V2 replay is discarded without publishing output`() = runTest {
        val oversize = FakeSocket(confirmsAttachment = true)
        val workspace = workspace(FakeTransport(oversize))
        val result = mutableListOf<Boolean>()
        workspace.createTab(null, "/scope") { result += it }
        runCurrent()
        val version = workspace.activeVersion.value
        oversize.text("a".repeat(2 * 1024 * 1024))
        oversize.text("overflow")
        oversize.cursor(2_097_160)
        runCurrent()
        assertEquals(listOf(false), result)
        assertEquals(version, workspace.activeVersion.value)
        assertFalse(workspace.activeConnected.value)
        assertEquals(1, oversize.closes)
        workspace.disposeTransport()
    }

    @Test fun `reattachment uses each absolute Long cursor plus rendered UTF16 units`() = runTest {
        val first = FakeSocket()
        val second = FakeSocket()
        val fake = FakeTransport(first, second, FakeSocket(), FakeSocket())
        val workspace = workspace(fake)
        val absolute = Int.MAX_VALUE.toLong() + 50
        workspace.createTab("/one", "/one")
        workspace.createTab("/two", "/two")
        runCurrent()
        first.text("replay")
        first.cursor(absolute)
        first.text("é🙂")
        second.cursor(72)
        second.text("你好")
        runCurrent()

        workspace.setServerAvailable(false)
        assertFalse(workspace.activeConnected.value)
        assertTrue(workspace.tabList.value.all { it.state == TerminalTabState.Disconnected })
        val version = workspace.activeVersion.value
        second.onText("stale text")
        second.onCursor(999)
        assertEquals(version, workspace.activeVersion.value)
        runCurrent()
        assertEquals(1, first.closes)
        assertEquals(1, second.closes)
        assertTrue(fake.deletes.isEmpty())

        workspace.setServerAvailable(true)
        runCurrent()
        assertEquals(
            listOf(PtyHandle("pty-1", "/one") to absolute + 3, PtyHandle("pty-2", "/two") to 74L),
            fake.connects.drop(2),
        )
        workspace.disposeTransport()
    }

    @Test fun `offline settles creation and coalesced observer once and rejects late socket`() = runTest {
        val late = FakeSocket()
        val current = FakeSocket()
        lateinit var suspended: Continuation<ServerTerminalWorkspace.Socket>
        val fake = FakeTransport(current).apply {
            connectOverride = { pty ->
                if (pty.id == "pty-1") suspendCoroutine { suspended = it } else null
            }
        }
        val workspace = workspace(fake)
        val creation = mutableListOf<Boolean>()
        val observer = mutableListOf<Boolean>()
        val replacement = mutableListOf<Boolean>()
        workspace.createTab("/start", "/old") { creation += it }
        workspace.ensureActiveTab("/start", "/old") { observer += it }
        runCurrent()

        workspace.setServerAvailable(false)
        assertEquals(listOf(false), creation)
        assertEquals(listOf(false), observer)
        assertTrue(workspace.tabList.value.isEmpty())
        workspace.setServerAvailable(true)
        workspace.createTab("/start", "/new") { replacement += it }
        runCurrent()
        suspended.resume(late)
        runCurrent()

        assertEquals(listOf(false), creation)
        assertEquals(listOf(false), observer)
        assertEquals(listOf(true), replacement)
        assertTrue(workspace.activeConnected.value)
        assertEquals(listOf(PtyHandle("pty-1", "/old")), fake.deletes)
        assertEquals(1, late.closes)
        assertEquals(0, current.closes)
        workspace.disposeTransport()
    }

    @Test fun `late reconnect cannot bind in a newer availability generation`() = runTest {
        val late = FakeSocket()
        val current = FakeSocket()
        lateinit var suspended: Continuation<ServerTerminalWorkspace.Socket>
        val fake = FakeTransport(FakeSocket(), current).apply {
            connectOverride = {
                if (connects.size == 2) suspendCoroutine { suspended = it } else null
            }
        }
        val workspace = workspace(fake)
        workspace.createTab("/start", "/scope")
        runCurrent()
        val tabId = workspace.tabList.value.single().id
        workspace.setServerAvailable(false)
        workspace.setServerAvailable(true)
        val result = mutableListOf<Boolean>()
        workspace.recoverTab(tabId) { result += it }
        runCurrent()

        workspace.setServerAvailable(false)
        assertEquals(listOf(false), result)
        workspace.setServerAvailable(true)
        runCurrent()
        suspended.resume(late)
        runCurrent()
        workspace.sendTabInput(tabId, "current")
        runCurrent()

        assertEquals(listOf(false), result)
        assertEquals(listOf("current"), current.sent)
        assertTrue(late.sent.isEmpty())
        assertEquals(1, late.closes)
        assertTrue(fake.deletes.isEmpty())
        workspace.disposeTransport()
    }

    @Test fun `V2 close before attachment resolves recovery false once`() = runTest {
        val current = FakeSocket(confirmsAttachment = true)
        val workspace = workspace(FakeTransport(FakeSocket(), current))
        workspace.createTab(null, "/scope")
        runCurrent()
        val tabId = workspace.tabList.value.single().id
        workspace.setServerAvailable(false)
        workspace.setServerAvailable(true)
        val result = mutableListOf<Boolean>()
        workspace.recoverTab(tabId) { result += it }
        runCurrent()
        assertTrue(result.isEmpty())
        assertFalse(workspace.activeConnected.value)
        current.finish(4404)
        runCurrent()
        assertEquals(listOf(false), result)
        assertEquals(TerminalRecoveryAction.Restart, workspace.tabList.value.single().recoveryAction)
        workspace.disposeTransport()
    }

    @Test fun `input serializes sends in order and drops queued input on detach`() = runTest {
        val first = FakeSocket()
        val second = FakeSocket()
        val workspace = workspace(FakeTransport(first, second))
        workspace.createTab(null, "/scope")
        runCurrent()
        val tab = workspace.tabList.value.single().id
        val hold = CompletableDeferred<Unit>()
        first.beforeSend = { if (it == "first") hold.await() }

        workspace.sendTabInput(tab, "first")
        workspace.sendTabInput(tab, "second")
        runCurrent()
        assertEquals(listOf("first"), first.sent)
        hold.complete(Unit)
        runCurrent()
        assertEquals(listOf("first", "second"), first.sent)

        first.beforeSend = { CompletableDeferred<Unit>().await() }
        workspace.sendTabInput(tab, "in-flight")
        workspace.sendTabInput(tab, "discard")
        runCurrent()
        workspace.setServerAvailable(false)
        workspace.sendTabInput(tab, "offline")
        workspace.setServerAvailable(true)
        runCurrent()
        workspace.sendTabInput(tab, "new")
        runCurrent()
        assertEquals(listOf("first", "second", "in-flight"), first.sent)
        assertEquals(listOf("new"), second.sent)
        workspace.disposeTransport()
    }

    @Test fun `failed resize retries unchanged viewport and converges after an ambiguous update`() = runTest {
        val fake = FakeTransport(FakeSocket())
        val workspace = workspace(fake)
        workspace.createTab(null, "/scope")
        runCurrent()
        fake.resizeOverride = { fake.sizes.size != 1 }
        workspace.resizeActive(90, 30)
        advanceTimeBy(1_300)
        runCurrent()
        assertEquals(listOf(90 to 30, 90 to 30), fake.sizes)

        val held = CompletableDeferred<Boolean>()
        fake.resizeOverride = { size -> if (size == (100 to 25)) held.await() else true }
        workspace.resizeActive(100, 25)
        advanceTimeBy(121)
        assertEquals(100 to 25, fake.sizes.last())
        workspace.resizeActive(90, 30)
        held.complete(false)
        advanceTimeBy(121)
        assertEquals(listOf(90 to 30, 90 to 30, 100 to 25, 90 to 30), fake.sizes)
        advanceTimeBy(60_000)
        assertEquals(4, fake.sizes.size)
        workspace.disposeTransport()
    }

    @Test fun `offline close retains the precise delete target until acknowledged`() = runTest {
        val fake = FakeTransport(FakeSocket()).apply {
            deleteOverride = { if (deletes.size == 1) throw IOException("not acknowledged") }
        }
        val workspace = workspace(fake)
        workspace.createTab(null, "/scope")
        runCurrent()
        workspace.setServerAvailable(false)
        workspace.closeTab(workspace.tabList.value.single().id)
        runCurrent()
        assertTrue(workspace.tabList.value.isEmpty())
        assertTrue(fake.deletes.isEmpty())
        workspace.setServerAvailable(true)
        runCurrent()
        workspace.setServerAvailable(false)
        advanceTimeBy(60_000)
        assertEquals(listOf(PtyHandle("pty-1", "/scope")), fake.deletes)
        workspace.setServerAvailable(true)
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals(List(2) { PtyHandle("pty-1", "/scope") }, fake.deletes)
        assertEquals(1, fake.connects.size)
        workspace.disposeTransport()
    }

    @Test fun `closing during issued create waits for its exact ID without connecting`() = runTest {
        val response = CompletableDeferred<String>()
        val fake = FakeTransport().apply { createOverride = { response.await() } }
        val workspace = workspace(fake)
        val results = mutableListOf<Boolean>()
        workspace.createTab("/start", "/scope") { results += it }
        runCurrent()
        assertEquals(1, fake.creates.size)

        workspace.closeTab(workspace.tabList.value.single().id)
        runCurrent()
        assertEquals(listOf(false), results)
        assertTrue(workspace.tabList.value.isEmpty())
        assertTrue(fake.deletes.isEmpty())

        response.complete("issued-pty")
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals(listOf(PtyHandle("issued-pty", "/scope")), fake.deletes)
        assertTrue(fake.connects.isEmpty())
        assertEquals(listOf(false), results)
        workspace.disposeTransport()
    }

    @Test fun `closing does not hold a POST indefinitely when no ID arrives`() = runTest {
        val response = CompletableDeferred<String>()
        var finished = false
        val fake = FakeTransport().apply {
            createOverride = {
                try {
                    response.await()
                } finally {
                    finished = true
                }
            }
        }
        val workspace = workspace(fake)
        workspace.createTab(null, "/scope")
        runCurrent()
        workspace.closeTab(workspace.tabList.value.single().id)
        runCurrent()
        assertFalse(finished)
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(finished)
        response.complete("too-late")
        runCurrent()
        assertTrue(fake.connects.isEmpty())
        assertTrue(fake.deletes.isEmpty())
        workspace.disposeTransport()
    }

    @Test fun `profile retirement suppresses cleanup of a closed in-flight create`() = runTest {
        lateinit var suspended: Continuation<String>
        val fake = FakeTransport().apply { createOverride = { suspendCoroutine { suspended = it } } }
        val workspace = workspace(fake)
        workspace.createTab(null, "/scope")
        runCurrent()
        workspace.closeTab(workspace.tabList.value.single().id)
        workspace.disposeTransport()
        suspended.resume("never-delete")
        runCurrent()
        assertTrue(fake.connects.isEmpty())
        assertTrue(fake.deletes.isEmpty())
    }

    @Test fun `retirement never deletes a late created process or retries old pending closes`() = runTest {
        lateinit var suspended: Continuation<String>
        val fake = FakeTransport(FakeSocket()).apply {
            deleteOverride = { throw IOException("not acknowledged") }
            createOverride = { if (creates.size == 2) suspendCoroutine { suspended = it } else null }
        }
        val workspace = workspace(fake)
        workspace.createTab(null, "/closed")
        runCurrent()
        workspace.closeTab(workspace.tabList.value.single().id)
        val results = mutableListOf<Boolean>()
        workspace.createTab(null, "/retired") { results += it }
        runCurrent()
        workspace.disposeTransport()
        workspace.setServerAvailable(true)
        suspended.resume("late-created")
        advanceTimeBy(60_000)
        assertEquals(listOf(false), results)
        assertEquals(listOf(PtyHandle("pty-1", "/closed")), fake.deletes)
        assertEquals(1, fake.connects.size)
    }

    private fun TestScope.workspace(fake: FakeTransport) =
        ServerTerminalWorkspace(fake, StandardTestDispatcher(testScheduler)).also { it.setServerAvailable(true) }

    private class FakeTransport(vararg sockets: FakeSocket) : ServerTerminalWorkspace.Transport {
        private val connections = ArrayDeque(sockets.toList())
        val creates = mutableListOf<Pair<String?, String?>>()
        val connects = mutableListOf<Pair<PtyHandle, Long>>()
        val sizes = mutableListOf<Pair<Int, Int>>()
        val deletes = mutableListOf<PtyHandle>()
        var createOverride: suspend () -> String? = { null }
        var connectOverride: suspend (PtyHandle) -> ServerTerminalWorkspace.Socket? = { null }
        var resizeOverride: suspend (Pair<Int, Int>) -> Boolean = { true }
        var deleteOverride: suspend () -> Unit = {}

        override suspend fun create(title: String, cwd: String?, directory: String?): String {
            creates += cwd to directory
            return createOverride() ?: "pty-${creates.size}"
        }

        override suspend fun connect(pty: PtyHandle, cursor: Long): ServerTerminalWorkspace.Socket {
            connects += pty to cursor
            return connectOverride(pty) ?: connections.removeFirst()
        }

        override suspend fun resize(pty: PtyHandle, cols: Int, rows: Int): Boolean {
            val size = cols to rows
            sizes += size
            return resizeOverride(size)
        }

        override suspend fun delete(pty: PtyHandle) {
            deletes += pty
            deleteOverride()
        }
    }

    private class FakeSocket(
        override val confirmsAttachment: Boolean = false,
    ) : ServerTerminalWorkspace.Socket {
        private sealed interface Frame {
            data class Text(val text: String) : Frame
            data class Cursor(val cursor: Long) : Frame
            data class Close(val code: Int) : Frame
        }

        private val frames = Channel<Frame>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        var beforeSend: suspend (String) -> Unit = {}
        var closes = 0
        lateinit var onText: suspend (String) -> Unit
        lateinit var onCursor: suspend (Long) -> Unit

        fun text(text: String) { check(frames.trySend(Frame.Text(text)).isSuccess) }
        fun cursor(cursor: Long) { check(frames.trySend(Frame.Cursor(cursor)).isSuccess) }
        fun finish(code: Int) { check(frames.trySend(Frame.Close(code)).isSuccess) }

        override suspend fun read(onCursor: suspend (Long) -> Unit, onText: suspend (String) -> Unit): Int? {
            this.onCursor = onCursor
            this.onText = onText
            for (frame in frames) when (frame) {
                is Frame.Text -> onText(frame.text)
                is Frame.Cursor -> onCursor(frame.cursor)
                is Frame.Close -> return frame.code
            }
            return null
        }

        override suspend fun send(input: String) {
            sent += input
            beforeSend(input)
        }

        override suspend fun close() {
            closes++
            frames.cancel()
        }
    }
}

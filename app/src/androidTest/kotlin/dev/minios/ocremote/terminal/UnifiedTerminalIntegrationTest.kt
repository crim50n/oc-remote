package dev.minios.ocremote.terminal

import android.content.Context
import android.content.ContextWrapper
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.ui.screens.chat.ChatRoute
import dev.minios.ocremote.ui.screens.chat.ChatViewModel
import dev.minios.ocremote.ui.screens.chat.ServerTerminalRegistry
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import io.ktor.client.request.HttpRequestPipeline
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import dev.minios.ocremote.ui.screens.chat.TerminalTabState
import dev.minios.ocremote.ui.screens.chat.TerminalRecoveryAction

/** Production ChatRoute + ChatVM + transports against a real, process-free local PTY peer. */
@OptIn(ExperimentalTestApi::class)
class UnifiedTerminalIntegrationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun label(id: Int) = context.getString(id)
    private fun overflow() = compose.onNodeWithTag("terminalOverflow").performClick()
    private fun action(id: Int) { overflow(); compose.onNodeWithText(label(id)).performScrollTo().performClick(); compose.waitForIdle() }
    private fun await(predicate: () -> Boolean) = compose.waitUntil(15_000, predicate)
    private fun screenshot(name: String) {
        val base = if (InstrumentationRegistry.getArguments().getString("captureFollowupUi") == "true")
            compose.activity.cacheDir else compose.activity.getExternalFilesDir(null)
        val directory = File(base, "unified-terminal-validation").apply { check(mkdirs() || isDirectory) }
        File(directory, "$name.png").outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun initialPhoneConnectionReservesOneStatusRowThroughoutHeldResponses() = heldInitialConnection(desktop = false)

    @Test fun initialDesktopConnectionReservesOneStatusRowThroughoutHeldResponses() = heldInitialConnection(desktop = true)

    private fun heldInitialConnection(desktop: Boolean) {
        val peer = UnifiedTerminalPeer().apply {
            listGate = CountDownLatch(1); createGate = CountDownLatch(1); snapshotGate = CountDownLatch(1)
            handshakeGate = CountDownLatch(1); attachedGate = CountDownLatch(1); replayGate = CountDownLatch(1)
        }
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        fun noRecoveryOrFailure() {
            compose.onNodeWithTag("terminalRecovery").assertDoesNotExist()
            compose.onNodeWithText(label(R.string.chat_terminal_reconnecting)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.chat_terminal_connect_failed)).assertDoesNotExist()
            assertFalse(f.vm.persistentTerminals.state.value.error)
            assertFalse(f.vm.persistentTerminals.state.value.reconnecting)
        }
        fun connectingAboveOutput() {
            await { f.vm.terminalTabs.value.singleOrNull()?.state == TerminalTabState.Connecting }
            noRecoveryOrFailure()
            val status = compose.onNodeWithTag("terminalConnectionStatusRow").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val viewport = compose.onNodeWithTag("terminalViewport").fetchSemanticsNode().boundsInRoot
            assertTrue("Status $status must be above output $viewport", status.bottom <= viewport.top)
            assertEquals(TerminalRecoveryAction.None, f.vm.terminalTabs.value.single().recoveryAction)
            val before = peer.requests.count { it.uri.path.endsWith("/snapshot") }
            compose.runOnIdle { f.vm.recoverTerminalTab(f.vm.activeTerminalTabId.value!!) {} }
            assertEquals(before, peer.requests.count { it.uri.path.endsWith("/snapshot") })
        }
        try {
            // Light theme exposes any unpainted safeDrawing/status-row inset as a white strip.
            InstrumentationRegistry.getInstrumentation().runOnMainSync { compose.activity.enableEdgeToEdge() }
            show(f, visible, desktop = desktop, foregroundBeforeOpen = true, darkTheme = false)
            await { peer.requests.any { it.method == "GET" && it.uri.path.endsWith("/terminal") } }
            noRecoveryOrFailure(); peer.listGate!!.countDown()
            await { peer.requests.any { it.method == "POST" && it.uri.path.endsWith("/terminal") } }
            noRecoveryOrFailure(); peer.createGate!!.countDown()
            await { peer.requests.any { it.uri.path.endsWith("/snapshot") } }
            connectingAboveOutput(); peer.snapshotGate!!.countDown()
            await { peer.requests.any { it.headers["upgrade"].equals("websocket", true) } }
            connectingAboveOutput(); peer.handshakeGate!!.countDown()
            await { peer.attachments.isNotEmpty() }
            connectingAboveOutput(); peer.attachedGate!!.countDown()
            await { f.vm.persistentTerminals.state.value.attached }
            connectingAboveOutput()
            assertFalse(f.vm.persistentTerminals.state.value.inputEnabled)
            if (!desktop) {
                assertEquals("Phone status bar after theme recomposition", android.graphics.Color.BLACK,
                    compose.activity.window.statusBarColor)
                val surface = compose.onNodeWithTag("terminalPhoneSurface")
                val pixels = surface.captureToImage().toPixelMap()
                val statusTop = compose.onNodeWithTag("terminalConnectionStatusRow").fetchSemanticsNode().boundsInRoot.top
                val insetHeight = (statusTop - surface.fetchSemanticsNode().boundsInRoot.top).toInt()
                assertTrue("Fixture must exercise a real top safeDrawing inset", insetHeight > 0)
                val statusBottom = compose.onNodeWithTag("terminalConnectionStatusRow").fetchSemanticsNode().boundsInRoot.bottom
                val stripHeight = (statusBottom - surface.fetchSemanticsNode().boundsInRoot.top).toInt()
                for (y in 0 until stripHeight) {
                    assertEquals("Terminal safeDrawing/status strip row $y", androidx.compose.ui.graphics.Color.Black,
                        pixels[pixels.width - 2, y])
                }
            }
            screenshot(if (desktop) "initial-desktop-replay" else "initial-phone-replay")
            peer.replayGate!!.countDown()
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            compose.onNodeWithTag("terminalViewerStatus").assertDoesNotExist()
            compose.onNodeWithTag("terminalRecovery").assertDoesNotExist()
            assertEquals(TerminalTabState.Connected, f.vm.terminalTabs.value.single().state)
            assertEquals(1, peer.attachments.size)
            assertEquals(1, peer.requests.count { it.method == "POST" && it.uri.path.endsWith("/terminal") })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun lostSocketBlocksRecoveryDuringAutomaticRetryThenOffersWorkingManualRetry() {
        val peer = UnifiedTerminalPeer().apply { seed("existing") }
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            val listReadsBeforeLoss = peer.requests.count { it.method == "GET" && it.uri.path.endsWith("/terminal") }
            val states = java.util.concurrent.CopyOnWriteArrayList<TerminalTabState>()
            val observations = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                observations.launch { f.vm.terminalTabs.collect { tabs -> tabs.singleOrNull()?.state?.let(states::add) } }
                peer.rejectPersistentHandshake = true
                peer.disconnectPersistent()
                await { f.vm.persistentTerminals.state.value.retryPending }
                await { f.vm.terminalTabs.value.single().state == TerminalTabState.Reconnecting }
                compose.onNodeWithTag("terminalRecovery").assertDoesNotExist()
                assertEquals(TerminalRecoveryAction.None, f.vm.terminalTabs.value.single().recoveryAction)
                compose.runOnIdle { f.vm.persistentTerminals.reconnect() }
                await { !f.vm.persistentTerminals.state.value.connectionBusy }
                await { f.vm.terminalTabs.value.single().state == TerminalTabState.Disconnected }
                assertTrue(f.vm.persistentTerminals.state.value.error)
                assertEquals("Initial snapshot plus exactly three automatic retries", 4,
                    peer.requests.count { it.uri.path.endsWith("/snapshot") })
                compose.onNodeWithTag("terminalRecovery").assertIsDisplayed()
                peer.rejectPersistentHandshake = false
                compose.onNodeWithTag("terminalRecovery").performClick()
                await { f.vm.persistentTerminals.state.value.inputEnabled }
                compose.onNodeWithTag("terminalViewerStatus").assertDoesNotExist()
                assertTrue(states.contains(TerminalTabState.Reconnecting))
                assertEquals(listReadsBeforeLoss, peer.requests.count { it.method == "GET" && it.uri.path.endsWith("/terminal") })
                assertFalse(peer.requests.any { it.method == "DELETE" || it.method == "POST" && it.uri.path.endsWith("/terminal") })
            } finally { observations.cancel() }
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun verifiedLiveFramesClearRestoringWithoutReapplyingTheCheckpointOrReplay() {
        val peer = UnifiedTerminalPeer().apply {
            seed("existing")
            snapshotTail = 400L
            replayOutput = "REPLAY café\r\n"
            replayGate = CountDownLatch(1)
            omitReplayComplete = true
            liveOutput = listOf("HTOP frame 1\r\n", "HTOP frame 2\r\n")
        }
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        fun screen() = f.vm.persistentTerminals.emulator.renderSelectionText()
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { screen().contains("REPLAY café") }
            assertFalse(f.vm.persistentTerminals.state.value.inputEnabled)
            compose.onNodeWithText(label(R.string.persistent_connecting)).assertIsDisplayed()
            compose.runOnIdle { f.vm.sendTerminalInput("not yet") }
            assertTrue(peer.inputs.isEmpty())
            assertEquals("400", peer.attachments.single()["cursor"])

            peer.replayGate!!.countDown()
            await { f.vm.persistentTerminals.state.value.inputEnabled && screen().contains("HTOP frame 2") }
            compose.onNodeWithTag("terminalViewerStatus").assertDoesNotExist()
            compose.onNodeWithTag("terminalRecovery").assertDoesNotExist()
            assertEquals(listOf("PERSISTENT existing", "REPLAY café", "HTOP frame 1", "HTOP frame 2"),
                screen().lineSequence().filter { it.isNotBlank() }.toList())
            compose.runOnIdle { f.vm.sendTerminalInput("now live") }
            await { peer.inputs.any { it.bytes.drop(5).toByteArray().toString(Charsets.UTF_8) == "now live" } }

            // A metadata refresh must not present an already live terminal as restoring.
            peer.listGate = CountDownLatch(1)
            compose.runOnIdle { f.vm.persistentTerminals.refresh() }
            await { f.vm.persistentTerminals.state.value.loading }
            assertEquals(TerminalTabState.Connected, f.vm.terminalTabs.value.single().state)
            compose.onNodeWithTag("terminalViewerStatus").assertDoesNotExist()
            peer.listGate!!.countDown()
            await { !f.vm.persistentTerminals.state.value.loading }
            assertEquals(1, peer.attachments.size)
            assertEquals(1, peer.requests.count { it.uri.path.endsWith("/snapshot") })

            peer.rejectPersistentHandshake = true
            peer.disconnectPersistent()
            await { f.vm.terminalTabs.value.single().state == TerminalTabState.Reconnecting }
            assertFalse(f.vm.persistentTerminals.state.value.inputEnabled)
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun terminalListEventDuringBackoffDoesNotCancelTheRetryForTheSameSelection() {
        val peer = UnifiedTerminalPeer().apply { seed("existing") }
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        fun snapshots() = peer.requests.count { it.uri.path.endsWith("/snapshot") }
        fun listReads() = peer.requests.count { it.method == "GET" && it.uri.path.endsWith("/terminal") }
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            peer.rejectPersistentHandshake = true
            peer.disconnectPersistent()
            // The first retry fails at upgrade. The next, longer backoff already has a scheduled retry.
            await { snapshots() == 2 && f.vm.persistentTerminals.state.value.retryPending }
            val before = listReads()
            peer.rejectPersistentHandshake = false
            compose.runOnIdle { f.terminalListChanged() }
            await { listReads() > before && !f.vm.persistentTerminals.state.value.loading }
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            assertEquals("existing", f.vm.persistentTerminals.state.value.selectedId)
            assertEquals(3, snapshots())
            assertEquals(2, peer.attachments.size)
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun explicitCompletionAcceptsAmbiguousOffsetsAndTicketBoundControllerWithoutInitialIds() {
        val peer = UnifiedTerminalPeer().apply {
            seed("existing")
            snapshotTail = 128L
            omitAttachedIds = true
            replayOffsetsOverride = buildJsonObject {
                put("requestedOffset", 128)
                put("availableOffset", 0)
                put("endOffset", 256)
            }
            replayOutput = "RESTORED\r\n"
            replayGate = CountDownLatch(1)
        }
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.persistentTerminals.emulator.renderSelectionText().contains("RESTORED") }
            assertTrue(f.vm.persistentTerminals.state.value.attached)
            assertFalse(f.vm.persistentTerminals.state.value.inputEnabled)

            peer.replayGate!!.countDown()
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            compose.runOnIdle { f.vm.sendTerminalInput("controller input") }
            await { peer.inputs.any { it.bytes.drop(5).toByteArray().toString(Charsets.UTF_8) == "controller input" } }
            assertEquals("128", peer.attachments.single()["cursor"])
            assertFalse(f.vm.persistentTerminals.state.value.error)
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun tabSwitchDuringHeldReplayRejectsOldCallbacksWithoutPhantomReconnect() {
        val peer = UnifiedTerminalPeer().apply { seed("one"); seed("two"); replayGate = CountDownLatch(1) }
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.persistentTerminals.state.value.attached }
            val original = f.vm.activeTerminalTabId.value!!
            val other = f.vm.terminalTabs.value.single { it.id != original }
            assertEquals(TerminalTabState.Inactive, other.state)
            assertEquals(TerminalRecoveryAction.None, other.recoveryAction)
            compose.onNodeWithTag("terminalTab:${other.id}").performClick()
            await { f.vm.activeTerminalTabId.value == other.id && peer.attachments.size == 2 && f.vm.persistentTerminals.state.value.attached }
            assertFalse(f.vm.persistentTerminals.state.value.reconnecting)
            assertEquals(TerminalTabState.Connecting, f.vm.terminalTabs.value.single { it.id == other.id }.state)
            compose.onNodeWithTag("terminalRecovery").assertDoesNotExist()
            peer.replayGate!!.countDown() // Both sockets can now deliver their queued old/new completion.
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            assertEquals(other.id, f.vm.activeTerminalTabId.value)
            assertEquals("two", f.vm.persistentTerminals.state.value.snapshot!!.info.id)
            assertEquals(TerminalTabState.Inactive, f.vm.terminalTabs.value.single { it.id == original }.state)
            compose.onNodeWithText(label(R.string.chat_terminal_reconnecting)).assertDoesNotExist()
            compose.onNodeWithTag("terminalViewerStatus").assertDoesNotExist()
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun endedOrdinaryPtyStillOffersRestartAndPreservesItsTab() {
        val peer = UnifiedTerminalPeer(capability = false)
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.terminalConnected.value }
            val tabId = f.vm.activeTerminalTabId.value!!
            peer.missingOrdinary = true
            peer.disconnectOrdinary()
            await { f.vm.terminalTabs.value.single().state == TerminalTabState.Exited }
            compose.onNodeWithTag("terminalRecovery").assertIsDisplayed()
            assertEquals(TerminalRecoveryAction.Restart, f.vm.terminalTabs.value.single().recoveryAction)
            peer.missingOrdinary = false
            compose.onNodeWithTag("terminalRecovery").performClick()
            await { f.vm.terminalConnected.value }
            assertEquals(tabId, f.vm.activeTerminalTabId.value)
            assertEquals(2, peer.requests.count { it.method == "POST" && it.uri.path == "/api/pty" })
            compose.onNodeWithTag("terminalConnectionStatusRow").assertDoesNotExist()
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun foregroundEmptyPersistentSessionCreatesAndDisplaysItsFirstTerminal() {
        val f = Fixture(UnifiedTerminalPeer()) // Deliberately no pre-existing PTY.
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.persistentTerminals.state.value.replayReady }
            val tab = f.vm.terminalTabs.value.single()
            assertTrue(tab.persistent)
            assertEquals(tab.id, f.vm.activeTerminalTabId.value)
            compose.onNodeWithTag("terminalTab:${tab.id}").assertIsDisplayed()
            compose.onNodeWithTag("terminalViewport").assertExists()
            val discovery = f.peer.requests.indexOfFirst { it.method == "GET" && it.uri.path.endsWith("/terminal") }
            val creation = f.peer.requests.indexOfFirst { it.method == "POST" && it.uri.path.endsWith("/terminal") }
            assertTrue("The successful list must precede creation", discovery >= 0 && creation > discovery)
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path.endsWith("/terminal") })
            assertFalse(f.peer.requests.any { it.method == "POST" && it.uri.path == "/api/pty" })
            assertTrue(f.vm.persistentTerminals.state.value.controller)
            assertEquals("controller", f.peer.attachments.last()["role"])
            assertNotEquals("true", f.peer.attachments.last()["takeover"])
            compose.runOnIdle { f.vm.openTerminalSession() }
            await { !f.vm.terminal.openPhase.value.busy && !f.vm.persistentTerminals.state.value.loading }
            assertEquals(1, f.vm.terminalTabs.value.size)
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path.endsWith("/terminal") })
            assertTrue(f.peer.inputs.isEmpty())
            assertFalse(f.peer.requests.any { it.method == "DELETE" })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun newFromSelectedOrdinaryTabCreatesAndDisplaysPersistentTerminal() {
        val f = Fixture(UnifiedTerminalPeer(capability = false))
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.terminalConnected.value }
            val ordinary = f.vm.terminalTabs.value.single()
            assertFalse(ordinary.persistent)
            f.peer.capability = true
            compose.runOnIdle { f.vm.openTerminalSession() }
            await { f.vm.persistentTerminals.state.value.visible && !f.vm.persistentTerminals.state.value.loading && !f.vm.terminal.openPhase.value.busy }
            assertEquals(ordinary.id, f.vm.activeTerminalTabId.value)
            assertTrue(f.vm.persistentTerminals.state.value.terminals.isEmpty())
            assertFalse(f.peer.requests.any { it.method == "POST" && it.uri.path.endsWith("/terminal") })
            compose.onNodeWithTag("terminalNew").performClick()
            compose.onAllNodesWithText(label(R.string.terminal_scope_session)).onLast().performClick()
            await { f.vm.terminalTabs.value.size == 2 && f.vm.persistentTerminals.state.value.replayReady }
            assertEquals(ordinary.id, f.vm.terminalTabs.value.single { !it.persistent }.id)
            val created = f.vm.terminalTabs.value.single { it.persistent }
            assertEquals(created.id, f.vm.activeTerminalTabId.value)
            compose.onNodeWithTag("terminalTab:${created.id}").assertIsDisplayed()
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path.endsWith("/terminal") })
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path == "/api/pty" })
            assertFalse(f.peer.requests.any { it.method == "DELETE" })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun preAttachedControllerCloseOnExistingTerminalRetriesAsObserverWithoutPtyMutation() {
        val tail = 4_294_967_331L
        val peer = UnifiedTerminalPeer().apply {
            seed("existing")
            occupiedTerminalId = "existing"
            snapshotTail = tail
            replayOutput = "existing terminal replay\r\n"
        }
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.persistentTerminals.state.value.viewerConnected }
            val state = f.vm.persistentTerminals.state.value
            assertEquals("existing", state.selectedId)
            assertFalse(state.inputEnabled)
            assertTrue(f.vm.persistentTerminals.emulator.renderSelectionText().contains("existing terminal replay"))

            val attempts = peer.attachments.toList()
            assertEquals(listOf("controller", "observer"), attempts.map { it["role"] })
            assertTrue(attempts.all { it["id"] == "existing" && it["takeover"] == "false" && it["cursor"] == "$tail" })
            assertEquals(2, attempts.mapNotNull { it["attachment_id"] }.distinct().size)
            assertEquals(2, attempts.mapNotNull { it["ticket"] }.distinct().size)

            val requests = peer.requests.toList()
            val target = "/api/experimental/persistent-pty/existing/"
            assertTrue(requests.takeWhile { it.uri.path != "${target}snapshot" }
                .any { it.method == "GET" && it.uri.path == "/api/experimental/session/ses_a/terminal" })
            assertEquals(listOf(
                "GET snapshot", "POST connect-token", "GET connect",
                "GET snapshot", "POST connect-token", "GET connect",
            ), requests.filter { it.uri.path.startsWith(target) }.map { "${it.method} ${it.uri.path.removePrefix(target)}" })
            assertTrue(requests.filter { it.uri.path.contains("/terminal") ||
                it.uri.path.startsWith("/api/experimental/persistent-pty/") || it.uri.path.startsWith("/api/pty")
            }.all { it.method == "GET" || it.method == "POST" && it.uri.path.endsWith("/connect-token") })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun persistentUsesNormalChromeWithObserverControlNewSelectHideAndConfirmedRemove() {
        val f = Fixture(UnifiedTerminalPeer().apply { seed("existing"); occupiedTerminalId = "existing" })
        val visible = mutableStateOf(true)
        val tabAction = mutableStateOf<dev.minios.ocremote.ui.navigation.SessionTabAction?>(null)
        try {
            show(f, visible, tabAction = tabAction)
            await { f.vm.persistentTerminals.state.value.replayReady }
            compose.onNodeWithTag("terminalViewport").assertExists()
            compose.onNodeWithText(label(R.string.persistent_workspace_title)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.persistent_title)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.persistent_observer)).assertIsDisplayed()
            val original = f.vm.activeTerminalTabId.value!!
            assertTrue(original.startsWith("session:ses_a:"))
            assertEquals("observer", f.peer.attachments.last()["role"])
            assertNotEquals("true", f.peer.attachments.last()["takeover"])
            screenshot("persistent-observer")
            compose.onNodeWithTag("terminalViewport").performMouseInput { click(center) }
            compose.onRoot().performKeyInput { pressKey(Key.X) }
            compose.runOnIdle { f.vm.sendTerminalInput("blocked"); f.vm.resizeTerminal(90, 30) }
            compose.waitForIdle()
            assertTrue(f.peer.inputs.isEmpty())
            assertFalse(f.peer.requests.any { it.method == "PUT" })

            action(R.string.persistent_takeover)
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            assertEquals("true", f.peer.attachments.last()["takeover"])
            compose.onNodeWithTag("terminalViewport").performMouseInput { click(center) }
            compose.onRoot().performKeyInput { pressKey(Key.X) }
            await { f.peer.inputs.isNotEmpty() }
            val frame = f.peer.inputs.last()
            assertTrue(frame.persistent)
            assertEquals(1, frame.bytes[0].toInt())
            assertTrue(f.peer.inputs.any { it.bytes.drop(5).toByteArray().toString(Charsets.UTF_8).contains("x") })
            compose.runOnIdle {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("fixture", "fixture paste"))
                f.vm.setTerminalFontSize(17f)
            }
            await { f.vm.terminalFontSizeSp.value == 17f }
            compose.onRoot().performKeyInput {
                keyDown(Key.CtrlLeft); keyDown(Key.ShiftLeft); pressKey(Key.V); keyUp(Key.ShiftLeft); keyUp(Key.CtrlLeft)
            }
            await { f.peer.inputs.any { it.bytes.drop(5).toByteArray().toString(Charsets.UTF_8) == "\u001b[200~fixture paste\u001b[201~" } }
            action(R.string.terminal_zoom_reset)
            await { f.vm.terminalFontSizeSp.value == 13f }
            action(R.string.session_rename_button)
            compose.onNode(hasSetTextAction() and hasText(label(R.string.persistent_name))).performTextReplacement("Renamed fixture")
            compose.onNodeWithText(label(R.string.server_save)).performClick()
            await { f.vm.persistentTerminals.state.value.selected?.title == "Renamed fixture" }
            screenshot("persistent-controller")
            action(R.string.persistent_detach)
            await { f.vm.persistentTerminals.state.value.replayReady && !f.vm.persistentTerminals.state.value.controller }
            val count = f.peer.inputs.size
            compose.runOnIdle { f.vm.sendTerminalInput("blocked after release") }
            compose.waitForIdle(); assertEquals(count, f.peer.inputs.size)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            assertFalse(f.vm.persistentTerminals.state.value.attached)
            runBlocking(Dispatchers.Main) { f.vm.sendTerminalInput("blocked in background"); f.vm.resizeTerminal(100, 30) }
            assertEquals(count, f.peer.inputs.size)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            await { f.vm.persistentTerminals.state.value.replayReady }
            assertFalse(f.vm.persistentTerminals.state.value.controller)

            compose.onNodeWithTag("terminalNew").performClick()
            compose.onAllNodesWithText(label(R.string.terminal_scope_session)).onLast().performClick()
            await { f.vm.terminalTabs.value.size == 2 && f.vm.persistentTerminals.state.value.replayReady }
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path.endsWith("/terminal") })
            val created = f.vm.activeTerminalTabId.value!!
            assertNotEquals(original, created)
            compose.onNodeWithTag("terminalTab:$original").performClick()
            await { f.vm.activeTerminalTabId.value == original && f.vm.persistentTerminals.state.value.replayReady }
            // Closing the viewer detaches its socket, preserving both actual server PTYs.
            val detached = f.peer.detached.get()
            action(R.string.terminal_hide)
            await { !f.vm.persistentTerminals.state.value.visible && f.peer.detached.get() > detached }
            assertFalse(f.peer.requests.any { it.method == "DELETE" })
            compose.runOnIdle { tabAction.value = dev.minios.ocremote.ui.navigation.SessionTabAction.OPEN_MENU }
            compose.onNodeWithText(label(R.string.tool_terminal)).performScrollTo().performClick()
            await { f.vm.persistentTerminals.state.value.replayReady }
            assertEquals(2, f.vm.terminalTabs.value.size)
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path.endsWith("/terminal") })
            // Close tab is explicit process removal, confirmed before DELETE; cancelling keeps it.
            action(R.string.chat_terminal_close_tab)
            compose.onNodeWithText(label(R.string.cancel)).performClick()
            assertFalse(f.peer.requests.any { it.method == "DELETE" })
            action(R.string.chat_terminal_close_tab)
            compose.onNodeWithText(label(R.string.delete)).performClick()
            await { f.peer.requests.any { it.method == "DELETE" } && f.vm.terminalTabs.value.size == 1 }
            assertEquals("/api/experimental/persistent-pty/existing", f.peer.requests.single { it.method == "DELETE" }.uri.path)
            // The advanced-off preference keeps the event log out of the existing terminal overflow.
            overflow()
            compose.onNodeWithText(label(R.string.persistent_session_events)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.persistent_history_snapshot)).assertExists()
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun truncatedReplayKeepsTheConnectionUsableAndReportsIncompleteHistory() {
        val f = Fixture(UnifiedTerminalPeer().apply { seed("existing"); truncatedReplay = true })
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            assertTrue(f.vm.persistentTerminals.state.value.replayTruncated)
            assertFalse(f.vm.persistentTerminals.state.value.error)
            assertEquals(1, f.peer.attachments.size)
            compose.runOnIdle { f.vm.sendTerminalInput("after gap") }
            await { f.peer.inputs.any { it.bytes.drop(5).toByteArray().toString(Charsets.UTF_8) == "after gap" } }
            compose.onNodeWithText(context.getString(R.string.terminal_replay_gap_status,
                label(R.string.persistent_controller))).assertExists()
            assertEquals(1, f.peer.attachments.size)
            assertFalse(f.peer.requests.any { it.method == "POST" && it.uri.path.endsWith("/terminal") })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun newWorkspaceTerminalKeepsSessionTerminalAndCancelCreatesNothing() {
        val f = Fixture(UnifiedTerminalPeer().apply { seed("existing") })
        val visible = mutableStateOf(true)
        try {
            show(f, visible, foregroundBeforeOpen = true)
            await { f.vm.persistentTerminals.state.value.inputEnabled }
            compose.onNodeWithTag("terminalNew").performClick()
            compose.onNodeWithText(label(R.string.cancel)).performClick()
            assertFalse(f.peer.requests.any { it.method == "POST" && (it.uri.path.endsWith("/terminal") || it.uri.path == "/api/pty") })
            compose.onNodeWithTag("terminalNew").performClick()
            compose.onAllNodesWithText(label(R.string.terminal_scope_workspace)).onLast().performClick()
            await { f.vm.terminalTabs.value.size == 2 && f.vm.terminalConnected.value && !f.vm.terminal.isPersistent.value }
            assertEquals(1, f.vm.terminalTabs.value.count { it.persistent })
            assertEquals(1, f.vm.terminalTabs.value.count { !it.persistent })
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path == "/api/pty" })
            assertFalse(f.peer.requests.any { it.method == "DELETE" || (it.method == "POST" && it.uri.path.endsWith("/terminal")) })
            overflow()
            compose.onNodeWithText(label(R.string.terminal_paste)).assertDoesNotExist()
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun ordinaryFallbackRemainsAccessibleWhenPersistentSupportAppears() {
        val f = Fixture(UnifiedTerminalPeer(capability = false))
        val visible = mutableStateOf(true)
        try {
            show(f, visible)
            await { f.vm.terminalConnected.value }
            val ordinary = f.vm.activeTerminalTabId.value!!
            assertFalse(f.vm.terminalTabs.value.single().persistent)
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path == "/api/pty" })
            f.peer.capability = true
            f.peer.seed("discovered")
            compose.runOnIdle { f.vm.openTerminalSession() }
            await { f.vm.terminalTabs.value.size == 2 }
            assertEquals(ordinary, f.vm.activeTerminalTabId.value)
            screenshot("mixed-tabs")
            assertFalse(f.peer.requests.any { it.method == "POST" && it.uri.path.endsWith("/terminal") })
            val persistent = f.vm.terminalTabs.value.single { it.persistent }.id
            compose.onNodeWithTag("terminalTab:$persistent").performClick()
            await { f.vm.persistentTerminals.state.value.replayReady }
            compose.onNodeWithTag("terminalTab:$ordinary").performClick()
            await { f.vm.activeTerminalTabId.value == ordinary && f.vm.terminalConnected.value }
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path == "/api/pty" })
            assertFalse(f.peer.requests.any { it.method == "DELETE" })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun unknownCapabilityRetriesWithoutCreatingAndUnsupportedUsesOrdinary() {
        val f = Fixture(UnifiedTerminalPeer(capability = null).apply { listStatus = 500 })
        val visible = mutableStateOf(true)
        try {
            show(f, visible)
            await { f.vm.terminal.error.value }
            compose.onNodeWithText(label(R.string.terminal_support_unknown)).assertIsDisplayed()
            assertFalse(f.peer.requests.any { it.method == "POST" })
            f.peer.capability = false
            compose.onNodeWithTag("terminalNew").performClick()
            // New now asks for a type. Merely opening the picker must not create anything.
            assertFalse(f.peer.requests.any { it.method == "POST" })
            compose.onAllNodesWithText(label(R.string.terminal_scope_session)).onLast().performClick()
            await { !f.vm.terminal.openPhase.value.busy }
            // An explicit session choice cannot fall back to an ordinary PTY on unsupported.
            assertTrue(f.vm.terminalTabs.value.isEmpty())
            assertFalse(f.peer.requests.any { it.method == "POST" })
            compose.onNodeWithTag("terminalNew").performClick()
            compose.onAllNodesWithText(label(R.string.terminal_scope_workspace)).onLast().performClick()
            await { f.vm.terminalConnected.value }
            assertFalse(f.vm.terminalTabs.value.single().persistent)
            assertEquals(1, f.peer.requests.count { it.method == "POST" && it.uri.path == "/api/pty" })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun v1StillUsesWorkspacePtyAndPhoneDrawer() {
        val f = Fixture(UnifiedTerminalPeer(v1 = true))
        val visible = mutableStateOf(true)
        try {
            show(f, visible, desktop = false)
            await { f.vm.terminalConnected.value }
            compose.onNodeWithTag("terminalViewport").assertExists()
            assertFalse(f.vm.terminalTabs.value.single().persistent)
            val create = f.peer.requests.single { it.method == "POST" && it.uri.path == "/pty" }
            assertEquals("/fixture/ses_a", create.headers["x-opencode-directory"])
            assertTrue(create.uri.rawQuery.orEmpty().contains("workspace=workspace-a"))
            assertFalse(f.peer.requests.any { it.uri.path.startsWith("/api/experimental") })
            compose.onNodeWithTag("terminalDrawerEdge").performTouchInput { click(center) }
            compose.onNodeWithText(label(R.string.chat_terminal_new_tab)).assertExists()
            screenshot("ordinary-phone-drawer")
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun v1TerminalOpensBeforeChildScanFinishesAndShowsCreationThenConnection() {
        val peer = UnifiedTerminalPeer(v1 = true).apply {
            childrenGate = CountDownLatch(1)
            createGate = CountDownLatch(1)
            ticketGate = CountDownLatch(1)
        }
        val f = Fixture(peer)
        val visible = mutableStateOf(true)
        fun status(id: Int) {
            compose.onNodeWithTag("terminalViewerStatus").assertTextEquals(label(id)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.terminal_checking_support)).assertDoesNotExist()
        }
        try {
            show(f, visible, desktop = false)
            await { peer.requests.any { it.uri.path == "/session/ses_a/children" } }
            await { peer.requests.any { it.method == "POST" && it.uri.path == "/pty" } }
            status(R.string.chat_terminal_starting)
            assertFalse(peer.requests.any { it.uri.path == "/session/ses_a/message" })
            peer.createGate!!.countDown()
            await { peer.requests.any { it.uri.path.endsWith("/connect-token") } }
            status(R.string.home_connecting)
            assertFalse(f.vm.terminalConnected.value)
            peer.ticketGate!!.countDown()
            await { f.vm.terminalConnected.value }
            val existing = f.vm.activeTerminalTabId.value
            val reopened = CompletableDeferred<Boolean>()
            compose.runOnIdle { f.vm.closeTerminalSession(); f.vm.openTerminalSession { reopened.complete(it) } }
            assertTrue(runBlocking { withTimeout(5000) { reopened.await() } })
            assertEquals(existing, f.vm.activeTerminalTabId.value)
            assertEquals(1, peer.requests.count { it.uri.path == "/api/info" })
            assertEquals(1, peer.requests.count { it.uri.path == "/global/health" })
            assertEquals(1, peer.requests.count { it.method == "POST" && it.uri.path == "/pty" })
            assertEquals(1, peer.requests.count { it.uri.path.endsWith("/connect-token") })
            assertEquals(1, peer.requests.count { it.headers["upgrade"].equals("websocket", true) })
        } finally {
            peer.createGate?.countDown()
            peer.ticketGate?.countDown()
            peer.childrenGate?.countDown()
            compose.runOnIdle { visible.value = false }
            f.close()
        }
    }

    @Test fun persistentPhoneUsesTheSameDrawerExtraKeysAndKeyboard() {
        val f = Fixture(UnifiedTerminalPeer().apply { seed("phone") })
        val visible = mutableStateOf(true)
        try {
            compose.activityRule.scenario.onActivity { activity ->
                activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            show(f, visible, desktop = false)
            await { f.vm.persistentTerminals.state.value.inputEnabled && f.vm.terminalConnected.value }
            compose.onNodeWithTag("terminalViewport").assertExists()
            compose.onNodeWithTag("terminalViewerStatus").assertDoesNotExist()
            compose.onNodeWithText("/").performClick()
            await { f.peer.inputs.any { it.bytes.drop(5).toByteArray().toString(Charsets.UTF_8) == "/" } }
            assertNotEquals("true", f.peer.attachments.last()["takeover"])
            compose.onNodeWithTag("terminalDrawerEdge").performTouchInput { click(center) }
            compose.onNodeWithText(label(R.string.chat_terminal_keyboard)).performClick()
            compose.onNodeWithText("/").performClick()
            await { f.peer.inputs.any { it.bytes.drop(5).toByteArray().toString(Charsets.UTF_8) == "/" } }
            screenshot("persistent-phone")
            compose.onNodeWithTag("terminalDrawerEdge").performTouchInput { click(center) }
            overflow()
            compose.onNodeWithText(label(R.string.terminal_extra_keys)).performScrollTo().performClick()
            // Preference belongs to the existing shared surface, not a second persistent key panel.
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            compose.onNodeWithText("/").assertDoesNotExist()
            assertFalse(f.peer.requests.any { it.method == "DELETE" })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun nativeSessionTerminalRoutesOpenDisplayedSessionAndBackDetachesWithoutCreating() {
        val f = Fixture(UnifiedTerminalPeer().apply { seed("a-terminal", "ses_a"); seed("b-terminal", "ses_b") })
        val visible = mutableStateOf(true)
        lateinit var navigation: NavHostController
        var b: ChatViewModel? = null
        try {
            f.start()
            compose.setContent {
                OpenCodeTheme(darkTheme = true, dynamicColor = false, amoledDark = true) {
                    if (visible.value) {
                        navigation = rememberNavController()
                        NavHost(navigation, startDestination = "fixture-list") {
                            composable("fixture-list") {
                                Column {
                                    listOf("ses_a", "ses_b").forEach { id -> TextButton(onClick = { navigation.navigate(f.route(id)) }) { Text("Open $id terminal") } }
                                }
                            }
                            composable(Screen.Chat.routePattern, arguments = Screen.Chat.arguments) { entry ->
                                val model = remember(entry) {
                                    if (entry.arguments!!.getString("sessionId") == "ses_a") f.vm else f.model("ses_b").also { b = it }
                                }
                                ChatRoute(onNavigateBack = { navigation.popBackStack() }, isServerConnected = true,
                                    startInTerminalMode = entry.arguments!!.getBoolean("openTerminal"), desktopTabsVisible = true, viewModel = model)
                            }
                        }
                    }
                }
            }
            compose.onNodeWithText("Open ses_b terminal").performClick()
            await { b?.persistentTerminals?.state?.value?.replayReady == true }
            val modelB = requireNotNull(b)
            assertEquals("ses_b", modelB.sessionId)
            assertEquals("/fixture/ses_b", modelB.getSessionDirectory())
            assertTrue(modelB.activeTerminalTabId.value!!.startsWith("session:ses_b:"))
            compose.runOnIdle { assertEquals(modelB.serverId, navigation.currentBackStackEntry!!.arguments!!.getString("serverId")); navigation.popBackStack() }
            await { !modelB.persistentTerminals.state.value.attached }
            compose.onNodeWithText("Open ses_a terminal").performClick()
            await { f.vm.persistentTerminals.state.value.replayReady }
            assertTrue(f.vm.activeTerminalTabId.value!!.startsWith("session:ses_a:"))
            assertEquals("/fixture/ses_a", f.vm.getSessionDirectory())
            assertFalse(f.peer.requests.any { it.method == "DELETE" || it.method == "POST" && it.uri.path.endsWith("/terminal") })
        } finally { compose.runOnIdle { visible.value = false }; f.close() }
    }

    @Test fun manuallyOpenedTerminalRestoresItsLayoutAndExistingPtyAfterSavedStateRecreation() {
        val f = Fixture(UnifiedTerminalPeer().apply { seed("restored-terminal", "ses_a") })
        val visible = mutableStateOf(true)
        try {
            f.start()
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                    if (visible.value) ChatRoute(onNavigateBack = {}, viewModel = f.vm)
                }
            }
            await { f.vm.uiState.value.sessionLoaded }
            compose.onNodeWithTag("terminalViewport").assertDoesNotExist()
            compose.onNodeWithContentDescription(label(R.string.more_options)).performClick()
            compose.onNodeWithText(label(R.string.tool_terminal)).performScrollTo().performClick()
            await { f.vm.terminalConnected.value }
            val terminalId = requireNotNull(f.vm.activeTerminalTabId.value)
            compose.onNodeWithTag("terminalViewport").assertIsDisplayed()

            restoration.emulateSavedInstanceStateRestore()

            compose.onNodeWithTag("terminalViewport").assertIsDisplayed()
            await { f.vm.terminalConnected.value }
            assertEquals(terminalId, f.vm.activeTerminalTabId.value)
            assertFalse(f.peer.requests.any { it.method == "DELETE" || it.method == "POST" && it.uri.path.endsWith("/terminal") })
        } finally {
            compose.runOnIdle { visible.value = false }
            f.close()
        }
    }

    private fun show(f: Fixture, visible: State<Boolean>, desktop: Boolean = true,
        tabAction: MutableState<dev.minios.ocremote.ui.navigation.SessionTabAction?> = mutableStateOf(null),
        foregroundBeforeOpen: Boolean = false,
        darkTheme: Boolean = true,
    ) {
        f.start()
        if (foregroundBeforeOpen) runBlocking(Dispatchers.Main) { f.vm.terminal.setForeground(true) }
        compose.setContent {
            val configuration = android.content.res.Configuration(LocalConfiguration.current).apply {
                if (!desktop) { keyboard = android.content.res.Configuration.KEYBOARD_NOKEYS; hardKeyboardHidden = android.content.res.Configuration.HARDKEYBOARDHIDDEN_YES }
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
            OpenCodeTheme(darkTheme = darkTheme, dynamicColor = false, amoledDark = true) {
                if (visible.value) ChatRoute(onNavigateBack = {}, isServerConnected = true,
                    desktopTabsVisible = desktop, startInTerminalMode = true, viewModel = f.vm,
                    requestedTabAction = tabAction.value, onTabActionHandled = { tabAction.value = null })
            }
            }
        }
    }

    private class Fixture(val peer: UnifiedTerminalPeer) {
        private val base = InstrumentationRegistry.getInstrumentation().targetContext
        private val namespace = "unified-terminal-${UUID.randomUUID()}"
        private val root = File(base.cacheDir, namespace).apply { check(mkdirs()) }
        private val prefs = mutableSetOf<String>()
        private val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getCacheDir() = root
            override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences("$namespace-$name".also(prefs::add), mode)
        }
        private val json = NetworkModule.provideJson()
        private val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
        }
        private val settings = SettingsRepository(store, json, context)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val events = ServerEventStore(scope)
        private val connections = ServerConnectionStateRepository()
        private val server = ServerConfig(namespace, peer.url, name = "Terminal fixture")
        private val client = NetworkModule.provideHttpClient(json).also { http ->
            http.requestPipeline.intercept(HttpRequestPipeline.Before) {
                check(this.context.url.host == "127.0.0.1" && this.context.url.port == peer.port) { "Non-fixture network prohibited" }
            }
        }
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val models = ViewModelStore()
        lateinit var vm: ChatViewModel
        fun route(id: String) = Screen.Chat.createRoute(server.id, id, openTerminal = true)
        fun terminalListChanged() = events.processEvent(SseEvent.PersistentTerminalsChanged("ses_a"), server.id)
        fun model(id: String): ChatViewModel {
            val model = ChatViewModel(context, SavedStateHandle(mapOf("serverId" to server.id,
                "sessionId" to id)), events, api, DraftRepository(context), settings,
                PendingPromptRepository(context, json), connections, SessionWorkspaceRepository(context, json), json,
                dev.minios.ocremote.files.fixtureFileTransfers(context, api, connections, scope), server)
            models.put("terminal-$id", model)
            return model
        }
        fun start() = runBlocking {
            settings.setReadingAutoHide(false)
            connections.updateConfigurations(listOf(server))
            events.setSessions(server.id, listOf(Session("ses_a", directory = "/fixture/ses_a", title = "Fixture ses_a", time = Session.Time(1, 1))))
            withContext(Dispatchers.Main.immediate) {
                vm = model("ses_a")
                val connectionJob = scope.coroutineContext.job
                ServerTerminalRegistry.connectionStarted(server, connectionJob)
                ServerTerminalRegistry.setServerAvailable(server, connectionJob, true)
                connections.updateConnectedServerIds(setOf(server.id))
            }
        }
        fun close() = runBlocking {
            withContext(Dispatchers.Main.immediate) { models.clear(); ServerTerminalRegistry.clearForServer(server.id); scope.cancel() }
            peer.close(); client.close()
            prefs.forEach(base::deleteSharedPreferences)
            root.deleteRecursively()
            assertTrue("Fixture errors: ${peer.failures}", peer.failures.isEmpty())
        }
    }
}

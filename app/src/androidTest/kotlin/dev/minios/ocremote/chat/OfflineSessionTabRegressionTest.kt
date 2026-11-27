package dev.minios.ocremote.chat

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.core.view.children
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.R
import dev.minios.ocremote.SharedAttachmentIntent
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.CACHED_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SESSION_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.TITLE
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.WEB_BOOTSTRAP_PATH
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.WEB_SESSION_TITLE
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.SessionReadMarker
import dev.minios.ocremote.domain.model.WebOpeningPreference
import dev.minios.ocremote.testing.OfflineChatTabFixtureActivity
import dev.minios.ocremote.ui.navigation.NavGraph
import dev.minios.ocremote.ui.navigation.SessionNotificationDelivery
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real saved profiles, compact tab UI, session destinations and connection service. Loopback only. */
@RunWith(AndroidJUnit4::class)
class OfflineSessionTabRegressionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun offlineTabReceivesCatalogBeforeSseAndOnlyRestoredForegroundEntryMarksRead() {
        ActivityScenario.launch(OfflineChatTabFixtureActivity::class.java).use { scenario ->
            lateinit var host: OfflineChatTabFixtureActivity
            scenario.onActivity { host = it }
            // Home observes real saved profiles and local Termux. Fail closed before mounting it.
            check(runBlocking { host.servers.servers.first().isEmpty() }) {
                "Offline tab fixture requires disposable app data with no saved server profiles"
            }
            check(host.workspace.tabs.isEmpty()) {
                "Offline tab fixture requires disposable app data with no open workspace tabs"
            }
            check(!host.localServer.isTermuxInstalled()) {
                "Offline tab fixture requires an isolated test device without Termux installed"
            }
            check(runBlocking { host.settings.webOpeningPreference.first() } == WebOpeningPreference.ASK) {
                "Offline tab fixture requires the default Ask web-opening preference"
            }
            NativeChatLoopbackServer(host.json, offlineTabChecks = true).use { peer ->
                NativeChatLoopbackServer(host.json).use { otherPeer ->
                    exerciseTabs(scenario, host, peer, otherPeer)
                }
            }
        }
    }

    private fun exerciseTabs(
        scenario: ActivityScenario<OfflineChatTabFixtureActivity>,
        host: OfflineChatTabFixtureActivity,
        peer: NativeChatLoopbackServer,
        otherPeer: NativeChatLoopbackServer,
    ) {
        val primary = runBlocking { host.servers.addServer(peer.url, name = PRIMARY_PROFILE) }
        var otherProfileId: String? = null
        var connectRequested = false
        val settings = SettingsRepository(MemoryPreferences(), host.json, host.applicationContext)
        val markers = settings.sessionReadMarkers(primary.id)
        val inChat = hasAnyAncestor(hasTestTag("sessionChat"))
        val primaryKey = "${primary.id}:$SESSION_ID"

        fun marker() = runBlocking { markers.first()[SESSION_ID] }
        fun label(id: Int) = host.getString(id)
        fun hasChatText(text: String) = compose.onAllNodes(hasText(text) and inChat, useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()
        fun awaitChat(profile: String, other: String) = compose.waitUntil(TIMEOUT_MS) {
            hasChatText(profile) && !hasChatText(other)
        }
        fun openTabs(count: Int) =
            compose.onNodeWithContentDescription(host.getString(R.string.session_tabs_count, count)).performClick()
        fun selectTab(title: String) {
            val tab = hasText(title) and hasClickAction() and isEnabled()
            compose.waitUntil(TIMEOUT_MS) { compose.onAllNodes(tab).fetchSemanticsNodes().size == 1 }
            compose.onNode(tab).performClick()
        }
        fun awaitCatalogTitle(title: String, updatedAt: Long) = compose.waitUntil(TIMEOUT_MS) {
            host.events.sessions.value.any {
                it.serverId == primary.id && it.id == SESSION_ID && it.title == title && it.time.updated == updatedAt
            }
        }

        try {
            val other = runBlocking { host.servers.addServer(otherPeer.url, name = OTHER_PROFILE) }
            otherProfileId = other.id
            val otherKey = "${other.id}:$SESSION_ID"
            val notifications = SessionNotificationDelivery()
            val syncSettings = MutableSharedFlow<Unit>()
            val sharedAttachments = MutableSharedFlow<SharedAttachmentIntent>()
            scenario.onActivity { activity ->
                activity.workspace.open(primary.id, SESSION_ID, SAVED_TAB_TITLE)
                activity.workspace.open(other.id, SESSION_ID, OTHER_TAB_TITLE)
                activity.setContent {
                    val connected by activity.connections.connectedServerIds.collectAsState()
                    val connecting by activity.connections.connectingServerIds.collectAsState()
                    OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                        Box(Modifier.width(600.dp)) {
                            NavGraph(
                                sessionNotifications = notifications,
                                syncSettingsFlow = syncSettings,
                                sharedAttachmentsFlow = sharedAttachments,
                                settingsRepository = settings,
                                serverRepository = activity.servers,
                                connectionState = activity.connections,
                                connectionCommands = activity.commands,
                                sessionWorkspace = activity.workspace,
                                eventReducer = activity.events,
                                connectedServerIds = connected,
                                connectingServerIds = connecting,
                            )
                        }
                    }
                }
            }
            openTabs(2)
            selectTab(SAVED_TAB_TITLE)
            awaitChat(PRIMARY_PROFILE, OTHER_PROFILE)
            assertTrue("Merely selecting the saved tab must not connect", peer.requests.isEmpty())

            // The real service preloads its root catalog before requesting SSE. Hold both points so
            // the same visible ChatRoute observes no read tracking, then eligible metadata, offline.
            peer.holdNextSseOpen().use { sse ->
                peer.holdNextRootCatalog().use { catalog ->
                    connectRequested = true
                    compose.onNode(hasText(label(R.string.connect)) and hasClickAction() and inChat).performClick()
                    awaitRequest(catalog)
                    assertTrue(peer.requests.any { it.uri.path == "/api/project" })
                    assertTrue(host.events.sessions.value.none { it.serverId == primary.id })
                    assertEquals(null, marker())
                }
                awaitRequest(sse)
                awaitCatalogTitle(TITLE, 1000L)
                compose.waitUntil(TIMEOUT_MS) { hasChatText(TITLE) }
                assertEquals("Metadata arrived while SSE headers were still held", 0, peer.streamOpens.get())
                assertEquals(null, marker())

                openTabs(2)
                selectTab(OTHER_TAB_TITLE)
                awaitChat(OTHER_PROFILE, PRIMARY_PROFILE)
            }
            compose.waitUntil(TIMEOUT_MS) { primary.id in host.connections.connectedServerIds.value }
            assertEquals("SSE opened while a tab on a different profile was current", null, marker())

            // Closing the inactive tab and restoring it via the actual switcher creates a new chat entry.
            compose.waitUntil(TIMEOUT_MS) { host.workspace.tabs.any { it.key == primaryKey && it.title == TITLE } }
            scenario.onActivity { it.workspace.closeTabs(setOf(primaryKey), activeKey = otherKey) }
            peer.holdNextHistory().use { history ->
                openTabs(1)
                compose.onNodeWithContentDescription(label(R.string.tabs_recently_closed)).performClick()
                compose.onNode(hasText(TITLE) and hasClickAction() and isEnabled() and hasAnyAncestor(isDialog())).performClick()
                awaitChat(PRIMARY_PROFILE, OTHER_PROFILE)
                awaitRequest(history)
                assertEquals("Loaded metadata alone is not a read acknowledgement", null, marker())
            }
            compose.waitUntil(TIMEOUT_MS) { hasChatText(CACHED_TEXT) }
            compose.waitUntil(TIMEOUT_MS) { marker() == SessionReadMarker(1000L, 1000L) }

            openTabs(2)
            selectTab(OTHER_TAB_TITLE)
            awaitChat(OTHER_PROFILE, PRIMARY_PROFILE)
            peer.renameTabSession(INACTIVE_TITLE, 2000)
            awaitCatalogTitle(INACTIVE_TITLE, 2000)
            compose.waitForIdle()
            assertEquals("An inactive connected tab must not advance the marker", SessionReadMarker(1000L, 1000L), marker())
            openTabs(2)
            selectTab(INACTIVE_TITLE)
            awaitChat(PRIMARY_PROFILE, OTHER_PROFILE)
            compose.waitUntil(TIMEOUT_MS) { marker() == SessionReadMarker(1000L, 2000L) }

            // A connected entry also must not acknowledge newer metadata while its activity is paused.
            scenario.moveToState(Lifecycle.State.STARTED)
            peer.renameTabSession(PAUSED_TITLE, 3000)
            awaitCatalogTitle(PAUSED_TITLE, 3000)
            compose.waitForIdle()
            assertEquals(SessionReadMarker(1000L, 2000L), marker())
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(TIMEOUT_MS) { hasChatText(PAUSED_TITLE) && marker() == SessionReadMarker(1000L, 3000L) }

            compose.onNodeWithContentDescription(label(R.string.more_options)).performClick()
            compose.onNodeWithText(label(R.string.menu_open_in_web)).performScrollTo().performClick()
            val inApp = compose.onNodeWithText(label(R.string.web_opening_in_app)).assertIsDisplayed()
            peer.renameTabSession(CHOOSER_TITLE, 4000)
            awaitCatalogTitle(CHOOSER_TITLE, 4000)
            compose.waitForIdle()
            assertTrue("Showing the chooser must not load the web session or its bootstrap page",
                peer.requests.none { it.uri.path == peer.webPath || it.uri.path == WEB_BOOTSTRAP_PATH })
            inApp.performClick()
            val webUrl = peer.url + peer.webPath
            // An accepted socket request is not a committed WebView document or back-stack entry.
            compose.waitUntil(TIMEOUT_MS) {
                peer.assertHealthy()
                compose.runOnUiThread { host.window.decorView.hasLoadedWebSession(webUrl) }
            }
            assertTrue(peer.requests.any { it.method == "GET" && it.uri.path == peer.webPath })
            compose.waitUntil(TIMEOUT_MS) { !hasChatText(PRIMARY_PROFILE) }
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitChat(PRIMARY_PROFILE, OTHER_PROFILE) // One Back returns to the session, not a second web destination.

            assertEquals(1, peer.streamOpens.get())
            assertTrue(otherPeer.requests.isEmpty())
            assertTrue(peer.requests.all { it.method == "GET" })
            peer.assertHealthy()
        } finally {
            try {
                if (connectRequested) {
                    val completed = CountDownLatch(1)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    scenario.onActivity { it.commands.disconnect(primary.id, completed::countDown) }
                    assertTrue("Loopback disconnect did not finish", completed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                }
            } finally {
                scenario.onActivity {
                    it.setContent { }
                    it.workspace.closeTabs(setOfNotNull(primaryKey, otherProfileId?.let { id -> "$id:$SESSION_ID" }), null)
                    it.events.clearForServer(primary.id)
                }
                runBlocking {
                    host.servers.deleteServer(primary.id)
                    otherProfileId?.let { host.servers.deleteServer(it) }
                }
            }
        }
    }

    private fun awaitRequest(held: NativeChatLoopbackServer.HeldRequest) =
        compose.waitUntil(TIMEOUT_MS) { held.captured.count == 0L }

    private fun View.hasLoadedWebSession(url: String): Boolean = when (this) {
        is WebView -> this.url == url && title == WEB_SESSION_TITLE
        is ViewGroup -> children.any { it.hasLoadedWebSession(url) }
        else -> false
    }

    private class MemoryPreferences : DataStore<Preferences> {
        private val mutex = Mutex()
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            transform(data.value).also { data.value = it }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val PRIMARY_PROFILE = "Offline loopback A"
        const val OTHER_PROFILE = "Offline loopback B"
        const val SAVED_TAB_TITLE = "Previously opened tab A"
        const val OTHER_TAB_TITLE = "Previously opened tab B"
        const val INACTIVE_TITLE = "Catalog update on the other tab"
        const val PAUSED_TITLE = "Catalog update while backgrounded"
        const val CHOOSER_TITLE = "Catalog update with chooser showing"
    }
}

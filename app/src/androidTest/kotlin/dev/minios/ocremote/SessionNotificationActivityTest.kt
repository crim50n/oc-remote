package dev.minios.ocremote

import android.app.PendingIntent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SessionTab
import dev.minios.ocremote.data.repository.SessionWorkspaceRepository
import dev.minios.ocremote.service.OpenCodeConnectionService
import dev.minios.ocremote.ui.navigation.NavGraph
import dev.minios.ocremote.ui.navigation.SessionNotificationDelivery
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class SessionNotificationActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun coldAndWarmNotificationsResolveDifferentProfilesForTheSameSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                context.packageName, android.Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        lateinit var profiles: ServerRepository
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { profiles = it.serverRepository }
        }
        val endpoint = "https://127.0.0.1:1"
        val a = runBlocking { profiles.addServer(endpoint, password = "old-marker", name = "Notification A") }
        try {
            val b = runBlocking { profiles.addServer(endpoint, name = "Notification B") }
            try {
                fun notification(id: String) =
                    OpenCodeConnectionService.sessionNotificationIntent(context, id, "shared-session")
                fun chatShowsProfile(name: String) = compose.onAllNodes(
                    hasText(name) and hasAnyAncestor(hasTestTag("sessionChat")),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes().isNotEmpty()

                fun awaitChat(name: String, previousName: String? = null) = compose.waitUntil(20_000) {
                    chatShowsProfile(name) && (previousName == null || !chatShowsProfile(previousName))
                }
                val cold = notification(a.id)
                assertEquals(setOf(OpenCodeConnectionService.EXTRA_SERVER_ID, OpenCodeConnectionService.EXTRA_SESSION_ID),
                    cold.extras!!.keySet())
                cold.putExtra("server_password", "obsolete-marker")
                runBlocking { profiles.updateServer(a.copy(password = null), a.localConnectionRevision) }
                ActivityScenario.launch<MainActivity>(cold).use { scenario ->
                    awaitChat(a.displayName)
                    val warm = PendingIntent.getActivity(context, 702, notification(b.id), PendingIntent.FLAG_IMMUTABLE)
                    try {
                        warm.send()
                        awaitChat(b.displayName, previousName = a.displayName)
                        val renamed = b.copy(name = "Renamed notification profile")
                        runBlocking { profiles.updateServer(renamed, b.localConnectionRevision) }
                        awaitChat(renamed.displayName, previousName = b.displayName)
                        scenario.recreate()
                        awaitChat(renamed.displayName, previousName = a.displayName)
                    } finally {
                        warm.cancel()
                    }
                }
            } finally {
                runBlocking { profiles.deleteServer(b.id) }
            }
        } finally {
            runBlocking { profiles.deleteServer(a.id) }
        }
    }

    @Test fun notificationDispatchesOnceButBackAndAnOfflineTabSwitchDoNotReconnect() {
        val deliveries = SessionNotificationDelivery()
        val selectedIds = CopyOnWriteArrayList<String>()
        val commands = object : ServerConnectionCommands {
            override fun connect(serverId: String, onAdmissionFinished: (() -> Unit)?) {
                selectedIds += serverId
            }
            override fun connectRevision(serverId: String, revision: String, onAdmissionFinished: (Boolean) -> Unit) {
                selectedIds += serverId
                onAdmissionFinished(true)
            }
            override fun disconnect(serverId: String, onProcessed: (() -> Unit)?) =
                error("Navigation must never disconnect")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var profiles: ServerRepository
            lateinit var workspace: SessionWorkspaceRepository
            lateinit var tabsDescription: String
            lateinit var connectLabel: String
            scenario.onActivity {
                profiles = it.serverRepository
                workspace = it.sessionWorkspace
                connectLabel = it.getString(R.string.connect)
            }
            val endpoint = "https://127.0.0.1:1"
            val (a, b) = runBlocking {
                profiles.addServer(endpoint, name = "Command profile A") to
                    profiles.addServer(endpoint, name = "Command profile B")
            }
            val bTitle = "Offline command fixture tab"
            val bSession = "stage-two-b"
            val aSession = "stage-two-a"
            val shareEvents = MutableSharedFlow<SharedAttachmentIntent>()
            val syncEvents = MutableSharedFlow<Unit>()
            fun awaitChat(profile: String) = compose.waitUntil(20_000) {
                compose.onAllNodes(hasText(profile) and hasAnyAncestor(hasTestTag("sessionChat")),
                    useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            try {
                workspace.open(b.id, bSession, bTitle)
                scenario.onActivity { activity ->
                    activity.setContent {
                        OpenCodeTheme(darkTheme = false) {
                            Box(Modifier.width(600.dp)) {
                                NavGraph(
                                    sessionNotifications = deliveries,
                                    syncSettingsFlow = syncEvents,
                                    sharedAttachmentsFlow = shareEvents,
                                    settingsRepository = activity.settingsRepository,
                                    serverRepository = profiles,
                                    connectionState = activity.serverConnectionStateRepository,
                                    connectionCommands = commands,
                                    sessionWorkspace = workspace,
                                    eventReducer = activity.eventReducer,
                                    connectedServerIds = emptySet(),
                                    connectingServerIds = emptySet(),
                                )
                            }
                        }
                    }
                }
                deliveries.submit(SessionDeepLink(a.id, aSession, "stage-two-tap"))
                awaitChat(a.displayName)
                assertEquals(listOf(a.id), selectedIds.toList())

                val renamed = a.copy(name = "Recomposed command profile")
                runBlocking { profiles.updateServer(renamed, a.localConnectionRevision) }
                awaitChat(renamed.displayName)
                scenario.onActivity {
                    tabsDescription = it.getString(R.string.session_tabs_count, workspace.tabs.count { tab ->
                        tab is SessionTab
                    })
                    it.onBackPressedDispatcher.onBackPressed()
                }
                compose.onNodeWithContentDescription(tabsDescription).performClick()
                compose.onNode(hasText(bTitle) and hasClickAction()).performClick()
                awaitChat(b.displayName)
                assertEquals(listOf(a.id), selectedIds.toList())
                compose.onNode(hasText(connectLabel) and hasClickAction() and hasAnyAncestor(hasTestTag("sessionChat")))
                    .performClick()
                assertEquals(listOf(a.id, b.id), selectedIds.toList())
            } finally {
                workspace.closeTabs(setOf("${a.id}:$aSession", "${b.id}:$bSession"), activeKey = null)
                runBlocking {
                    profiles.deleteServer(b.id)
                    profiles.deleteServer(a.id)
                }
            }
        }
    }
}

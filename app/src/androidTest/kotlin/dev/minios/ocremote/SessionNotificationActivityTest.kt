package dev.minios.ocremote

import android.app.PendingIntent
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.service.OpenCodeConnectionService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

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
}

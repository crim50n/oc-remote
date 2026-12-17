package dev.minios.ocremote.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.BackgroundDelivery
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.navigation.ACTION_OPEN_PUSH_SESSION
import io.ktor.client.request.HttpRequestPipeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Exercises decrypted push delivery through the production handler and Android's NotificationManager. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class PushDeliveryTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Test fun turnIsPrivateAndOnlyOffersAuthenticatedReplyWhenConfirmationIsOff() = withFixture {
        val server = saveServer("A")
        val time = System.currentTimeMillis()
        alerts.handle(server, turn("Ready", time))
        val card = awaitCard("Ready")
        assertPrivate(
            card, "Ready", "Answer is ready.", "Private summary\nAnswer is ready.", R.string.notification_response_ready,
        )
        assertEquals("${server.name} · workspace", card.text(Notification.EXTRA_SUB_TEXT))
        assertOpen(card, server, TURN_SESSION)
        assertEquals("opencode_tasks_silent", card.channelId)
        val reply = card.actions.orEmpty().single()
        assertEquals(context.getString(R.string.notification_reply), reply.title.toString())
        assertEquals(Notification.Action.SEMANTIC_ACTION_REPLY, reply.semanticAction)
        assertTrue(reply.isAuthenticationRequired)
        assertFalse(reply.allowGeneratedReplies)
        assertTrue(reply.actionIntent.isBroadcast)
        assertFalse(reply.actionIntent.isImmutable)
        assertTrue(reply.remoteInputs.single().allowFreeFormInput)

        settings.setConfirmBeforeSend(true)
        alerts.handle(server, turn("Confirmation required", time + 1))
        val replacement = awaitCard("Confirmation required")
        assertTrue("Confirm-before-send must leave only the open action", replacement.actions.isNullOrEmpty())
        assertOpen(replacement, server, TURN_SESSION)
    }

    @Test fun clearSurvivesHandlerRecreationAndDoesNotAffectEqualIdsOnAnotherServer() = withFixture {
        val first = saveServer("A")
        val second = saveServer("B")
        val time = System.currentTimeMillis()
        alerts.handle(first, turn("Original", time))
        alerts.handle(second, turn("Equal ID elsewhere", time))
        val originalOpen = assertOpen(awaitCard("Original"), first, TURN_SESSION)
        val otherOpen = assertOpen(awaitCard("Equal ID elsewhere"), second, TURN_SESSION)
        assertNotEquals("Equal IDs on different servers must not share an open action", originalOpen, otherOpen)

        alerts.handle(first, clear(TURN_SESSION, time + 2))
        await("the first server's card to be cleared") { card("Original") == null }
        assertEquals(otherOpen, card("Equal ID elsewhere")?.contentIntent)

        // Force a new ledger instance to read its persisted clear before receiving an older show.
        val restarted = newHandler()
        restarted.handle(first, turn("Late delivery", time + 1))
        restarted.handle(second, turn("Newer equal ID elsewhere", time + 1))
        // Observe a later post from the same handler before asserting absence: notify enqueues asynchronously.
        assertEquals(otherOpen, awaitCard("Newer equal ID elsewhere").contentIntent)
        assertNull("A late push must not resurrect the cleared notification", card("Late delivery"))

        restarted.handle(first, turn("New turn", time + 3))
        assertEquals(originalOpen, awaitCard("New turn").contentIntent)
        assertEquals(otherOpen, card("Newer equal ID elsewhere")?.contentIntent)
    }

    @Test fun questionAndPermissionOpenTheirTopLevelSessionsWithoutInlineActions() = withFixture {
        val server = saveServer("A")
        val time = System.currentTimeMillis()
        val question = "Private question context\nContinue?"
        val permission = "Needs permission: edit"
        val resource = "/private/fixture/secret.txt"
        alerts.handle(server, show("form", "frm_fixture", QUESTION_ROOT, "Question", question, time) {
            put("formID", "frm_fixture")
            put("replySessionID", "ses_question_child")
            put("kind", "question")
            put("fieldCount", 1)
            put("inlineReply", true)
            putJsonArray("fields") {
                add(buildJsonObject {
                    put("key", "q0")
                    put("type", "string")
                    put("title", "Private choice")
                    put("description", question)
                    put("custom", true)
                    putJsonArray("options") { add(buildJsonObject { put("label", "Yes") }) }
                })
            }
        })
        alerts.handle(server, show("permission", "per_fixture", PERMISSION_ROOT, "Permission", permission, time + 1) {
            put("requestID", "per_fixture")
            put("replySessionID", "ses_permission_child")
            put("action", "edit")
            putJsonArray("resources") { add(resource) }
            putJsonArray("decisions") {
                add("once")
                add("reject")
            }
        })

        val questionCard = awaitCard("Question")
        assertPrivate(questionCard, "Question", "Continue?", question, R.string.notification_question)
        assertTrue(questionCard.actions.isNullOrEmpty())
        val questionOpen = assertOpen(questionCard, server, QUESTION_ROOT)

        val permissionCard = awaitCard("Permission")
        assertPrivate(
            permissionCard, "Permission", permission, "$permission\n$resource", R.string.notification_permission_required,
        )
        assertTrue(permissionCard.actions.isNullOrEmpty())
        val permissionOpen = assertOpen(permissionCard, server, PERMISSION_ROOT)
        assertNotEquals(questionOpen, permissionOpen)
    }

    @Test fun replacementProfileCannotReuseThePreviousOpenToken() = withFixture {
        val original = saveServer("Original revision")
        val time = System.currentTimeMillis()
        alerts.handle(original, turn("Original revision", time))
        val oldOpen = assertOpen(awaitCard("Original revision"), original, TURN_SESSION)

        val replacement = replaceServer(original)
        assertEquals(original.id, replacement.id)
        assertNotEquals(original.localConnectionRevision, replacement.localConnectionRevision)
        alerts.handle(replacement, turn("New revision", time + 1))
        val newOpen = assertOpen(awaitCard("New revision"), replacement, TURN_SESSION)
        assertNotEquals(oldOpen, newOpen)
    }

    @Test fun retiringOneServerClearsItsSessionAndSessionlessCardsOnly() = withFixture {
        val first = saveServer("Retired")
        val second = saveServer("Kept")
        val time = System.currentTimeMillis()
        alerts.handle(first, turn("Retired turn", time))
        alerts.handle(first, show("plugin", "fixture-plugin", null, "Retired plugin", "Private alert", time) {})
        alerts.handle(second, turn("Kept turn", time))
        assertOpen(awaitCard("Retired turn"), first, TURN_SESSION)
        assertOpen(awaitCard("Retired plugin"), first, null)
        val otherOpen = assertOpen(awaitCard("Kept turn"), second, TURN_SESSION)

        SessionNotificationCoordinator.clearServerPushCards(context, first.id)

        await("both of the retired server's cards to be cleared") {
            card("Retired turn") == null && card("Retired plugin") == null
        }
        assertNull(openToken(first, TURN_SESSION))
        assertNull(openToken(first, null))
        assertEquals(otherOpen, card("Kept turn")?.contentIntent)
    }

    @Test fun sseClaimPreventsDelayedPushButADistinctTurnCanStillPost() = withFixture {
        val server = saveServer("Shared turn")
        val time = System.currentTimeMillis()
        val key = SharedAlertKey(pushAlertKey(server.id, checkNotNull(server.localConnectionRevision), TURN_SESSION))
        var ssePosts = 0
        ledger.show(key, time, time) { ssePosts++ }
        alerts.handle(server, turn("Duplicate FCM", time))
        val barrier = saveServer("Publication barrier")
        alerts.handle(barrier, turn("Other server delivery", time))
        awaitCard("Other server delivery")
        assertEquals(1, ssePosts)
        assertNull(card("Duplicate FCM"))
        alerts.handle(server, turn("A new completion", time + 1))
        awaitCard("A new completion")
    }

    @Test fun fcmCanWinBeforeSseSettlesAndClearBlocksASuspendedSseReplay() = withFixture {
        val server = saveServer("Shared turn")
        val time = System.currentTimeMillis()
        val key = SharedAlertKey(pushAlertKey(server.id, checkNotNull(server.localConnectionRevision), TURN_SESSION))
        alerts.handle(server, turn("FCM wins", time))
        awaitCard("FCM wins")
        var ssePosts = 0
        ledger.show(key, time, time) { ssePosts++ }
        alerts.handle(server, clear(TURN_SESSION, time + 1))
        await("shared card cancellation") { card("FCM wins") == null }
        ledger.show(key, time, time + 1) { ssePosts++ }
        assertEquals(0, ssePosts)
    }

    @Test fun activeChatSuppressionIsNotReplayedAfterLeavingTheChat() = withFixture {
        val server = saveServer("Visible chat")
        val time = System.currentTimeMillis()
        val key = SharedAlertKey(pushAlertKey(server.id, checkNotNull(server.localConnectionRevision), TURN_SESSION))
        SessionNotificationCoordinator.activate(context, server.id, TURN_SESSION)
        try {
            alerts.handle(server, turn("Suppressed while active", time))
        } finally {
            SessionNotificationCoordinator.deactivate(server.id, TURN_SESSION)
        }
        var ssePosts = 0
        ledger.show(key, time, time) { ssePosts++ }
        val barrier = saveServer("Publication barrier")
        alerts.handle(barrier, turn("Other server delivery", time))
        awaitCard("Other server delivery")
        assertNull(card("Suppressed while active"))
        assertEquals(0, ssePosts)
    }

    private fun withFixture(block: suspend Fixture.() -> Unit) = runBlocking {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        assertTrue("The API 34 fixture requires notifications enabled", manager.areNotificationsEnabled())
        val fixture = Fixture(Files.createTempDirectory(context.cacheDir.toPath(), "push-delivery-").toFile())
        try {
            fixture.settings.setNotificationsEnabled(true)
            fixture.settings.setBackgroundDelivery(BackgroundDelivery.PUSH)
            fixture.settings.setSilentNotifications(true)
            fixture.settings.setConfirmBeforeSend(false)
            fixture.block()
            assertEquals("Push display must not contact the server", 0, fixture.requestAttempts.get())
        } finally {
            fixture.close()
        }
    }

    private inner class Fixture(private val directory: File) {
        private val storage = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = directory
        }
        private val owner = Job()
        private val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            File(directory, "fixture.preferences_pb")
        }
        private val json = NetworkModule.provideJson()
        val requestAttempts = AtomicInteger()
        private val client = NetworkModule.provideHttpClient(json).also {
            it.requestPipeline.intercept(HttpRequestPipeline.Before) {
                requestAttempts.incrementAndGet()
                throw IOException("Push delivery fixture is offline")
            }
        }
        val settings = SettingsRepository(store, json, storage)
        private val servers = ServerRepository(store, OpenCodeApi(client, json, settings, MessageImageCache(storage)), json)
        private val serverIds = mutableSetOf<String>()
        private val pendingIntents = mutableSetOf<PendingIntent>()
        private val titlePrefix = "Push fixture ${UUID.randomUUID()}: "
        val ledger = PushAlertsLedgerStore(storage, json)
        private val sharedCards = SharedAlertCards(storage, PermissionNotificationStore(storage, json))
        val alerts = PushAlerts(storage, servers, settings, ledger, sharedCards)

        fun newHandler() = PushAlerts(storage, servers, settings, PushAlertsLedgerStore(storage, json), sharedCards)

        suspend fun saveServer(label: String): ServerConfig =
            servers.addServer("https://127.0.0.1:1", name = "Fixture server $label").also { serverIds += it.id }

        suspend fun replaceServer(server: ServerConfig): ServerConfig =
            servers.updateServer(server.copy(password = "replacement"), server.localConnectionRevision)

        fun turn(name: String, time: Long) = show("turn", TURN_SESSION, TURN_SESSION, name, "Finished", time) {
            put("outcome", "succeeded")
            put("idleMessageID", "msg_idle_fixture")
            put("text", "### Private summary\n**Answer is ready.**")
        }

        fun show(
            type: String, id: String, sessionId: String?, name: String, body: String, time: Long,
            data: JsonObjectBuilder.() -> Unit,
        ): JsonObject = buildJsonObject {
            put("v", 1)
            put("type", type)
            put("id", id)
            sessionId?.let { put("sessionID", it) }
            put("directory", PROJECT_DIRECTORY)
            put("time", time)
            put("title", "$titlePrefix$name")
            put("body", body)
            if (type != "turn") put("attention", true)
            putJsonObject("data", data)
        }

        fun card(name: String): Notification? = manager.activeNotifications
            .filter { it.notification.text(Notification.EXTRA_TITLE) == "$titlePrefix$name" }
            .let { if (it.isEmpty()) null else it.single().notification }

        suspend fun awaitCard(name: String): Notification {
            await("the '$name' card") { card(name) != null }
            return checkNotNull(card(name)).also(::rememberIntents)
        }

        private fun rememberIntents(card: Notification) {
            card.contentIntent?.let(pendingIntents::add)
            card.actions.orEmpty().mapNotNullTo(pendingIntents) { it.actionIntent }
        }

        fun assertPrivate(card: Notification, name: String, text: String, expanded: String, publicTextRes: Int) {
            assertEquals(Notification.VISIBILITY_PRIVATE, card.visibility)
            assertTrue(card.flags and Notification.FLAG_AUTO_CANCEL != 0)
            assertFalse(card.allowSystemGeneratedContextualActions)
            assertEquals("$titlePrefix$name", card.text(Notification.EXTRA_TITLE))
            assertEquals(text, card.text(Notification.EXTRA_TEXT))
            assertEquals(expanded, card.text(Notification.EXTRA_BIG_TEXT))
            val redacted = checkNotNull(card.publicVersion)
            assertEquals(context.getString(R.string.app_name), redacted.text(Notification.EXTRA_TITLE))
            assertEquals(context.getString(publicTextRes), redacted.text(Notification.EXTRA_TEXT))
            assertNull(redacted.text(Notification.EXTRA_BIG_TEXT))
            assertNull(redacted.text(Notification.EXTRA_SUB_TEXT))
            assertNull(redacted.contentIntent)
            assertTrue(redacted.actions.isNullOrEmpty())
        }

        fun assertOpen(card: Notification, server: ServerConfig, sessionId: String?): PendingIntent {
            val actual = checkNotNull(card.contentIntent)
            assertTrue(actual.isActivity && actual.isImmutable)
            assertEquals("The card should open ${server.id}/$sessionId", openToken(server, sessionId), actual)
            return actual
        }

        fun openToken(server: ServerConfig, sessionId: String?): PendingIntent? {
            // Look up the already-created OS token for the exact route; do not launch the app or a server connection.
            val route = Intent(context, MainActivity::class.java).apply {
                action = ACTION_OPEN_PUSH_SESSION
                data = Uri.Builder().scheme("ocremote-notification").authority("push-session")
                    .appendPath(server.id)
                    .apply { if (sessionId != null) appendPath(sessionId) }
                    .appendPath(requireNotNull(server.localConnectionRevision))
                    .build()
            }
            return PendingIntent.getActivity(
                context, 0, route,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            )
        }

        suspend fun close() {
            val groups = serverIds.mapTo(mutableSetOf()) { turnGroup(it, PROJECT_DIRECTORY) }
            manager.activeNotifications.filter {
                it.notification.group in groups || it.notification.pushAlertMarker()?.serverId in serverIds ||
                    it.notification.text(Notification.EXTRA_TITLE)?.startsWith(titlePrefix) == true
            }.forEach {
                rememberIntents(it.notification)
                manager.cancel(it.tag, it.id)
            }
            pendingIntents.forEach(PendingIntent::cancel)
            client.close()
            owner.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    private suspend fun await(stage: String, ready: () -> Boolean) {
        val reached = withTimeoutOrNull(5_000) {
            while (!ready()) delay(25)
            true
        }
        assertTrue("Timed out waiting for $stage", reached == true)
    }

    private fun clear(id: String, time: Long): JsonObject = buildJsonObject {
        put("v", 1)
        put("type", "clear")
        put("time", time)
        putJsonArray("ids") { add(id) }
    }

    private fun Notification.text(key: String) = extras.getCharSequence(key)?.toString()

    private companion object {
        const val TURN_SESSION = "ses_turn_fixture"
        const val QUESTION_ROOT = "ses_question_root"
        const val PERMISSION_ROOT = "ses_permission_root"
        const val PROJECT_DIRECTORY = "/private/fixture/workspace"
    }
}

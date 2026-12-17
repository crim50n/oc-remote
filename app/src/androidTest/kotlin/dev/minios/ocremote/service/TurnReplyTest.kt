package dev.minios.ocremote.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Delivers SystemUI's RemoteInput shape through a posted notification's real broadcast PendingIntent. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class TurnReplyTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Test fun repliesToTheSavedSessionAndRemovesItsTurn() = withFixture { fixture, peer ->
        val card = fixture.post("Response ready", sharedMarker = true)
        val action = replyAction(card)
        assertTrue(card.contentIntent.isActivity && card.contentIntent.isImmutable)
        assertTrue(action.actionIntent.isBroadcast)
        assertFalse(action.actionIntent.isImmutable)
        assertTrue(action.remoteInputs.single().allowFreeFormInput)
        assertTrue(card.publicVersion.actions.isNullOrEmpty())

        val message = "Thanks — next step?\nPlease continue."
        awaitDelivery(checkNotNull(send(action, message)))
        peer.assertHealthy()
        assertEquals(
            listOf("GET /api/info", "GET $SESSION_PATH", "POST $SESSION_PATH/prompt"),
            peer.routes.toList(),
        )
        assertEquals(listOf(message), peer.prompts.toList())
        await("the replied-to notification to be removed") { fixture.current() == null }
    }

    @Test fun anInFlightReplyAndItsRetiredActionCannotClearAReplacement() = withFixture { fixture, peer ->
        val original = replyAction(fixture.post("First response"))
        peer.holdPromptResponse()
        val firstDelivery = checkNotNull(send(original, "First follow-up"))
        val entered = peer.promptEntered.await(8, TimeUnit.SECONDS)
        peer.assertHealthy()
        assertTrue("The original prompt never reached the loopback server: ${peer.routes}", entered)
        val replacement = replyAction(fixture.post(REPLACEMENT_TITLE))
        assertNotEquals("The two cards must not share a reply capability", original.actionIntent, replacement.actionIntent)
        assertEquals("The test must replace the card before the first broadcast finishes", 1L, firstDelivery.count)

        peer.releasePromptResponse()
        awaitDelivery(firstDelivery)
        assertEquals(replacement.actionIntent, fixture.current()?.let(::replyAction)?.actionIntent)

        // A retired capability may have been canceled by Android or be ignored by the receiver.
        send(original, "Stale action must not send")?.let(::awaitDelivery)
        peer.assertHealthy()
        assertEquals(listOf("First follow-up"), peer.prompts.toList())
        assertEquals(replacement.actionIntent, fixture.current()?.let(::replyAction)?.actionIntent)

        awaitDelivery(checkNotNull(send(replacement, "Replacement follow-up")))
        await("the replacement to be removed after its own successful reply") { fixture.current() == null }
        assertEquals(listOf("First follow-up", "Replacement follow-up"), peer.prompts.toList())
    }

    private fun withFixture(block: (Fixture, LoopbackServer) -> Unit) {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Turn reply test", NotificationManager.IMPORTANCE_LOW))
        LoopbackServer().use { peer ->
            lateinit var repository: ServerRepository
            var saved: ServerConfig? = null
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    lateinit var connections: ServerConnectionStateRepository
                    scenario.onActivity {
                        repository = it.serverRepository
                        connections = it.serverConnectionStateRepository
                    }
                    val profile = runBlocking {
                        repository.addServer(peer.url, username = USERNAME, password = PASSWORD, name = "Turn reply fixture")
                    }
                    saved = profile
                    // Closing MainActivity unbinds the service that observes saved profiles. Wait for
                    // it to accept the fixture, then deliver RemoteInput with no activity open.
                    await("the connection service to observe the saved fixture") {
                        connections.matchesSavedProfileRevision(profile)
                    }
                }
                Fixture(checkNotNull(saved)).use { fixture ->
                    block(fixture, peer)
                    peer.assertHealthy()
                }
            } finally {
                peer.releasePromptResponse()
                saved?.let { profile -> runBlocking { repository.deleteServer(profile.id) } }
            }
        }
    }

    private inner class Fixture(profile: ServerConfig) : Closeable {
        private val serverId = profile.id
        private val group = turnGroup(serverId, DIRECTORY)
        private val connection = ServerConnection.from(profile.url, profile.username, profile.password)
        private val open = PendingIntent.getActivity(
            context, 0,
            OpenCodeConnectionService.sessionNotificationIntent(context, serverId, SESSION_ID),
            PendingIntent.FLAG_IMMUTABLE,
        )
        private val replyIntents = mutableListOf<PendingIntent>()

        fun current(): Notification? = manager.activeNotifications.filter { it.notification.group == group }
            .map { it.notification }
            .filter { it.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
            .let { if (it.isEmpty()) null else it.single() }

        fun post(title: String, sharedMarker: Boolean = false): Notification {
            val card = buildTurnNotification(
                context = context,
                channelId = CHANNEL,
                title = title,
                source = "Turn reply fixture · project",
                text = "Response from the loopback fixture",
                expanded = "Response from the loopback fixture",
                failed = false,
                silent = true,
                group = group,
                open = open,
                reply = turnReplyTarget(serverId, SESSION_ID, DIRECTORY, null, connection, ServerProtocol.V2),
            )
            if (sharedMarker) {
                PushAlertMarker(pushAlertKey(serverId, "fixture", SESSION_ID), System.currentTimeMillis(), serverId, SESSION_ID)
                    .attach(card)
            }
            replyIntents += replyAction(card).actionIntent
            postTurnNotification(manager, serverId, SESSION_ID, group, card) {
                Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_oc_remote_notification)
                    .setGroup(group)
                    .setGroupSummary(true)
                    .build()
            }
            await("the posted '$title' card") { current()?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title }
            return checkNotNull(current())
        }

        override fun close() {
            manager.activeNotifications.filter { it.notification.group == group }.forEach { manager.cancel(it.tag, it.id) }
            replyIntents.forEach(PendingIntent::cancel)
            open.cancel()
        }
    }

    private fun replyAction(card: Notification): Notification.Action = card.actions.orEmpty()
        .single { !it.remoteInputs.isNullOrEmpty() }

    private fun send(action: Notification.Action, message: String): CountDownLatch? {
        val input = Intent()
        val remote = action.remoteInputs.single()
        RemoteInput.addResultsToIntent(arrayOf(remote), input, Bundle().apply {
            putCharSequence(remote.resultKey, message)
        })
        RemoteInput.setResultsSource(input, RemoteInput.SOURCE_FREE_FORM_INPUT)
        val finished = CountDownLatch(1)
        return try {
            // A broadcast PendingIntent's completion runs after the receiver finishes, including goAsync work.
            action.actionIntent.send(context, 0, input, { _, _, _, _, _ -> finished.countDown() }, Handler(Looper.getMainLooper()))
            finished
        } catch (_: PendingIntent.CanceledException) {
            null
        }
    }

    private fun awaitDelivery(finished: CountDownLatch) {
        assertTrue("The notification reply broadcast did not finish", finished.await(10, TimeUnit.SECONDS))
    }

    private fun await(stage: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (!ready()) {
            assertTrue("Timed out waiting for $stage", SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(25)
        }
    }

    private class LoopbackServer : Closeable {
        private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        private val failure = AtomicReference<Throwable?>()
        private val expectedAuth = ServerConnection.from(url, USERNAME, PASSWORD).authHeader
        val url: String get() = "http://127.0.0.1:${listener.localPort}"
        val routes = CopyOnWriteArrayList<String>()
        val prompts = CopyOnWriteArrayList<String>()
        val promptEntered = CountDownLatch(1)
        private val promptResponse = CountDownLatch(1)
        @Volatile private var holdResponse = false
        private val worker = thread(name = "turn-reply-loopback", isDaemon = true) {
            while (!listener.isClosed) {
                try {
                    listener.accept().use(::serve)
                } catch (error: Exception) {
                    if (!listener.isClosed) failure.compareAndSet(null, error)
                }
            }
        }

        fun holdPromptResponse() { holdResponse = true }
        fun releasePromptResponse() = promptResponse.countDown()
        fun assertHealthy() { failure.get()?.let { throw AssertionError("Turn reply loopback failed", it) } }

        private fun serve(socket: Socket) {
            socket.soTimeout = 5_000
            val input = BufferedInputStream(socket.getInputStream())
            val start = input.line() ?: return
            val (method, path, version) = start.split(' ')
            check(version == "HTTP/1.1")
            val headers = buildMap {
                while (true) {
                    val line = checkNotNull(input.line())
                    if (line.isEmpty()) break
                    put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
                }
            }
            routes += "$method $path"
            check(headers["authorization"] == expectedAuth) { "Missing synthetic profile authorization" }
            val response = when ("$method $path") {
                "GET /api/info" -> """{"version":"2.2.5"}"""
                "GET $SESSION_PATH" ->
                    """{"data":{"id":"$SESSION_ID","location":{"directory":"$DIRECTORY"},"time":{"created":1000,"updated":1000}}}"""
                "POST $SESSION_PATH/prompt" -> {
                    val length = headers.getValue("content-length").toInt()
                    check(length in 1..8192)
                    val body = ByteArray(length) { input.read().also { check(it >= 0) }.toByte() }
                    val payload = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
                    check(payload.getValue("id").jsonPrimitive.content.isNotBlank())
                    prompts += payload.getValue("text").jsonPrimitive.content
                    promptEntered.countDown()
                    if (holdResponse) check(promptResponse.await(5, TimeUnit.SECONDS)) { "Prompt response not released" }
                    "{}"
                }
                else -> error("Unexpected reply request: $method $path")
            }.toByteArray(Charsets.UTF_8)
            socket.getOutputStream().apply {
                write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n" +
                    "Content-Length: ${response.size}\r\n\r\n").toByteArray(Charsets.US_ASCII))
                write(response)
                flush()
            }
        }

        private fun BufferedInputStream.line(): String? {
            val line = ByteArrayOutputStream()
            while (line.size() <= 8192) {
                val next = read()
                if (next == -1) return null
                if (next == '\n'.code) return line.toString("US-ASCII").removeSuffix("\r")
                line.write(next)
            }
            error("Overlong fixture request line")
        }

        override fun close() {
            releasePromptResponse()
            listener.close()
            worker.join(6_000)
        }
    }

    private companion object {
        const val CHANNEL = "turn_reply_instrumentation"
        const val SESSION_ID = "ses_reply123"
        const val SESSION_PATH = "/api/session/$SESSION_ID"
        const val DIRECTORY = "/project"
        const val REPLACEMENT_TITLE = "Newer response"
        const val USERNAME = "notification-fixture"
        const val PASSWORD = "synthetic-only"
    }
}

package dev.minios.ocremote.service

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.DraftRepository
import dev.minios.ocremote.data.repository.PendingPromptRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.SessionWorkspaceRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.PendingInteraction
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.ui.screens.chat.ChatViewModel
import dev.minios.ocremote.ui.screens.chat.ServerTerminalRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real ChatViewModel and notification action against an inert, delayed in-process HTTP engine. */
@RunWith(AndroidJUnit4::class)
class PermissionEntryPointRaceTest {
    @Test fun notificationPostRejectsAConflictingChatReplyOnBothProtocols() = runBlocking {
        for (protocol in listOf("V1", "V2")) {
            val fixture = Fixture(protocol)
            try {
                withTimeout(10_000) {
                    fixture.start()
                    val notification = async { fixture.notification.answer(fixture.record.token, PermissionNotificationDecision.ALWAYS) }
                    fixture.engine.postEntered.await()
                    assertFalse(fixture.chatReply("reject").await())
                    assertEquals(1, fixture.engine.posts.get())
                    fixture.engine.releasePost.complete(Unit)
                    assertEquals(PermissionActionResult.ANSWERED, notification.await())
                    assertFalse(fixture.isPending())
                    assertEquals("always", fixture.engine.firstDecision.await())
                }
            } finally { fixture.close() }
        }
    }

    @Test fun chatPostRejectsAConflictingNotificationThenDismissesItsResolvedIdentity() = runBlocking {
        for (protocol in listOf("V1", "V2")) {
            val fixture = Fixture(protocol)
            try {
                withTimeout(10_000) {
                    fixture.start()
                    val chat = fixture.chatReply("once")
                    fixture.engine.postEntered.await()
                    assertEquals(PermissionActionResult.DUPLICATE,
                        fixture.notification.answer(fixture.record.token, PermissionNotificationDecision.REJECT))
                    assertEquals(1, fixture.engine.posts.get())
                    fixture.engine.releasePost.complete(Unit)
                    assertTrue(chat.await())
                    assertEquals(PermissionActionResult.STALE,
                        fixture.notification.answer(fixture.record.token, PermissionNotificationDecision.ALWAYS))
                    assertEquals(1, fixture.engine.posts.get())
                    assertEquals("once", fixture.engine.firstDecision.await())
                }
            } finally { fixture.close() }
        }
    }

    private class Fixture(val protocol: String) {
        private val context = IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
        private val json = Json { ignoreUnknownKeys = true }
        private val serverId = UUID.randomUUID().toString()
        private val server = ServerConfig(serverId, "https://permission-fixture-$serverId.invalid",
            username = "fixture", password = "synthetic-only")
        private val conn = ServerConnection.from(server.url, server.username, server.password)
        val engine = Engine(protocol, conn, json)
        private val client = HttpClient(engine) { install(ContentNegotiation) { json(json) } }
        private val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        private val settings = SettingsRepository(preferences, json, context)
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val connections = ServerConnectionStateRepository()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val events = ServerEventStore(scope)
        private val reducer = events.forServer(server.id)
        private val models = ViewModelStore()
        private lateinit var chat: ChatViewModel
        private val token = UUID.randomUUID().toString()
        val record = PermissionNotificationRecord(token, server.id, CHILD_SESSION, REQUEST_ID,
            "/project", "workspace-fixture", protocol, permissionConnectionDigest(token, conn), "fixture-request",
            "fixture-process", 1, System.currentTimeMillis(), listOf("git *"))
        private val store = object : PermissionActionStore {
            private var retained = true
            @Synchronized override fun get(token: String) = record.takeIf { retained && it.token == token }
            @Synchronized override fun remove(token: String) { if (record.token == token) retained = false }
        }
        private val replies = PermissionNotificationApi(client, json)
        val notification = PermissionNotificationAction(store, { conn }, { true }, { isPending() },
            { request, decision -> replies.reply(conn, request, decision) },
            { reducer.removePermission(CHILD_SESSION, REQUEST_ID) })

        suspend fun start() = withContext(Dispatchers.Main.immediate) {
            connections.updateConfigurations(listOf(server))
            connections.updateConnectedServerIds(setOf(server.id))
            events.setSessions(server.id, listOf(
                Session("parent", directory = "/project", time = Session.Time(1, 1)),
                Session(CHILD_SESSION, directory = "/project", workspaceId = "workspace-fixture", parentId = "parent", time = Session.Time(1, 1)),
            ))
            events.processEvent(SseEvent.PermissionAsked(REQUEST_ID, CHILD_SESSION, "bash"), server.id)
            chat = ChatViewModel(context, SavedStateHandle(mapOf(
                "serverId" to server.id, "serverUrl" to server.url, "username" to server.username,
                "password" to server.password, "sessionId" to "parent",
            )), events, api, DraftRepository(context), settings, PendingPromptRepository(context, json), connections,
                SessionWorkspaceRepository(context, json), json,
                dev.minios.ocremote.files.fixtureFileTransfers(context, api, connections, scope))
            // Keep the screen inactive: only the targeted child permission action can issue HTTP.
            models.put("permission-race", chat)
        }

        suspend fun chatReply(decision: String): CompletableDeferred<Boolean> = withContext(Dispatchers.Main.immediate) {
            CompletableDeferred<Boolean>().also { result ->
                chat.replyToPermission(CHILD_SESSION, REQUEST_ID, decision) { result.complete(it) }
            }
        }

        fun isPending() = reducer.pendingInteractions.value.any {
            it is PendingInteraction.Permission && it.id == REQUEST_ID && it.sessionId == CHILD_SESSION
        }

        suspend fun close() = withContext(NonCancellable) {
            withTimeout(10_000) {
                engine.releasePost.complete(Unit)
                withContext(Dispatchers.Main.immediate) {
                    models.clear()
                    ServerTerminalRegistry.clearForServer(server.id)
                }
                scope.cancel()
                scope.coroutineContext[Job]?.join()
                client.close()
                client.coroutineContext[Job]?.join()
                context.close()
            }
        }
    }

    @OptIn(io.ktor.util.InternalAPI::class)
    private class Engine(private val protocol: String, private val conn: ServerConnection, private val json: Json) : HttpClientEngineBase("permission-race") {
        override val config = HttpClientEngineConfig()
        val posts = AtomicInteger()
        val postEntered = CompletableDeferred<Unit>()
        val releasePost = CompletableDeferred<Unit>()
        val firstDecision = CompletableDeferred<String>()

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            assertEquals(java.net.URI(conn.baseUrl).host, data.url.host)
            assertEquals(conn.authHeader, data.headers[HttpHeaders.Authorization])
            val path = data.url.encodedPath
            var status = HttpStatusCode.OK
            val body = when {
                path == "/api/info" && protocol == "V2" -> """{"version":"2.2.5"}"""
                path == "/api/info" -> { status = HttpStatusCode.NotFound; "{}" }
                path == "/global/health" -> """{"healthy":true,"version":"1.19.5"}"""
                data.method == HttpMethod.Get && path == "/api/permission/request" ->
                    """{"data":[{"id":"$REQUEST_ID","sessionID":"$CHILD_SESSION","action":"bash","resources":[],"save":[]}]}"""
                data.method == HttpMethod.Post && path in listOf("/permission/$REQUEST_ID/reply", "/api/session/$CHILD_SESSION/permission/$REQUEST_ID/reply") -> {
                    assertEquals(if (protocol == "V1") "/permission/$REQUEST_ID/reply" else "/api/session/$CHILD_SESSION/permission/$REQUEST_ID/reply", path)
                    if (protocol == "V1") {
                        assertEquals("/project", data.headers["x-opencode-directory"])
                        assertEquals("/project", data.url.parameters["directory"])
                        assertEquals("workspace-fixture", data.url.parameters["workspace"])
                    }
                    val count = posts.incrementAndGet()
                    val payload = json.parseToJsonElement(String((data.body as OutgoingContent.ByteArrayContent).bytes(), Charsets.UTF_8)).jsonObject
                    val decision = payload[if (protocol == "V1") "reply" else "decision"]!!.jsonPrimitive.content
                    firstDecision.complete(decision)
                    postEntered.complete(Unit)
                    // A broken gate must fail promptly, not hang waiting on a second delayed POST.
                    if (count == 1) releasePost.await()
                    "true"
                }
                else -> error("Unexpected fixture request: ${data.method} $path")
            }
            return HttpResponseData(status, GMTDate(), headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                HttpProtocolVersion.HTTP_1_1, ByteReadChannel(body), callContext())
        }
    }

    private class IsolatedContext(base: Context) : ContextWrapper(base) {
        private val name = "permission-race-${UUID.randomUUID()}"
        private val root = File(base.cacheDir, name).apply { check(mkdirs()) }
        private val preferences = mutableSetOf<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(root, "no-backup").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolated = "${this.name}-$name"
            preferences += isolated
            return super.getSharedPreferences(isolated, mode)
        }
        fun close() {
            preferences.forEach {
                check(baseContext.getSharedPreferences(it, MODE_PRIVATE).edit().clear().commit())
                baseContext.deleteSharedPreferences(it)
            }
            root.deleteRecursively()
        }
    }

    private companion object {
        const val CHILD_SESSION = "permission-child"
        const val REQUEST_ID = "permission-request"
    }
}

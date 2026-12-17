package dev.minios.ocremote.ui.screens.server

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.InternalAPI
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Real API serialization and controller coroutines, with no DNS, sockets, or provider access. */
internal class ProviderAuthHttpFixture(context: Context, private val mode: Mode) : Closeable {
    enum class Mode(val type: String, val label: String, val hasForm: Boolean = false) {
        DEVICE("oauth", "Вход с кодом устройства"),
        BROWSER("oauth", "Вход через браузер"),
        MANUAL("oauth", "Вход с кодом авторизации"),
        COMMAND("command", "Вход через команду"),
        KEY("key", "key"),
        FORM("external", "Параметры организации", hasForm = true),
        KEY_FORM("key", "key", hasForm = true),
    }

    enum class Status { PENDING, COMPLETE, UNAVAILABLE }

    data class Write(val path: String, val body: JsonObject)

    private val json = NetworkModule.provideJson()
    private val writes = CopyOnWriteArrayList<Write>()
    val unexpectedRequests = CopyOnWriteArrayList<String>()
    val statusReads = AtomicInteger()
    val completions = AtomicInteger()
    @Volatile var status = Status.PENDING

    private val connectPath = "$INTEGRATION_PATH/connect/${mode.type}"
    private val statusPath = "$connectPath/$ATTEMPT_ID"
    val writesSnapshot: List<Write> get() = writes.toList()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings = SettingsRepository(object : DataStore<Preferences> {
        private val mutex = Mutex()
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(data.value).also { data.value = it } }
    }, json, context)

    private val engine = object : HttpClientEngineBase("provider-auth-ui") {
        override val config = HttpClientEngineConfig()
        override val dispatcher = Dispatchers.IO

        @OptIn(InternalAPI::class)
        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val path = data.url.encodedPath
            if (data.method == HttpMethod.Post) {
                val body = (data.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                writes += Write(path, json.parseToJsonElement(body).jsonObject)
            }
            val (code, body) = when {
                data.method == HttpMethod.Get && path == "/api/info" ->
                    HttpStatusCode.OK to """{"version":"2.2.5"}"""
                data.method == HttpMethod.Get && path == "/api/provider/$PROVIDER_ID" ->
                    HttpStatusCode.OK to """{"data":{"id":"$PROVIDER_ID","integrationID":"$INTEGRATION_ID"}}"""
                data.method == HttpMethod.Get && path == INTEGRATION_PATH -> HttpStatusCode.OK to methods()
                data.method == HttpMethod.Post && path == connectPath -> begin()
                data.method == HttpMethod.Get && path == statusPath &&
                    mode.type in setOf("oauth", "command") -> {
                    val reply = status
                    statusReads.incrementAndGet()
                    when (reply) {
                        Status.PENDING -> HttpStatusCode.OK to """{"data":{"status":"pending"}}"""
                        Status.COMPLETE -> HttpStatusCode.OK to """{"data":{"status":"complete"}}"""
                        Status.UNAVAILABLE -> HttpStatusCode.ServiceUnavailable to "{}"
                    }
                }
                data.method == HttpMethod.Post && mode == Mode.MANUAL && path == "$statusPath/complete" ->
                    HttpStatusCode.NoContent to ""
                else -> {
                    unexpectedRequests += "${data.method.value} $path"
                    HttpStatusCode.NotFound to "{}"
                }
            }
            return HttpResponseData(
                code, GMTDate(), headersOf(HttpHeaders.ContentType, "application/json"),
                HttpProtocolVersion.HTTP_1_1, ByteReadChannel(body), callContext(),
            )
        }
    }
    private val client = HttpClient(engine) { install(ContentNegotiation) { json(json) } }
    val controller = McpOAuthController(
        scope, OpenCodeApi(client, json, settings, MessageImageCache(context)),
        ServerConnection("https://${UUID.randomUUID()}.invalid", null),
        connected = { true },
        // Same contract as ServerSettings: notification only. Never hide the dialog here.
        onCompleted = { completions.incrementAndGet() },
    )

    fun open() {
        if (mode == Mode.FORM) controller.openIntegration(PROVIDER_NAME, INTEGRATION_ID, null)
        else controller.open(PROVIDER_NAME, null, PROVIDER_ID)
    }

    override fun close() {
        scope.cancel()
        client.close()
        engine.close()
    }

    private fun methods(): String {
        val form = if (!mode.hasForm) "" else """
            ,"form":[
                {"key":"company","title":"Вход от организации","type":"boolean","required":true},
                {"key":"organization","title":"Организация","type":"string","required":true,
                 "when":[{"key":"company","op":"eq","value":true}]}
            ]
        """.trimIndent()
        return """{"data":{"id":"$INTEGRATION_ID","methods":[
            {"id":"$METHOD_ID","type":"${mode.type}","label":"${mode.label}"$form},
            {"id":"env","type":"env","label":"$ENV_LABEL"}
        ]}}"""
    }

    private fun begin(): Pair<HttpStatusCode, String> = when (mode) {
        Mode.COMMAND -> HttpStatusCode.OK to """{"data":{"attemptID":"$ATTEMPT_ID"}}"""
        Mode.KEY, Mode.FORM, Mode.KEY_FORM -> HttpStatusCode.NoContent to ""
        else -> {
            val oauthMode = if (mode == Mode.MANUAL) "code" else "auto"
            val instructions = when (mode) {
                Mode.DEVICE -> "Enter the code $DEVICE_CODE at $BROWSER_URL"
                Mode.MANUAL -> "Скопируйте код авторизации из браузера."
                else -> ""
            }
            HttpStatusCode.OK to """{"data":{"mode":"$oauthMode","attemptID":"$ATTEMPT_ID",
                "url":"$BROWSER_URL","instructions":"$instructions"}}"""
        }
    }

    companion object {
        const val PROVIDER_NAME = "GitHub Copilot"
        const val PROVIDER_ID = "fixture-provider"
        const val INTEGRATION_ID = "fixture-integration"
        const val INTEGRATION_PATH = "/api/integration/$INTEGRATION_ID"
        const val ATTEMPT_ID = "fixture-attempt"
        const val METHOD_ID = "fixture-sign-in"
        const val BROWSER_URL = "https://provider-auth.invalid/device?state=fixture-state"
        const val DEVICE_CODE = "ABCD-EFGH"
        const val ENV_LABEL = "Только переменная среды"
    }
}

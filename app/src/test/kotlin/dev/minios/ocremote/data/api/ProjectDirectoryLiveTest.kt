package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.util.UUID

/** Opt-in integration check: creates and removes only its own empty directory, with no model calls. */
class ProjectDirectoryLiveTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun createsNestedLiteralDirectoryOnExplicitlySelectedServer(): Unit = runBlocking {
        val path = System.getenv("OC_FOLDER_LIVE_SPEC")
        assumeTrue("Explicit loopback test connection required", path != null)
        val spec = json.parseToJsonElement(File(requireNotNull(path)).readText()).jsonObject
        val url = spec.getValue("url").jsonPrimitive.content
        val uri = URI(url)
        require(uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port > 0 && uri.rawUserInfo == null)
        val parent = spec.getValue("parent").jsonPrimitive.content
        require(parent.startsWith('/'))
        val version = spec.getValue("version").jsonPrimitive.content
        val auth = spec["auth"]?.jsonPrimitive?.contentOrNull
        val conn = ServerConnection(url, auth)
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        ServerProtocolRegistry.clear()
        HttpClient(OkHttp) {
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout) { requestTimeoutMillis = 20_000; connectTimeoutMillis = 5_000 }
        }.use { client ->
            val health = client.get(url + if (version.startsWith("2.")) "/api/info" else "/global/health") {
                auth?.let { header(HttpHeaders.Authorization, it) }
            }
            assertEquals(version, json.parseToJsonElement(health.bodyAsText()).jsonObject.getValue("version").jsonPrimitive.content)
            val api = OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
            val owned = "oc-remote-folder-test-${UUID.randomUUID()}"
            val leaf = "quoted ' folder"
            val relative = "$owned/$leaf"
            suspend fun ownedExists() = api.listDirectory(conn, directory = parent).any { it.name == owned }
            assertFalse(ownedExists())
            try {
                val target = api.createDirectory(conn, parent, relative)
                assertEquals("${parent.trimEnd('/')}/$relative", target)
                assertTrue(api.listDirectory(conn, path = owned, directory = parent).any {
                    it.name == leaf && it.type == "directory"
                })
                assertEquals(target, api.createDirectory(conn, parent, relative))
            } finally {
                withContext(NonCancellable) {
                    // rmdir cannot remove user files or a directory that became nonempty.
                    val cleanup = api.createPty(conn, title = "Folder check cleanup", cwd = parent,
                        directory = parent, command = "rmdir", args = listOf("--", relative, owned))
                    try {
                        withTimeout(5_000) { while (ownedExists()) delay(100) }
                    } finally {
                        try { api.removePty(conn, cleanup.id, directory = parent) }
                        catch (error: OpenCodeHttpException) { if (error.statusCode != 404) throw error }
                    }
                }
            }
            assertFalse(ownedExists())
            println("REAL OpenCode $version: nested directory, literal apostrophe, idempotency and empty-folder cleanup PASS; no model calls")
        }
    }
}

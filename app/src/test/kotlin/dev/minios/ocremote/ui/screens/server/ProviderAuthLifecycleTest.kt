package dev.minios.ocremote.ui.screens.server

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.ServerConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val config = ServerConfig("server", "https://provider-auth.example")
    private val catalog = """{"all":[{"id":"alpha","name":"Alpha"},{"id":"beta","name":"Beta"}],"connected":[]}"""

    private inner class Fixture(
        val vm: ServerSettingsViewModel,
        val connections: ServerConnectionStateRepository,
        val engine: FixtureEngine,
    ) {
        suspend fun ready() = withTimeout(5000) { vm.uiState.first { it.hasLoadedProviders && !it.isLoading } }
        suspend fun state(predicate: (ServerSettingsUiState) -> Boolean) = withTimeout(5000) { vm.uiState.first(predicate) }

        // The held HTTP call guarantees this launch remains a child until the test releases it.
        suspend fun heldJob(action: () -> Unit): Job = withContext(Dispatchers.Main) {
            val parent = vm.viewModelScope.coroutineContext[Job]!!
            val before = parent.children.toSet()
            action()
            (parent.children.toSet() - before).single()
        }
    }

    private suspend fun fixture(
        auth: suspend (HttpRequestData) -> FixtureResponse,
        configResponse: suspend (HttpRequestData) -> FixtureResponse = { FixtureResponse("""{"readOnly":true}""") },
        block: suspend Fixture.() -> Unit,
    ) {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        ServerProtocolRegistry.clear()
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val data = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val settings = SettingsRepository(data, json, context)
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true}""")
                "/provider" -> FixtureResponse(catalog)
                "/provider/auth" -> FixtureResponse("{}")
                "/global/config" -> configResponse(request)
                "/agent" -> FixtureResponse("[]")
                else -> auth(request)
            }
        }
        val client = fixtureClient(engine, json)
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(config))
            updateConnectedServerIds(setOf(config.id))
        }
        val store = ViewModelStore()
        var job: Job? = null
        try {
            val vm = withContext(Dispatchers.Main) {
                ServerSettingsViewModel(SavedStateHandle(mapOf("serverId" to config.id, "serverUrl" to config.url)),
                    OpenCodeApi(client, json, settings, MessageImageCache(context)), settings,
                    DiagnosticLogRepository(data, json, context), connections).also {
                        store.put("settings", it)
                        job = it.viewModelScope.coroutineContext[Job]
                    }
            }
            val f = Fixture(vm, connections, engine)
            f.ready()
            f.block()
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.Main) { store.clear() }
                withContext(NonCancellable) { withTimeout(5000) { job?.join() } }
            } finally {
                client.close()
                ServerProtocolRegistry.clear()
                Dispatchers.resetMain()
                main.close()
            }
        }
    }

    @Test fun failedKeyRemainsOpenAndRetryAcknowledgementClosesIt() = runBlocking {
        val attempts = AtomicInteger()
        val success = CompletableDeferred<Unit>()
        fixture({ request ->
            assertEquals("/auth/alpha", request.url.encodedPath)
            assertEquals(HttpMethod.Put, request.method)
            assertEquals("retained-key", request.jsonBody(json)["key"]!!.jsonPrimitive.content)
            if (attempts.incrementAndGet() == 1) FixtureResponse("{}", 401) else FixtureResponse()
        }) {
            var dialogOpen = true
            withContext(Dispatchers.Main) {
                vm.connectProviderApi("alpha", "retained-key") { dialogOpen = false; success.complete(Unit) }
            }
            val failed = state { !it.isSaving && it.error != null }
            assertTrue(failed.error!!.isNotBlank())
            assertTrue(dialogOpen)
            assertFalse(success.isCompleted)
            withContext(Dispatchers.Main) {
                vm.connectProviderApi("alpha", "retained-key") { dialogOpen = false; success.complete(Unit) }
            }
            withTimeout(5000) { success.await() }
            assertFalse(dialogOpen)
            assertEquals(2, attempts.get())
        }
    }

    @Test fun legacyDisconnectRemainsProviderScopedAndNeverCallsV2CredentialEndpoints() = runBlocking {
        fixture({ request -> when (request.url.encodedPath) {
            "/auth/alpha" -> { assertEquals(HttpMethod.Delete, request.method); FixtureResponse() }
            "/global/dispose" -> { assertEquals(HttpMethod.Post, request.method); FixtureResponse() }
            else -> error("Unexpected request ${request.method} ${request.url}")
        } }) {
            withContext(Dispatchers.Main) { vm.disconnectProvider("alpha") }
            state { !it.isSaving && !it.isLoading }
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Delete && it.url.encodedPath == "/auth/alpha" })
            assertEquals(1, engine.requests.count { it.url.encodedPath == "/global/dispose" })
            assertTrue(engine.requests.none { it.url.encodedPath.startsWith("/api/credential") })
            assertFalse(vm.uiState.value.usesIntegrationCatalog)
        }
    }

    @Test fun failedOauthCodeKeepsChallengeAndRetryAcknowledgesIt() = runBlocking {
        val attempts = AtomicInteger()
        fixture({ request ->
            when (request.url.encodedPath) {
                "/provider/alpha/oauth/authorize" -> FixtureResponse("""{"method":"code","url":"https://example.test"}""")
                "/provider/alpha/oauth/callback" -> {
                    assertEquals("retained-code", request.jsonBody(json)["code"]!!.jsonPrimitive.content)
                    if (attempts.incrementAndGet() == 1) FixtureResponse("""{"message":"invalid code"}""", 400)
                    else FixtureResponse()
                }
                else -> error("Unexpected request ${request.method} ${request.url}")
            }
        }) {
            withContext(Dispatchers.Main) { vm.startProviderOauth("alpha", 0) }
            val pending = state { it.pendingOauth != null && !it.isSaving }.pendingOauth
            withContext(Dispatchers.Main) { vm.completeProviderOauth("retained-code") }
            val failed = state { !it.isSaving && it.error != null }
            assertEquals(pending, failed.pendingOauth)
            assertTrue(failed.error!!.contains("invalid code"))
            withContext(Dispatchers.Main) { vm.completeProviderOauth("retained-code") }
            state { it.pendingOauth == null && !it.isSaving && it.error == null }
            assertEquals(2, attempts.get())
        }
    }

    @Test fun cancelledKeySuccessCannotDismissNewProviderOrClearItsBusyState() = runBlocking {
        staleKeySuccess(configurationAba = false)
    }

    @Test fun keySuccessFromBeforeConfigurationAbaCannotDismissNewProvider() = runBlocking {
        staleKeySuccess(configurationAba = true)
    }

    private suspend fun staleKeySuccess(configurationAba: Boolean) {
        val oldEntered = CompletableDeferred<Unit>()
        val oldRelease = CompletableDeferred<Unit>()
        val newEntered = CompletableDeferred<Unit>()
        val newRelease = CompletableDeferred<Unit>()
        val oldSuccess = AtomicInteger()
        val newSuccess = CompletableDeferred<Unit>()
        fixture({ request ->
            when (request.url.encodedPath) {
                "/auth/alpha" -> { oldEntered.complete(Unit); withContext(NonCancellable) { oldRelease.await() }; FixtureResponse() }
                "/auth/beta" -> { newEntered.complete(Unit); withContext(NonCancellable) { newRelease.await() }; FixtureResponse() }
                else -> error("Unexpected request ${request.method} ${request.url}")
            }
        }) {
            try {
                val old = heldJob { vm.connectProviderApi("alpha", "old") { oldSuccess.incrementAndGet() } }
                withTimeout(5000) { oldEntered.await() }
                val previousCatalogReads = engine.requests.count { it.url.encodedPath == "/provider" }
                withContext(Dispatchers.Main) {
                    if (configurationAba) {
                        connections.updateConfigurations(listOf(config.copy(password = "other")))
                        connections.updateConfigurations(listOf(config))
                        connections.updateConnectedServerIds(setOf(config.id))
                    } else vm.cancelProviderAuth()
                }
                if (configurationAba) {
                    // Wait for the revision observer and its catalog reload before starting a new dialog.
                    withTimeout(5000) {
                        while (engine.requests.count { it.url.encodedPath == "/provider" } <= previousCatalogReads) delay(10)
                    }
                    ready()
                }
                val new = heldJob { vm.connectProviderApi("beta", "new") { newSuccess.complete(Unit) } }
                withTimeout(5000) { newEntered.await() }
                withContext(Dispatchers.Main) {
                    // A second tap must not issue another request.
                    vm.connectProviderApi("beta", "new") { newSuccess.complete(Unit) }
                }
                oldRelease.complete(Unit)
                withTimeout(5000) { old.join() }
                withContext(Dispatchers.Main) {
                    assertEquals(0, oldSuccess.get())
                    assertFalse(newSuccess.isCompleted)
                    assertTrue(vm.uiState.value.isSaving)
                    assertNull(vm.uiState.value.error)
                }
                assertEquals(1, engine.requests.count { it.url.encodedPath == "/auth/beta" })
                newRelease.complete(Unit)
                withTimeout(5000) { newSuccess.await(); new.join() }
            } finally { oldRelease.complete(Unit); newRelease.complete(Unit) }
        }
    }

    @Test fun cancelledOauthSuccessCannotCloseNewOauthChallenge() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture({ request ->
            when (request.url.encodedPath) {
                "/provider/alpha/oauth/authorize", "/provider/beta/oauth/authorize" ->
                    FixtureResponse("""{"method":"code","url":"https://example.test"}""")
                "/provider/alpha/oauth/callback" -> {
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    FixtureResponse()
                }
                else -> error("Unexpected request ${request.method} ${request.url}")
            }
        }) {
            try {
                withContext(Dispatchers.Main) { vm.startProviderOauth("alpha", 0) }
                state { it.pendingOauth?.providerId == "alpha" && !it.isSaving }
                val old = heldJob { vm.completeProviderOauth("old-code") }
                withTimeout(5000) { entered.await() }
                withContext(Dispatchers.Main) {
                    vm.cancelProviderOauth()
                    vm.startProviderOauth("beta", 0)
                }
                val newer = state { it.pendingOauth?.providerId == "beta" && !it.isSaving }.pendingOauth
                release.complete(Unit)
                withTimeout(5000) { old.join() }
                withContext(Dispatchers.Main) {
                    assertEquals(newer, vm.uiState.value.pendingOauth)
                    assertFalse(vm.uiState.value.isSaving)
                    assertNull(vm.uiState.value.error)
                }
            } finally { release.complete(Unit) }
        }
    }

    @Test fun oldChallengeCannotSubmitDuringConfigurationAbaBeforeCollectorRuns() = runBlocking {
        fixture({ request ->
            when (request.url.encodedPath) {
                "/provider/alpha/oauth/authorize" -> FixtureResponse("""{"method":"code"}""")
                "/provider/alpha/oauth/callback" -> error("Stale challenge submitted")
                else -> error("Unexpected request ${request.method} ${request.url}")
            }
        }) {
            withContext(Dispatchers.Main) { vm.startProviderOauth("alpha", 0) }
            state { it.pendingOauth != null && !it.isSaving }
            withContext(Dispatchers.Main) {
                // No suspension: the configuration collector cannot observe either update before submit.
                connections.updateConfigurations(listOf(config.copy(password = "other")))
                connections.updateConfigurations(listOf(config))
                connections.updateConnectedServerIds(setOf(config.id))
                assertNotNull(vm.uiState.value.pendingOauth)
                vm.completeProviderOauth("old-code")
                assertFalse(vm.uiState.value.isSaving)
                assertTrue(engine.requests.none { it.url.encodedPath.endsWith("/oauth/callback") })
            }
        }
    }

    @Test fun successfulOauthWithFailedEnableReportsConfigurationErrorWithoutRepeatingCallback() = runBlocking {
        postAuthFailure(failPatch = true, stale = false)
    }

    @Test fun successfulOauthWithFailedRefreshReportsConfigurationErrorWithoutRepeatingCallback() = runBlocking {
        postAuthFailure(failPatch = false, stale = false)
    }

    @Test fun staleEnableFailureDoesNotOverwriteNewOauthChallenge() = runBlocking {
        postAuthFailure(failPatch = true, stale = true)
    }

    @Test fun staleRefreshFailureDoesNotOverwriteNewOauthChallenge() = runBlocking {
        postAuthFailure(failPatch = false, stale = true)
    }

    private suspend fun postAuthFailure(failPatch: Boolean, stale: Boolean) {
        val callbacks = AtomicInteger()
        val postAuthEntered = CompletableDeferred<Unit>()
        val postAuthRelease = CompletableDeferred<Unit>()
        val writableDisabled = """{"disabled_providers":["alpha"],"readOnly":false}"""
        fixture(auth = { request ->
            when (request.url.encodedPath) {
                "/provider/alpha/oauth/authorize", "/provider/beta/oauth/authorize" -> FixtureResponse("""{"method":"code"}""")
                "/provider/alpha/oauth/callback" -> { callbacks.incrementAndGet(); FixtureResponse() }
                else -> error("Unexpected request ${request.method} ${request.url}")
            }
        }, configResponse = { request ->
            when {
                request.method == HttpMethod.Patch -> {
                    assertTrue(request.jsonBody(json)["disabled_providers"]!!.jsonArray.isEmpty())
                    if (failPatch) {
                        postAuthEntered.complete(Unit)
                        withContext(NonCancellable) { postAuthRelease.await() }
                        // A server can return JSON on failure; read-back must still notice the disabled provider.
                        FixtureResponse("{}", 500)
                    } else FixtureResponse("""{"disabled_providers":[],"readOnly":false}""")
                }
                callbacks.get() > 0 && !failPatch -> {
                    postAuthEntered.complete(Unit)
                    withContext(NonCancellable) { postAuthRelease.await() }
                    throw java.io.IOException("config refresh failed")
                }
                else -> FixtureResponse(writableDisabled)
            }
        }) {
            try {
                // The provider catalog may finish before the independent initial configuration read.
                state { !it.readOnly }
                withContext(Dispatchers.Main) { vm.startProviderOauth("alpha", 0) }
                state { it.pendingOauth?.providerId == "alpha" && !it.isSaving }
                val old = heldJob { vm.completeProviderOauth("code") }
                withTimeout(5000) { postAuthEntered.await() }
                if (stale) {
                    withContext(Dispatchers.Main) {
                        assertNull(vm.uiState.value.pendingOauth)
                        vm.cancelProviderAuth()
                        vm.startProviderOauth("beta", 0)
                    }
                    val newer = state { it.pendingOauth?.providerId == "beta" && !it.isSaving }.pendingOauth
                    postAuthRelease.complete(Unit)
                    withTimeout(5000) { old.join() }
                    withContext(Dispatchers.Main) {
                        assertEquals(newer, vm.uiState.value.pendingOauth)
                        assertFalse(vm.uiState.value.providerPostAuthError)
                        assertNull(vm.uiState.value.error)
                    }
                } else {
                    postAuthRelease.complete(Unit)
                    withTimeout(5000) { old.join() }
                    val failed = state { !it.isSaving && it.providerPostAuthError }
                    assertNull(failed.pendingOauth)
                    assertNull(failed.error)
                    withContext(Dispatchers.Main) { vm.refreshProviderSettings() }
                    state { !it.isLoading && !it.providerPostAuthError }
                    assertEquals(1, callbacks.get())
                }
                assertEquals(1, callbacks.get())
            } finally { postAuthRelease.complete(Unit) }
        }
    }
}

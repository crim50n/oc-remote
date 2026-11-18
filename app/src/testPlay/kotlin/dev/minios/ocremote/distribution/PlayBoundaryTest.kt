package dev.minios.ocremote.distribution

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.LocalRuntimeCommands
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.data.update.*
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.ui.screens.files.*
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PlayBoundaryTest {
    // Any access to the real Android environment is an unintended side effect.
    private val context = object : ContextWrapper(null) {
        override fun getPackageManager(): android.content.pm.PackageManager = error("Package manager must not be accessed")
        override fun getCacheDir(): java.io.File = error("Filesystem must not be accessed")
        override fun startActivity(intent: android.content.Intent?) = error("Activity must not be started")
    }
    private fun denied(block: () -> Unit) { assertTrue(runCatching(block).exceptionOrNull() is IllegalStateException) }

    @Test fun `direct local lifecycle and command calls have no side effects`(): Unit = runBlocking {
        val local = LocalServerManager(context, Json)
        assertFalse(local.isTermuxInstalled())
        assertFalse(local.openTermux(context))
        assertTrue(local.inspectInstallation().isFailure)
        assertTrue(local.legacyProcessState().isFailure)
        assertTrue(local.residentMemoryBytes().isFailure)
        denied { dev.minios.ocremote.data.repository.LocalRuntimeLegacy.process(stop = true) }
        val launch = dev.minios.ocremote.data.repository.LocalRuntimeLaunchConfiguration(LocalServerChannel.V1,
            false, "", "localhost", false, "", "", true, 30)
        assertTrue(local.startExistingRuntime(context, launch, "1.18.4") { true }.isFailure)
        assertTrue(local.stopLegacyServer(launch) { true }.isFailure)
        assertTrue(local.updateLegacyServer(LocalServerChannel.V1, "1.18.4").isFailure)
        denied { dev.minios.ocremote.data.repository.LocalRuntimeLegacyUpdate.command(LocalServerChannel.V1, "1.18.4") }
        assertFalse(local.isServerHealthy())
        assertFalse(local.maintain(LocalRuntimeMaintenance.UPDATE, LocalServerChannel.V1))
        assertFalse(local.maintain(LocalRuntimeMaintenance.UPGRADE_V2, LocalServerChannel.V2))
        assertTrue(local.startServer(context, "attempt", channel = LocalServerChannel.V2).isFailure)
        assertTrue(local.stopServer(context, "attempt").isFailure)
        denied { local.getSetupCommand() }
        denied { LocalRuntimeCommands.setup(LocalServerChannel.V1) }
        denied { LocalRuntimeCommands.refreshController() }
        denied { LocalRuntimeCommands.maintenance(LocalRuntimeMaintenance.UPGRADE_V2, LocalServerChannel.V2) }
        denied { LocalRuntimeCommands.status() }
        assertTrue(runCatching { Class.forName("dev.minios.ocremote.data.repository.TermuxCommandReceiver") }.exceptionOrNull() is ClassNotFoundException)
    }

    @Test fun `APK install and unknown sources entrypoints fail before files URI grants or intents`() {
        assertFalse(UpdateInstaller.canRequestPackageInstalls(context))
        denied { UpdateInstaller.createInstallIntent(context, "/untrusted.apk") }
        denied { UpdateInstaller.unknownSourcesSettingsIntent(context) }
        // Test the direct Files call, including a generic-MIME APK from a document provider.
        denied { workspaceOpenIntent(DownloadedWorkspaceFile("content://fixture/file", "application/octet-stream", "app.APK", "/app.APK"), false) }
        denied { workspaceLaunchIntent(context, DownloadedWorkspaceFile("content://fixture/file", "application/octet-stream", "app.APK", "/app.APK"), false) }
    }

    @Test fun `updater and GUI deep calls cannot reach preferences disk or HTTP`(): Unit = runBlocking {
        val store = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { error("No preference read expected") }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = error("No preference write expected")
        }
        val engine = FixtureEngine { error("No network expected") }
        val client = fixtureClient(engine, Json)
        try {
            val repository = UpdateRepository(context, client, Json, store)
            repository.restore()
            repository.check(manual = false)
            repository.check(manual = true)
            val update = AvailableUpdate("99.0.0", 999, "https://github.com/crim50n/oc-remote/releases/tag/v99.0.0")
            assertTrue(runCatching { repository.fetchUpdate() }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { repository.prepareInstall(update) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { repository.loadReleaseNotes(update) }.exceptionOrNull() is IllegalStateException)
            assertEquals(UpdateState.Idle, repository.state.value)
            val gui = GuiPluginApi(client, Json)
            assertTrue(runCatching { gui.catalog(ServerConnection("https://server.test", "secret"), "/p") { true } }.isFailure)
            assertTrue(runCatching { gui.bundle(ServerConnection("https://server.test", "secret"), "/p", "gui") { true } }.isFailure)
            denied { GuiPluginBundle("gui", "1", "CODE", kotlinx.serialization.json.JsonObject(emptyMap())).injection() }
            assertTrue(engine.requests.isEmpty())
        } finally { client.close() }
    }

    @Test fun `transport rejects cleartext before sending including pairing link overrides`(): Unit = runBlocking {
        val engine = FixtureEngine { FixtureResponse() }
        val client = HttpClient(engine) { install(DistributionTransport) }
        try {
            assertTrue(runCatching { client.get("http://remote.invalid/api") }.isFailure)
            assertTrue(engine.requests.isEmpty())
            client.get("http://127.0.0.1:4096/api")
            client.get("https://remote.invalid/api")
            assertEquals(2, engine.requests.size)
            assertTrue(runCatching { pairingTarget("http://remote.invalid/auth/connect/code", "https://server.test") }.isFailure)
            assertEquals("https://remote.invalid", pairingTarget("https://remote.invalid/auth/connect/code", "https://server.test").baseUrl)
        } finally { client.close() }
    }

    @Test fun `redirect cannot downgrade a permitted request to remote cleartext`(): Unit = runBlocking {
        val engine = FixtureEngine { FixtureResponse(status = 302,
            headers = headersOf(HttpHeaders.Location, "http://remote.invalid/stolen")) }
        val client = HttpClient(engine) {
            install(DistributionTransport)
            install(io.ktor.client.plugins.HttpRedirect) { allowHttpsDowngrade = true }
        }
        try {
            assertTrue(runCatching { client.get("https://server.test/api") }.isFailure)
            assertEquals("Only the original TLS request may reach the engine", 1, engine.requests.size)
        } finally { client.close() }
    }
}

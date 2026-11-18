package dev.minios.ocremote.ui.screens.guiplugin

import dev.minios.ocremote.data.api.GuiPluginBundle
import dev.minios.ocremote.data.api.GuiPluginSource
import dev.minios.ocremote.data.api.ServerConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GuiPluginControllerTest {
    private val conn = ServerConnection("https://native-only.example", "Bearer SECRET")
    private class Source : GuiPluginSource {
        var reads = 0
        var revision = "r1"
        var active = true
        var gate: CompletableDeferred<Unit>? = null
        var entered = CompletableDeferred<Unit>()
        val directories = mutableListOf<String>()
        override suspend fun catalog(conn: ServerConnection, directory: String, current: () -> Boolean): List<String> {
            reads++; directories += directory
            return if (active) listOf("p") else emptyList()
        }
        override suspend fun bundle(conn: ServerConnection, directory: String, id: String, current: () -> Boolean): GuiPluginBundle {
            reads++; directories += directory; entered.complete(Unit)
            // Deliberately non-cooperative transport: completion after cancel must never publish.
            gate?.let { withContext(NonCancellable) { it.await() } }
            return GuiPluginBundle(id, revision, "SECRET_CODE", buildJsonObject { put("token", "SECRET_OPTION") })
        }
    }
    private suspend fun GuiPluginController.idle() = withTimeout(5000) { state.first { !it.busy } }

    @Test fun explicitCatalogSelectLoadReloadEligibilityAndNoAutomaticRequests() = runBlocking {
        val source = Source()
        var retirements = 0
        val controller = GuiPluginController(this, source, conn, { true }, { 1L }, { GuiPluginTarget("s", "/fixed", "workspace", 0) }, canOpen = { true })
        controller.open { retirements++ }
        controller.mode(true)
        assertEquals(0, source.reads)
        controller.refresh(); controller.idle()
        assertNull(controller.state.value.loaded)
        controller.select("p"); controller.load()
        assertEquals("r1", controller.idle().loaded!!.revision)
        assertFalse(controller.state.value.toString().contains("SECRET"))
        source.revision = "r2"
        controller.load()
        assertEquals("r2", controller.idle().loaded!!.revision)
        source.active = false
        controller.load()
        assertEquals(GuiPluginError.MISSING, controller.idle().error)
        assertNull(controller.state.value.loaded)
        assertTrue(source.directories.all { it == "/fixed" })
        val reads = source.reads
        controller.foreground(false); controller.foreground(true)
        assertEquals(reads, source.reads)
        controller.close()
        assertTrue(retirements >= 6)
        assertNull(controller.state.value.loaded)
    }

    @Test fun closeStopConfigurationAndSessionAbaRejectLateResultsAndRetireRuntimeSynchronously() = runBlocking {
        for (transition in listOf("close", "stop", "configuration", "move")) {
            val source = Source().apply { gate = CompletableDeferred() }
            var revision = 1L
            var locationRevision = 0L
            var retirements = 0
            val controller = GuiPluginController(this, source, conn, { true }, { revision }, {
                GuiPluginTarget("s", "/same-after-aba", null, locationRevision)
            }, canOpen = { true })
            controller.open { retirements++ }; controller.mode(true)
            controller.refresh(); controller.idle(); controller.select("p"); controller.load()
            withTimeout(5000) { source.entered.await() }
            val before = retirements
            when (transition) {
                "close" -> controller.close()
                "stop" -> { controller.foreground(false); controller.foreground(true) }
                "configuration" -> { revision += 2; controller.contextChanged() }
                "move" -> { locationRevision += 2; controller.contextChanged() }
            }
            assertTrue("$transition must retire immediately", retirements > before)
            source.gate!!.complete(Unit)
            controller.idle()
            // Yield until non-cooperative completion has crossed the controller's publication guard.
            kotlinx.coroutines.yield()
            assertNull("$transition", controller.state.value.loaded)
            assertFalse(controller.state.value.busy)
            controller.close()
        }
    }

    @Test fun guardsAlsoRejectUnobservedConfigurationChange() = runBlocking {
        val source = Source().apply { gate = CompletableDeferred() }
        var revision = 0L
        val controller = GuiPluginController(this, source, conn, { true }, { revision }, { GuiPluginTarget("s", "/repo", null, 0) }, canOpen = { true })
        controller.open {}; controller.mode(true); controller.refresh(); controller.idle(); controller.select("p"); controller.load()
        source.entered.await()
        revision += 2 // No notification before the old transport returns.
        source.gate!!.complete(Unit)
        kotlinx.coroutines.yield()
        assertFalse(controller.current())
        assertNull(controller.state.value.loaded)
        controller.close()
    }
}

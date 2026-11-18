package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.WebOpeningPreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SessionWebOpeningControllerTest {
    private fun target(id: String = "child", revision: Long = 1) = SessionWebOpeningTarget(
        sessionWebLink("https://user:password@server.test/proxy%20path?token=private#secret", ServerProtocol.V1, id)!!,
        revision,
    )

    @Test fun askAndDismissNeverSaveOrOpenAndUnrememberedChoiceOpensExactlyOnce() = runTest {
        val target = target()
        val opened = mutableListOf<SessionWebLink>()
        var saves = 0
        val controller = SessionWebOpeningController(this, { target }, { WebOpeningPreference.ASK },
            { saves++ }, { opened += it }, { fail("Wrong destination") }, { fail("Unexpected failure") })
        controller.request(); runCurrent()
        assertTrue(controller.state.value.choosing)
        controller.dismiss(); runCurrent()
        controller.choose(WebOpeningPreference.IN_APP, true) // Stale callback from a dismissed dialog.
        runCurrent()
        assertEquals(0, saves)
        assertTrue(opened.isEmpty())
        controller.request(); runCurrent()
        controller.choose(WebOpeningPreference.IN_APP, false)
        controller.choose(WebOpeningPreference.EXTERNAL_BROWSER, true) // Double click cannot route twice.
        runCurrent()
        assertEquals(listOf(target.link), opened)
        assertEquals(0, saves)
        assertFalse(controller.state.value.choosing)
    }

    @Test fun rememberedChoicesUseStoredValueAndBothRoutesReceiveSameSafeTarget() = runTest {
        for (protocol in ServerProtocol.entries) for (id in listOf("root", "child")) {
            val target = target(id).copy(link = sessionWebLink("https://user:password@server.test/proxy%20path?token=private#secret", protocol, id)!!)
            var stored = WebOpeningPreference.ASK
            val inApp = mutableListOf<SessionWebLink>()
            val external = mutableListOf<SessionWebLink>()
            val controller = SessionWebOpeningController(this, { target }, { stored }, { stored = it },
                { inApp += it }, { external += it }, { fail("Unexpected failure") })
            controller.request(); runCurrent()
            controller.choose(WebOpeningPreference.EXTERNAL_BROWSER, true); runCurrent()
            assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, stored)
            controller.request(); runCurrent()
            assertEquals(listOf(target.link, target.link), external)
            stored = WebOpeningPreference.IN_APP
            controller.request(); runCurrent()
            assertEquals(listOf(target.link), inApp)
            assertTrue(target.link.url.startsWith("https://server.test/proxy%20path/server/"))
            assertFalse(target.link.url.contains("password"))
            assertFalse(target.link.url.contains("?"))
            assertFalse(target.link.url.contains("#"))
            stored = WebOpeningPreference.ASK // Settings reset takes effect on the very next click.
            controller.request(); runCurrent()
            assertTrue(controller.state.value.choosing)
        }
    }

    @Test fun externalFailureKeepsStoredDefaultAndProvidesExplicitRetryAndAlternative() = runTest {
        val target = target()
        var stored = WebOpeningPreference.EXTERNAL_BROWSER
        var attempts = 0
        var failures = 0
        var inApp: SessionWebLink? = null
        val controller = SessionWebOpeningController(this, { target }, { stored }, { stored = it },
            { inApp = it }, { attempts++; throw IllegalStateException("No browser") }, { failures++ })
        controller.request(); runCurrent()
        assertTrue(controller.state.value.choosing)
        assertTrue(controller.state.value.failed)
        assertEquals(1, failures)
        controller.choose(WebOpeningPreference.EXTERNAL_BROWSER, false); runCurrent()
        assertEquals(2, attempts)
        assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, stored)
        controller.choose(WebOpeningPreference.IN_APP, false); runCurrent()
        assertEquals(target.link, inApp)
        assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, stored)
    }

    @Test fun preferenceReadCancellationAndSessionOrConfigurationChangesCannotOpenStaleTargets() = runTest {
        for (replacement in listOf(target("other"), target(revision = 3), null)) {
            var current: SessionWebOpeningTarget? = target()
            val read = CompletableDeferred<WebOpeningPreference>()
            val controller = SessionWebOpeningController(this, { current }, { read.await() },
                { fail("Unexpected save") }, { fail("Stale in-app route") }, { fail("Stale external route") }, { fail() })
            controller.request(); runCurrent()
            current = replacement
            read.complete(WebOpeningPreference.EXTERNAL_BROWSER); runCurrent()
            assertNull(controller.state.value.target)
        }
        val read = CompletableDeferred<WebOpeningPreference>()
        val controller = SessionWebOpeningController(this, { target() }, { read.await() },
            { fail() }, { fail() }, { fail() }, { fail() })
        controller.request(); runCurrent()
        controller.dismiss()
        read.complete(WebOpeningPreference.EXTERNAL_BROWSER); runCurrent()
        assertNull(controller.state.value.target)
    }

    @Test fun failedSaveDoesNotOpenAndOldDialogChoiceCannotSaveAfterConfigurationAba() = runTest {
        var current = target()
        var saves = 0
        var failSave = true
        val controller = SessionWebOpeningController(this, { current }, { WebOpeningPreference.ASK },
            { saves++; if (failSave) throw IllegalStateException("Disk full") }, { fail() }, { fail() }, {})
        controller.request(); runCurrent()
        controller.choose(WebOpeningPreference.IN_APP, true); runCurrent()
        assertTrue(controller.state.value.failed)
        assertEquals(1, saves)
        current = current.copy(configurationRevision = 3)
        failSave = false
        controller.choose(WebOpeningPreference.EXTERNAL_BROWSER, true); runCurrent()
        assertEquals(1, saves)
        assertNull(controller.state.value.target)
    }

    @Test fun dismissedOrChangedTargetBeforeQueuedChoiceStartsCannotPersistOrOpen() = runTest {
        for (dismiss in listOf(false, true)) {
            var current = target()
            val controller = SessionWebOpeningController(this, { current }, { WebOpeningPreference.ASK },
                { fail("Retired choice must not persist") }, { fail() }, { fail() }, { fail() })
            controller.request(); runCurrent()
            controller.choose(WebOpeningPreference.IN_APP, true)
            if (dismiss) controller.dismiss() else current = target("other")
            runCurrent()
            assertNull(controller.state.value.target)
        }
    }
}

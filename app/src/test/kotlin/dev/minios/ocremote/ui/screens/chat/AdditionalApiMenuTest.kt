package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.ApiFeature
import dev.minios.ocremote.domain.model.FeatureAvailability
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AdditionalApiMenuTest {
    @Test fun offHidesOnlyExtrasAndPreservesCategorizedRootChildClipboardAndStandardV2Actions() {
        val capabilities = SessionMenuCapabilities(schedules = FeatureAvailability.AVAILABLE, artifacts = FeatureAvailability.AVAILABLE)
        for (root in listOf(false, true)) for (desktop in listOf(false, true)) {
            val actions = SessionMenuSection.entries.flatMap {
                sessionMenuActions(it, root, desktop, true, true, capabilities)
            }
            assertTrue(SessionMenuAction.COPY_ID in actions)
            assertFalse(actions.any { it.isAdditionalApiAction() })
            assertEquals(actions.size, actions.distinct().size)
            if (root) {
                assertTrue(actions.containsAll(listOf(SessionMenuAction.GENERATE_CONTEXT,
                    SessionMenuAction.TERMINAL,
                    SessionMenuAction.EXTENSIONS, SessionMenuAction.FILES, SessionMenuAction.EXPORT)))
            }
            assertTrue(sessionMenuActions(SessionMenuSection.EXPERIMENTAL, root, desktop, true, true, capabilities).isEmpty())
        }
    }

    @Test fun toggleAndMenuObservationNeverProbeAndOffBlocksStaleRefreshAndOpenCallbacks() = runTest {
        var enabled = false
        var calls = 0
        val target = SessionMenuTarget(ServerConnection("https://fixture.invalid", null), 1, 1,
            "s", "/repo", null, 0, 0, ServerProtocol.V2, true)
        val menu = SessionMenuState(backgroundScope, { target }, { enabled }) { _, _ ->
            calls++; FeatureAvailability.AVAILABLE
        }
        repeat(3) { menu.contextChanged(); menu.refresh() }
        runCurrent()
        assertEquals(0, calls)
        enabled = true
        repeat(3) { menu.contextChanged() }
        runCurrent()
        assertEquals(0, calls)
        menu.refresh(); runCurrent()
        assertEquals(2, calls)
        assertTrue(menu.canOpen(ApiFeature.SCHEDULES))
        enabled = false
        menu.refresh(); runCurrent()
        assertEquals(2, calls)
        assertFalse(menu.canOpen(ApiFeature.SCHEDULES))
        assertEquals(FeatureAvailability.AVAILABLE, menu.state.value.schedules)
    }
}

package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.domain.model.LocalServerChannel
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeLaunchStateTest {
    @Test fun `all launch inputs invalidate a captured revision without mutating the captured config`() {
        val initial = HomeUiState()
        val captured = initial.localLaunchConfiguration()
        val changes: List<(HomeUiState) -> HomeUiState> = listOf(
            { it.copy(localControl = it.localControl.copy(selected = LocalServerChannel.V2)) },
            { it.copy(localProxyEnabled = true) }, { it.copy(localProxyUrl = "http://proxy.test") },
            { it.copy(localProxyNoProxy = "new-host") }, { it.copy(localServerAllowLan = true) },
            { it.copy(localServerUsername = "new-user") }, { it.copy(localServerPassword = "new-secret") },
            { it.copy(localServerRunInBackground = false) }, { it.copy(localServerStartupTimeoutSec = 60) },
        )
        for (change in changes) {
            val after = updateLocalLaunchConfiguration(initial, change)
            assertEquals(1L, after.localLaunchRevision)
            assertNotEquals(captured, after.localLaunchConfiguration())
            assertEquals(captured, initial.localLaunchConfiguration())
        }
    }

    @Test fun `A B A preference changes stay stale while health and view status do not change launch revision`() {
        val original = HomeUiState()
        val changed = updateLocalLaunchConfiguration(original) { it.copy(localServerPassword = "other") }
        val restored = updateLocalLaunchConfiguration(changed) { it.copy(localServerPassword = original.localServerPassword) }
        assertEquals(original.localLaunchConfiguration(), restored.localLaunchConfiguration())
        assertEquals(2L, restored.localLaunchRevision)
        val observed = updateLocalLaunchConfiguration(restored) {
            it.copy(localControl = it.localControl.copy(runningVersion = "2.2.5"), localRuntimeStatus = LocalRuntimeStatus.Starting)
        }
        assertEquals(restored.localLaunchRevision, observed.localLaunchRevision)
    }
}

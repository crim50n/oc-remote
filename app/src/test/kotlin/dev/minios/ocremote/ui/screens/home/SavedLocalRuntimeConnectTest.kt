package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.LocalHealthObservation
import dev.minios.ocremote.data.repository.LocalRuntimeSnapshot
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalRuntimePresence
import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedLocalRuntimeConnectTest {
    private val local = ServerConfig(
        id = "managed",
        url = "${LocalServerManager.LOCAL_SERVER_URL}/",
        name = "Renamed",
        localConnectionRevision = "r1",
    )

    @Test
    fun `only the exact canonical saved profile qualifies and Play preserves configured loopback`() {
        val duplicateEndpoint = local.copy(id = "not-canonical", name = "Local OpenCode")
        val mislabeledRemote = local.copy(id = "remote", name = "Local OpenCode", url = "https://example.test")
        val otherLoopback = local.copy(url = "http://localhost:4096")
        val profiles = listOf(mislabeledRemote, local, duplicateEndpoint)

        assertEquals(local, currentSavedLocalProfile(local.copy(name = "Existing tab label"), profiles))
        assertNull(currentSavedLocalProfile(duplicateEndpoint, profiles))
        assertNull(currentSavedLocalProfile(local, profiles + local.copy(url = "https://example.test")))
        assertNull(currentSavedLocalProfile(local, listOf(local.copy(password = "edited", localConnectionRevision = "r2"))))
        assertNull(currentSavedLocalProfile(local, listOf(duplicateEndpoint)))
        assertTrue(usesManagedLocalConnect(local, localRuntimeSupported = true))
        assertFalse(usesManagedLocalConnect(local, localRuntimeSupported = false))
        assertFalse(usesManagedLocalConnect(mislabeledRemote, localRuntimeSupported = true))
        assertFalse(usesManagedLocalConnect(otherLoopback, localRuntimeSupported = true))
    }

    @Test
    fun `a healthy saved endpoint attaches without a permission or installation probe`() = runTest {
        val fixture = Fixture().apply {
            health = LocalHealthObservation(true)
            installed = false
        }
        assertNull(fixture.connect())
        assertEquals(listOf("health", "attach"), fixture.calls)
    }

    @Test
    fun `cold stopped installation takes the existing verified start path after permission`() = runTest {
        val fixture = Fixture()
        assertNull(fixture.connect())
        assertEquals(listOf("health", "permission", "inspect", "start"), fixture.calls)
    }

    @Test
    fun `missing denied busy and wrong-credentials cases do not dispatch`() = runTest {
        listOf(
            Fixture().apply { installed = false } to R.string.home_local_status_unavailable,
            Fixture().apply { allowed = false } to R.string.home_local_permission_required,
            Fixture().apply {
                observation = observation.copy(installation = LocalRuntimeInstallation(presence = LocalRuntimePresence.MISSING))
            } to R.string.home_local_status_needs_setup,
            Fixture().apply {
                observation = observation.copy(installation = observation.installation.copy(lifecycleBusy = true))
            } to R.string.local_runtime_maintenance_unavailable,
            Fixture().apply {
                observation = observation.copy(runningState = "unknown")
            } to R.string.local_runtime_control_unavailable,
            Fixture().apply {
                health = LocalHealthObservation(false, httpStatus = 401)
            } to R.string.home_server_auth_failed,
        ).forEach { (fixture, code) ->
            assertEquals(code.toString(), fixture.connect())
            assertFalse(fixture.calls.any { it == "attach" || it == "start" })
        }
    }

    @Test
    fun `permission result after removal or switch never probes or starts`() = runTest {
        val fixture = Fixture()
        val permission = CompletableDeferred<Boolean>()
        val entered = CompletableDeferred<Unit>()
        val connecting = async {
            fixture.connect {
                entered.complete(Unit)
                permission.await()
            }
        }
        entered.await()
        fixture.current = false
        permission.complete(true)
        assertEquals(R.string.session_link_unavailable.toString(), connecting.await())
        assertEquals(listOf("health", "permission"), fixture.calls)
    }

    @Test
    fun `an existing but unhealthy process never starts a duplicate`() = runTest {
        val fixture = Fixture().apply { observation = observation.copy(runningState = "running") }
        assertEquals(R.string.local_runtime_running_unreachable.toString(), fixture.connect())
        assertEquals(listOf("health", "permission", "inspect", "health"), fixture.calls)
    }

    private class Fixture {
        var current = true
        var installed = true
        var allowed = true
        var health = LocalHealthObservation(false)
        var observation = LocalRuntimeSnapshot(LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1), null, "stopped")
        val calls = mutableListOf<String>()

        suspend fun connect(permission: suspend () -> Boolean = { allowed }): String? = connectSavedLocalRuntime(
            isCurrent = { current },
            observeHealth = { calls += "health"; health },
            termuxInstalled = { installed },
            requestPermission = { calls += "permission"; permission() },
            inspect = { calls += "inspect"; observation },
            start = { calls += "start"; null },
            attach = { calls += "attach"; null },
            message = Int::toString,
        )
    }
}

package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeControlState
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalRuntimePresence
import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeObservationTest {
    @Test fun uncertainProcessKeepsSafeStopAvailableWithoutClaimingThatItRuns() {
        val state = LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1,
            "legacy", controllerReady = false, legacyLauncher = true))
        for (process in listOf("unknown", "unavailable", "occupied", "ambiguous")) {
            assertTrue(state.copy(processState = process).canStop)
        }
        assertFalse(state.copy(processState = "stopped").canStop)
        assertFalse(state.copy(busy = true).canStop)
        assertFalse(LocalRuntimeControlState().canStop)
    }

    private val json = Json { ignoreUnknownKeys = true }
    private fun status(channel: String = "v1", version: String = "1.19.5", source: String = "managed", integrity: String = "ok", busy: Boolean = false) =
        """{"schemaVersion":1,"installed":true,"channel":"$channel","version":"$version","source":"$source","integrity":"$integrity","busy":$busy,"running":"owned","supportsV2Upgrade":true,"extra":"ignored"}"""

    @Test fun lastConfirmedLegacyInstallationCanRequestSafeStartWithoutControlUpgrade() {
        val legacy = LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1,
            "legacy", controllerReady = false, legacyLauncher = true))
        assertTrue(legacy.canStart)
        val ready = legacy.copy(legacyOffline = true)
        assertTrue(ready.canStart)
        assertTrue(legacy.copy(processState = "stopped").canStart)
        assertTrue("A previous branch choice must not block the installed binary", ready.copy(selected = LocalServerChannel.V2).canStart)
        assertFalse(ready.copy(runningVersion = "1.18.4").canStart)
        assertFalse(ready.copy(processState = "running").canStart)
        assertFalse(ready.copy(busy = true).canStart)
        assertTrue("Verified existing binary does not need the old self-updating start.sh",
            ready.copy(installed = ready.installed.copy(legacyLauncher = false)).canStart)
        assertFalse(ready.copy(installed = ready.installed.copy(channel = null, version = null)).canStart)
        assertTrue(ready.canUpdate)
        assertTrue(ready.copy(selected = LocalServerChannel.V2).canUpdate)
        assertFalse(ready.copy(checking = true).canUpdate)
        assertFalse(ready.copy(busy = true).canUpdate)
        assertTrue(ready.canUpgradeToV2)
        assertTrue(ready.allows(LocalRuntimeMaintenance.REFRESH_CONTROL))
    }

    @Test fun oldControllersCannotPretendToMigrateAProfileAndV2CannotDowngrade() {
        val old = LocalRuntimeControlState(installed = parseLocalInstallation(json,
            status().replace("\"supportsV2Upgrade\":true,", "")))
        assertTrue(old.canUpdate)
        assertFalse(old.canUpgradeToV2)
        val v2 = old.copy(installed = old.installed.copy(version = "2.2.5",
            channel = LocalServerChannel.V2, supportsV2Upgrade = true))
        assertTrue(v2.canUpdate)
        assertFalse(v2.canUpgradeToV2)
        assertFalse(v2.allows(LocalRuntimeMaintenance.UPGRADE_V2))
    }

    @Test fun stopAfterAppRestartDoesNotClaimManagedOwnership() {
        val running = LocalRuntimeControlState(runningVersion = "1.18.4", legacyRunning = true)
        assertTrue(running.canStop)
        assertFalse(running.ownedRunning)
        assertTrue(running.copy(legacyRunning = false).canStop)
    }

    @Test fun `script observation identifies installed executable independently from selected and running major`() {
        val disk = parseLocalInstallation(json, status())
        val health = parseLocalV2Info(json, """{"version":"2.2.5","pid":99}""")
        val state = LocalRuntimeControlState(LocalServerChannel.V2, disk, health.version)
        assertEquals(LocalServerChannel.V1, state.installed.channel)
        assertEquals("2.2.5", state.runningVersion)
        assertTrue(state.canUpgradeToV2)
        assertTrue(state.canUpdate)
        assertFalse(state.canStart)
        val returned = state.copy(selected = LocalServerChannel.V1)
        assertTrue(returned.canUpdate)
        assertFalse("An already running server must not offer another launch", returned.canStart)
        assertFalse(returned.copy(runningVersion = null).canStart)
        assertTrue(returned.copy(runningVersion = null, processState = "stopped").canStart)
        assertTrue(returned.canUpgradeToV2)
        assertEquals(disk, returned.installed)
    }

    @Test fun `unknown disk never becomes selected or running branch`() {
        val unknowns = listOf("""{"schemaVersion":1,"installed":false,"channel":null,"version":null,"source":"missing","integrity":"missing","busy":false}""",
            status(source = "unknown"), status(integrity = "mismatch"))
        for (text in unknowns) for (choice in LocalServerChannel.entries) {
            val state = LocalRuntimeControlState(choice, parseLocalInstallation(json, text), "2.2.5")
            assertNull(state.installed.channel)
            assertFalse(state.canUpdate)
            assertFalse(state.canUpgradeToV2)
            assertFalse(state.canStart)
        }
    }

    @Test fun `new controller failed or incomplete legacy discovery preserves presence without offering fresh install`() {
        for (integrity in listOf("probe-failed", "incomplete", "unknown")) {
            val snapshot = parseLocalRuntimeSnapshot(json,
                """{"schemaVersion":1,"installed":true,"source":"unknown","integrity":"$integrity","version":null,"channel":null,"busy":false,"running":"unknown"}""")
            assertEquals(LocalRuntimePresence.PRESENT, snapshot.installation.presence)
            assertNull(snapshot.installation.channel)
            val state = LocalRuntimeControlState(installed = snapshot.installation, processState = snapshot.runningState)
            assertFalse(state.allows(LocalRuntimeMaintenance.INSTALL))
            assertFalse(state.canStart)
            assertFalse(state.canUpdate)
        }
    }

    @Test fun `busy and checking prevent every mutation while retaining observation`() {
        val ready = LocalRuntimeControlState(installed = parseLocalInstallation(json, status()))
        for (state in listOf(ready.copy(busy = true), ready.copy(checking = true),
            ready.copy(installed = parseLocalInstallation(json, status(busy = true))))) {
            LocalRuntimeMaintenance.entries.forEach { assertFalse(state.allows(it)) }
            assertFalse(state.canStart)
        }
    }

    @Test fun `conflicting malformed or unsupported version snapshots fail closed`() {
        for (text in listOf(status(channel = "v2"), status(version = "1.19.5;rm -rf /"), status(channel = "v3", version = "3.0.0"),
            status().replace("\"schemaVersion\":1", "\"schemaVersion\":2"), "<html>ok</html>")) {
            assertTrue(runCatching { parseLocalInstallation(json, text) }.isFailure)
        }
        assertTrue(runCatching { parseLocalInstallation(json, "x".repeat(65_537)) }.isFailure)
    }

    @Test fun `health distinguishes valid v1 v2 response and does not accept arbitrary version or html`() {
        assertEquals(LocalHealthObservation(true, "1.19.5"), parseLocalHealth(json, """{"healthy": true, "version":"1.19.5"}"""))
        assertEquals(LocalHealthObservation(false, "1.19.5"), parseLocalHealth(json, """{"healthy":false,"version":"1.19.5"}"""))
        assertFalse(parseLocalHealth(json, """{"healthy":"true"}""").healthy)
        assertTrue(parseLocalV2Info(json, """{"version":"2.2.5"}""").healthy)
        assertFalse(parseLocalV2Info(json, """{"version":"1.19.5"}""").healthy)
        assertFalse(parseLocalV2Info(json, """{"version":"future"}""").healthy)
        assertTrue(runCatching { parseLocalHealth(json, "x".repeat(16_385)) }.isFailure)
    }
}

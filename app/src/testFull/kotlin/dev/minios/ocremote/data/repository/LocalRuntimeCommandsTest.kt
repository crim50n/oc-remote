package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalServerChannel
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeCommandsTest {
    @Test fun `both bootstrap branches are explicit and never request reinstall or clean`() {
        LocalServerChannel.entries.forEach { channel ->
            val command = LocalRuntimeCommands.setup(channel)
            assertTrue(command.contains("install --channel ${channel.argument}"))
            assertFalse(command.contains("| bash"))
            assertTrue(command.indexOf("sha256sum -c") < command.indexOf("install --channel"))
            assertTrue(command.contains("https://raw.githubusercontent.com/crim50n/oc-remote/master/scripts/opencode-local-runtime.sh"))
            listOf("reinstall", "uninstall", "--clean", "--force", "latest").forEach { assertFalse(command.contains(it)) }
        }
    }

    @Test fun `routine update guards observed major and switching requires explicit confirmation flag`() {
        for (channel in LocalServerChannel.entries) {
            assertEquals(listOf("update", "--expected-channel", channel.argument),
                LocalRuntimeCommands.maintenanceArguments(LocalRuntimeMaintenance.UPDATE, channel))
            assertEquals(listOf("status", "--json"), LocalRuntimeCommands.statusArguments)
        }
    }

    @Test fun oneWayUpgradeCannotRequestV1OrUseAnOldControllersSeparateProfileSwitch() {
        assertEquals(listOf("upgrade-v2", "--expected-channel", "v1", "--yes"),
            LocalRuntimeCommands.maintenanceArguments(LocalRuntimeMaintenance.UPGRADE_V2, LocalServerChannel.V2))
        assertThrows(IllegalArgumentException::class.java) {
            LocalRuntimeCommands.maintenanceArguments(LocalRuntimeMaintenance.UPGRADE_V2, LocalServerChannel.V1)
        }
    }

    @Test fun `launch values remain separate argv including quotes substitutions semicolons and line breaks`() {
        val hostile = "a'\"; \$(touch /DO_NOT_CREATE); `id`\n--channel v2 \\ Unicode☃"
        val args = LocalRuntimeCommands.startArguments(LocalServerChannel.V1, "127.0.0.1", hostile, hostile, hostile, " localhost, 127.0.0.1 , ,::1 ")
        assertEquals(listOf("--expected-channel", "v1", "--hostname", "127.0.0.1", "--server-username", hostile,
            "--server-password", hostile, "--proxy", hostile, "--no-proxy", "localhost,127.0.0.1,::1"), args)
    }

    @Test fun `nul is rejected rather than silently truncating commands`() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalRuntimeCommands.startArguments(LocalServerChannel.V2, "127.0.0.1", null, "a\u0000b", null, null)
        }
    }

    @Test fun `correlated start retains the Termux command and requires a fresh argv safe request id`() {
        val token = "c01dcafe-cafe-4000-8000-0123456789ab"
        assertEquals(listOf("--request-id", token, "--json"), LocalRuntimeCommands.startAcknowledgementArguments(token))
        assertEquals("/data/data/com.termux/files/usr/bin/cat", LocalRuntimeCommands.CAT)
        assertEquals("/data/data/com.termux/files/home/opencode-local/attempts/$token/acknowledged",
            LocalRuntimeCommands.startAcknowledgementPath(token))
        for (invalid in listOf("", "a".repeat(65), "--detach", "a b", "a;exit 1", "a\nb", "a/../other", "a\${HOME}")) {
            assertThrows(IllegalArgumentException::class.java) { LocalRuntimeCommands.startAcknowledgementArguments(invalid) }
            assertThrows(IllegalArgumentException::class.java) { LocalRuntimeCommands.startAcknowledgementPath(invalid) }
        }
    }

    @Test fun `stop is scoped to one validated attempt so a delayed command cannot stop its replacement`() {
        assertEquals(listOf("stop", "--expected-request-id", "accepted-attempt"), LocalRuntimeCommands.stopArguments("accepted-attempt"))
        for (invalid in listOf("", "x".repeat(65), "--all", "a b", "a;exit 0")) {
            assertThrows(IllegalArgumentException::class.java) { LocalRuntimeCommands.stopArguments(invalid) }
        }
    }
}

package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeControlState
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalRuntimePresence
import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.ui.screens.home.LocalRuntimeRecovery
import dev.minios.ocremote.ui.screens.home.localRuntimeRecovery
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Execute the production discovery command with only the proot boundary substituted. */
class LocalRuntimeDiscoveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun `old stopped runtime without new script is positively recognized and starts without upgrade`() {
        val fixture = fixture()
        fixture.legacy("opencode v1.19.3\r\n")
        val snapshot = fixture.discover()
        assertEquals("1.19.3", snapshot.installation.version)
        assertEquals(LocalServerChannel.V1, snapshot.installation.channel)
        assertEquals("legacy", snapshot.installation.source)
        assertEquals(LocalRuntimePresence.PRESENT, snapshot.installation.presence)
        assertFalse(snapshot.installation.controllerReady)
        val state = LocalRuntimeControlState(installed = snapshot.installation, processState = snapshot.runningState)
        assertTrue(state.usesLegacyControl)
        assertTrue(state.allows(LocalRuntimeMaintenance.REFRESH_CONTROL))
        assertFalse(state.allows(LocalRuntimeMaintenance.INSTALL))
        assertTrue(state.canStart)
        assertTrue(state.canUpdate)
        assertTrue(state.canUpgradeToV2)
        assertEquals(LocalRuntimeRecovery.STOPPED, localRuntimeRecovery(snapshot, LocalHealthObservation(false)))
        fixture.assertPreserved()
        assertFalse(File(fixture.home, "opencode-local/runtime.sh").exists())
        assertTrue(File(fixture.root, "probe-home").readText().startsWith(fixture.temp.absolutePath))
        assertTrue(fixture.temp.listFiles()!!.isEmpty())
    }

    @Test fun `legacy running health offers process verified stop without claiming a managed owner`() {
        val fixture = fixture()
        fixture.legacy("1.19.3\n")
        val snapshot = fixture.discover()
        val health = parseLocalHealth(json, """{"healthy":true,"version":"1.19.3"}""")
        assertEquals(LocalRuntimeRecovery.RUNNING, localRuntimeRecovery(snapshot, health))
        val state = LocalRuntimeControlState(installed = snapshot.installation, runningVersion = health.version)
        assertFalse(state.canStart)
        assertTrue(state.canStop)
        assertNull(snapshot.ownedProcess)
        fixture.assertPreserved()
    }

    @Test fun `proot distro five container layout preserves and recognizes legacy OpenCode`() {
        val fixture = fixture()
        fixture.legacy("1.18.4\n")
        assertTrue(fixture.rootfs.delete())
        File(fixture.prefix, "var/lib/proot-distro/containers/opencode-debian/rootfs").mkdirs()
        val snapshot = fixture.discover()
        assertEquals("1.18.4", snapshot.installation.version)
        assertEquals(LocalRuntimePresence.PRESENT, snapshot.installation.presence)
        assertFalse(snapshot.installation.controllerReady)
        fixture.assertPreserved()
    }

    @Test fun `incomplete modern container is not a missing environment`() {
        val fixture = fixture()
        File(fixture.home, "opencode-local/start.sh").delete()
        File(fixture.prefix, "var/lib/proot-distro/containers/opencode-debian").mkdirs()
        val snapshot = fixture.discover()
        assertEquals(LocalRuntimePresence.PRESENT, snapshot.installation.presence)
        assertFalse(LocalRuntimeControlState(installed = snapshot.installation).allows(LocalRuntimeMaintenance.INSTALL))
    }

    @Test fun `new managed status path retains protocol and only proven stopped owner state permits start`() {
        val fixture = fixture()
        val control = File(fixture.home, "opencode-local/runtime.sh")
        control.writeText("""
            #!/bin/bash
            [[ "${'$'}*" == 'status --json' ]] || exit 99
            printf '%s\n' '{"schemaVersion":1,"installed":true,"source":"managed","integrity":"ok","version":"2.2.5","channel":"v2","busy":false,"running":"stopped"}'
        """.trimIndent())
        val snapshot = fixture.discover()
        assertTrue(snapshot.installation.controllerReady)
        assertEquals(LocalRuntimeRecovery.STOPPED, localRuntimeRecovery(snapshot, LocalHealthObservation(false)))
        val state = LocalRuntimeControlState(LocalServerChannel.V2, snapshot.installation, processState = snapshot.runningState)
        assertTrue(state.canStart)
        assertFalse(state.copy(processState = "unknown").canStart)
        assertFalse(state.usesLegacyControl)
        fixture.assertPreserved()
    }

    @Test fun `truly absent runtime offers install but partial rootfs never does`() {
        val fixture = fixture()
        File(fixture.home, "opencode-local/start.sh").delete()
        val missing = fixture.discover()
        assertEquals(LocalRuntimePresence.MISSING, missing.installation.presence)
        assertEquals(LocalRuntimeRecovery.MISSING, localRuntimeRecovery(missing, LocalHealthObservation(false)))
        assertTrue(LocalRuntimeControlState(installed = missing.installation).allows(LocalRuntimeMaintenance.INSTALL))
        fixture.rootfs.mkdirs()
        val partial = fixture.discover()
        assertEquals(LocalRuntimePresence.PRESENT, partial.installation.presence)
        assertNull(partial.installation.channel)
        assertFalse(LocalRuntimeControlState(installed = partial.installation).allows(LocalRuntimeMaintenance.INSTALL))
    }

    @Test fun `unknown wrong major and multiline binary versions never fall through to another executable`() {
        for (version in listOf("3.0.0\n", "1.19.3\n2.2.5\n", "2.2.5; touch DO_NOT_CREATE\n", "1.19.3-beta\n")) {
            val fixture = fixture()
            fixture.legacy(version)
            fixture.binary(".local/bin/opencode", "2.2.5\n")
            val snapshot = fixture.discover()
            assertNull(snapshot.installation.channel)
            assertEquals(LocalRuntimePresence.PRESENT, snapshot.installation.presence)
            assertFalse(LocalRuntimeControlState(installed = snapshot.installation).allows(LocalRuntimeMaintenance.INSTALL))
            assertFalse(File(fixture.root, "DO_NOT_CREATE").exists())
            fixture.assertPreserved()
        }
    }

    @Test fun `failed proot version timeout or failed new status never report missing`() {
        for (body in listOf("exit 126", "sleep 2; printf '1.19.3\\n'")) {
            val fixture = fixture()
            fixture.legacy("1.19.3\n")
            File(fixture.guest, ".opencode/bin/opencode").writeText("#!/bin/bash\n$body\n")
            val snapshot = fixture.discover()
            assertNull(snapshot.installation.channel)
            assertEquals(LocalRuntimePresence.PRESENT, snapshot.installation.presence)
            assertFalse(LocalRuntimeControlState(installed = snapshot.installation).allows(LocalRuntimeMaintenance.INSTALL))
        }
        val fixture = fixture()
        fixture.legacy("1.19.3\n")
        File(fixture.home, "opencode-local/runtime.sh").writeText("exit 126\n")
        val result = fixture.execute()
        assertNotEquals(0, result.first)
        assertTrue(result.second.isBlank())
        assertEquals(LocalRuntimeRecovery.UNAVAILABLE, localRuntimeRecovery(null, LocalHealthObservation(false)))
        assertFalse(LocalRuntimeControlState().allows(LocalRuntimeMaintenance.INSTALL))
    }

    private fun fixture(): Fixture {
        val root = temporary.newFolder()
        val fixture = Fixture(root)
        listOf(fixture.home, fixture.guest, fixture.bin, fixture.temp, File(fixture.home, "opencode-local"), fixture.prefix).forEach { it.mkdirs() }
        for (name in listOf("setup", "start", "stop", "status")) {
            File(fixture.home, "opencode-local/$name.sh").writeText("#!/bin/bash\ntouch \"${'$'}FIXTURE/forbidden\"; exit 99\n")
        }
        File(fixture.home, "opencode-local/start.sh").setExecutable(true)
        File(fixture.home, "opencode-local/status.sh").apply {
            writeText("#!/bin/bash\nprintf 'stopped\\n'\n")
            setExecutable(true)
        }
        for (name in listOf("curl", "apt-get", "pkill")) {
            File(fixture.bin, name).apply {
                writeText("#!/bin/bash\ntouch \"${'$'}FIXTURE/forbidden\"; exit 99\n")
                setExecutable(true)
            }
        }
        File(fixture.bin, "timeout").apply {
            writeText("#!/bin/bash\nshift; exec /usr/bin/timeout 0.2 \"${'$'}@\"\n")
            setExecutable(true)
        }
        File(fixture.bin, "proot-distro").apply {
            writeText("""
                #!/bin/bash
                set -eu
                [[ "${'$'}1" == login && "${'$'}2" == opencode-debian && "${'$'}3" == -- ]] || exit 98
                code="${'$'}{@: -1}"
                code="${'$'}{code//\/root\//${'$'}GUEST/}"
                code="${'$'}{code//\/usr\/local\/bin\/opencode/${'$'}GUEST/local-opencode}"
                exec /bin/bash --noprofile --norc -c "${'$'}code"
            """.trimIndent())
            setExecutable(true)
        }
        return fixture
    }

    private inner class Fixture(val root: File) {
        val home = File(root, "home ' with spaces")
        val guest = File(root, "guest")
        val bin = File(root, "bin")
        val temp = File(root, "tmp")
        val prefix = File(root, "prefix")
        val rootfs = File(prefix, "var/lib/proot-distro/installed-rootfs/opencode-debian")

        fun legacy(version: String) {
            rootfs.mkdirs()
            binary(".opencode/bin/opencode", version)
            File(guest, "auth.json").writeText("original credentials sentinel")
            File(guest, "project.txt").writeText("original project sentinel")
        }

        fun binary(path: String, version: String) {
            File(guest, path).apply {
                parentFile!!.mkdirs()
                writeText("#!/bin/bash\n[[ \"${'$'}1\" == --version ]] || { touch \"${'$'}FIXTURE/forbidden\"; exit 99; }\n" +
                    "printf '%s' \"${'$'}HOME\" >\"${'$'}FIXTURE/probe-home\"\nprintf '%s' ${LocalRuntimeCommands.quote(version)}\n")
                setExecutable(true)
            }
        }

        fun execute(): Pair<Int, String> {
            val builder = ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-c", LocalRuntimeCommands.discoveryScript())
                .directory(root).redirectErrorStream(true)
            builder.environment().putAll(mapOf("HOME" to home.path, "PREFIX" to prefix.path, "GUEST" to guest.path,
                "FIXTURE" to root.path, "PATH" to "${bin.path}:/usr/bin:/bin", "TMPDIR" to temp.path))
            val process = builder.start()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("Discovery fixture did not honor bounded execution")
            }
            return process.exitValue() to process.inputStream.bufferedReader().readText()
        }

        fun discover(): LocalRuntimeSnapshot {
            val (exit, output) = execute()
            assertEquals(output, 0, exit)
            return parseLocalRuntimeSnapshot(json, output)
        }

        fun assertPreserved() {
            assertFalse(File(root, "forbidden").exists())
            assertTrue(File(home, "opencode-local/setup.sh").readText().contains("forbidden"))
            if (File(guest, "auth.json").exists()) {
                assertEquals("original credentials sentinel", File(guest, "auth.json").readText())
                assertEquals("original project sentinel", File(guest, "project.txt").readText())
            }
        }
    }
}

package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Real local processes; only the proot boundary and official curl installers are offline fixtures. */
class LocalRuntimeLegacyUpdateTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun bothChannelsUseOnlyTheirOfficialInstallerWithoutCustomReplacementOrPreview() {
        val v1 = LocalRuntimeLegacyUpdate.command(LocalServerChannel.V1, "1.19.5")
        val v2 = LocalRuntimeLegacyUpdate.command(LocalServerChannel.V2, "2.2.7")
        val upgrade = LocalRuntimeLegacyUpdate.command(LocalServerChannel.V1, "1.19.5", upgradeToV2 = true)
        assertTrue(v1.contains("https://opencode.ai/install"))
        assertFalse(v1.contains("https://opencode.ai/v2/install"))
        assertTrue(v2.contains("https://opencode.ai/v2/install"))
        assertTrue(upgrade.contains("https://opencode.ai/v2/install"))
        for (script in listOf(v1, v2, upgrade)) {
            assertTrue(script.contains("bash -s -- --no-modify-path"))
            assertTrue(script.contains("export HOME=/root"))
            for (removed in listOf("npm install", "registry.npmjs.org", "official-install.sh",
                "mktemp", "rollback", "mv ", "cp ", "kill ", "--bind", "XDG_")) {
                assertFalse("The wrapper must not contain $removed", script.contains(removed))
            }
        }
    }

    @Test fun sameMajorUpdateUsesRealHomeAndPreservesServersProfileAndLegacyLaunchers() {
        Fixture(symlink = true).use { f ->
            val preserved = f.preserved()
            val server = f.start()
            val otherPort = ServerSocket(0).use { it.localPort }
            val other = f.start(otherPort)
            val result = f.update()
            assertEquals("updated", result["result"]?.jsonPrimitive?.content)
            assertEquals("1.19.5", result["version"]?.jsonPrimitive?.content)
            assertEquals("1.19.5", f.version())
            assertTrue(server.isAlive)
            assertTrue(other.isAlive)
            assertTrue(f.healthy())
            assertTrue(f.healthy(otherPort))
            assertEquals(preserved, f.preserved())
            assertEquals(listOf(f.guest.path), f.installerHomes())
            assertFalse(File(f.root, "config-accessed").exists())
            f.assertNoCustomInstallation()
            f.stop(server)
            assertTrue(f.startFromOldScript().isAlive)
            assertEquals(preserved, f.preserved())
        }
    }

    @Test fun oneWayUpgradeKeepsTheRealProfileAndUsesNewVersionOnlyAfterExplicitRestart() {
        Fixture(installedVersion = "1.19.5", candidateVersion = "2.2.7",
            upgradeToV2 = true, symlink = true).use { f ->
            val preserved = f.preserved()
            val original = f.start()
            val result = f.update()
            assertEquals("updated", result["result"]?.jsonPrimitive?.content)
            assertEquals("2.2.7", result["version"]?.jsonPrimitive?.content)
            assertTrue(original.isAlive)
            assertTrue(f.healthy())
            assertEquals(preserved, f.preserved())
            assertEquals(listOf(f.guest.path), f.installerHomes())
            assertEquals("https://opencode.ai/v2/install\n", f.requests.readText())
            f.stop(original)
            val current = f.startFromCurrentClient("2.2.7")
            assertTrue(current.isAlive)
            assertEquals(preserved, f.preserved())
            f.stopCurrentClient()
            assertTrue(current.waitFor(5, TimeUnit.SECONDS))
            assertTrue(f.startFromOldScript().isAlive)
            assertEquals("2.2.7", f.version())
            f.assertNoCustomInstallation()
        }
    }

    @Test fun scriptAndPackageDownloadFailuresPreserveExistingBinaryAndRunningServer() {
        for (failure in listOf("script", "package")) Fixture().use { f ->
            val original = f.binary.readBytes()
            val preserved = f.preserved()
            val server = f.start()
            assertEquals("download", f.update(mapOf("FAIL_DOWNLOAD" to failure))["reason"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            assertTrue(f.healthy())
            assertEquals(preserved, f.preserved())
            assertEquals("updated", f.update()["result"]?.jsonPrimitive?.content)
            assertTrue(server.isAlive)
            f.assertNoCustomInstallation()
        }
    }

    @Test fun invalidInstallerFailsWithoutClaimingSuccessOrReplacingBinary() {
        Fixture().use { f ->
            val original = f.binary.readBytes()
            val server = f.start()
            assertEquals("download", f.update(mapOf("INVALID_INSTALLER" to "1"))["reason"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            assertTrue(f.healthy())
        }
    }

    @Test fun wrongInstalledMajorIsReportedWithoutCustomRollbackOrServerStop() {
        Fixture(candidateVersion = "2.2.7").use { f ->
            val preserved = f.preserved()
            val server = f.start()
            assertEquals("verify", f.update()["reason"]?.jsonPrimitive?.content)
            assertEquals("2.2.7", f.version())
            assertTrue(server.isAlive)
            assertTrue(f.healthy())
            assertEquals(preserved, f.preserved())
            f.assertNoCustomInstallation()
        }
    }

    @Test fun failedPostInstallProbeDoesNotUndoTheOfficialInstallerOrStopTheRunningServer() {
        Fixture(installedVersion = "1.19.5", candidateVersion = "2.2.7",
            upgradeToV2 = true, brokenAfterReplacement = true).use { f ->
            val original = f.binary.readBytes()
            val preserved = f.preserved()
            val server = f.start()
            assertEquals("verify", f.update()["reason"]?.jsonPrimitive?.content)
            assertFalse(original.contentEquals(f.binary.readBytes()))
            assertTrue(server.isAlive)
            assertTrue(f.healthy())
            assertEquals(preserved, f.preserved())
            f.assertNoCustomInstallation()
        }
    }

    @Test fun alreadyCurrentVersionIsDecidedByOfficialInstallerAndReportedUnchanged() {
        Fixture(installedVersion = "1.19.5").use { f ->
            val original = f.binary.readBytes()
            val server = f.start()
            assertEquals("unchanged", f.update()["result"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            assertEquals("https://opencode.ai/install\n", f.requests.readText())
            assertEquals(listOf(f.guest.path), f.installerHomes())
        }
    }

    @Test fun sameMajorV2UpdateUsesItsOwnOfficialInstaller() {
        Fixture(installedVersion = "2.2.5", candidateVersion = "2.2.8",
            channel = LocalServerChannel.V2).use { f ->
            assertEquals("2.2.8", f.update()["version"]?.jsonPrimitive?.content)
            assertEquals("2.2.8", f.version())
            assertEquals("https://opencode.ai/v2/install\n", f.requests.readText())
        }
    }

    @Test fun changedInstallationAndNewControllerAreRejectedBeforeDownloading() {
        Fixture().use { f ->
            val original = f.binary.readBytes()
            val server = f.start()
            assertEquals("changed", f.update(expected = "1.18.3")["reason"]?.jsonPrimitive?.content)
            File(f.home, "opencode-local/runtime.sh").writeText("controller sentinel")
            assertEquals("changed", f.update()["reason"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            assertFalse(f.requests.exists())
        }
    }

    @Test fun danglingManagedPointerIsAlsoRejectedBeforeDownloading() {
        Fixture().use { f ->
            java.nio.file.Files.createSymbolicLink(File(f.home, "opencode-local/active").toPath(),
                File(f.root, "missing-release").toPath())
            assertEquals("changed", f.update()["reason"]?.jsonPrimitive?.content)
            assertFalse(f.requests.exists())
        }
    }

    @Test fun concurrentUpdatesAreRejectedWhileTheOfficialInstallerRuns() {
        Fixture().use { f ->
            val server = f.start()
            val first = f.spawn(f.script(), mapOf("HOLD_SCRIPT" to "1"))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!File(f.root, "held").exists() && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(File(f.root, "held").exists())
            assertEquals("busy", f.update()["reason"]?.jsonPrimitive?.content)
            File(f.root, "release").writeText("continue")
            assertEquals("updated", f.finish(first)["result"]?.jsonPrimitive?.content)
            assertTrue(server.isAlive)
            assertTrue(f.healthy())
            assertEquals(1, f.requests.readLines().size)
        }
    }

    @Test fun invalidExpectedVersionsAndReverseMajorUpgradeCannotGenerateCommands() {
        for (version in listOf("1.2.3; touch /tmp/unwanted", "1.2.3-beta", "1.02.3", "3.1.0")) {
            assertThrows(IllegalArgumentException::class.java) {
                LocalRuntimeLegacyUpdate.command(LocalServerChannel.V1, version)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalRuntimeLegacyUpdate.command(LocalServerChannel.V1, "2.2.7")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalRuntimeLegacyUpdate.command(LocalServerChannel.V2, "2.2.7", upgradeToV2 = true)
        }
    }

    private inner class Fixture(
        private val installedVersion: String = "1.18.4",
        candidateVersion: String = "1.19.5",
        private val channel: LocalServerChannel = LocalServerChannel.V1,
        private val upgradeToV2: Boolean = false,
        symlink: Boolean = false,
        brokenAfterReplacement: Boolean = false,
    ) : AutoCloseable {
        val root = temporary.newFolder()
        val home = File(root, "home").apply { mkdirs() }
        private val prefix = File(root, "prefix")
        val guest = File(prefix, "var/lib/proot-distro/containers/opencode-debian/rootfs/root").apply { mkdirs() }
        private val bin = File(root, "bin").apply { mkdirs() }
        val binary = File(guest, ".opencode/bin/opencode").apply { parentFile!!.mkdirs() }
        private val target = if (symlink) File(guest, "original/opencode").apply { parentFile!!.mkdirs() } else binary
        val requests = File(root, "requests")
        val port = ServerSocket(0).use { it.localPort }
        private val tasks = mutableListOf<Pair<Process, File>>()

        init {
            compile(target, installedVersion)
            if (symlink) java.nio.file.Files.createSymbolicLink(binary.toPath(), target.toPath())
            val candidate = File(root, "candidate/opencode").apply { parentFile!!.mkdirs() }
            compile(candidate, candidateVersion, brokenAfterReplacement)
            File(root, "official-installer.sh").writeText("""
                #!/bin/bash
                set -euo pipefail
                echo "Official installer fixture output"
                echo "Official installer fixture diagnostic" >&2
                [[ "${'$'}*" == "--no-modify-path" ]] || exit 3
                printf '%s\n' "${'$'}HOME" >>"${'$'}FIXTURE/installer-homes"
                [[ "${'$'}{FAIL_DOWNLOAD:-}" != package ]] || exit 4
                installed=${'$'}("${'$'}HOME/.opencode/bin/opencode" --version)
                [[ "${'$'}installed" != "$candidateVersion" ]] || exit 0
                # Replacement policy belongs entirely to this offline official-installer fixture.
                # It replaces the directory entry, allowing an existing server process to continue.
                cp "${'$'}FIXTURE/candidate/opencode" "${'$'}HOME/.opencode/bin/opencode.official"
                chmod 700 "${'$'}HOME/.opencode/bin/opencode.official"
                mv -f "${'$'}HOME/.opencode/bin/opencode.official" "${'$'}HOME/.opencode/bin/opencode"
            """.trimIndent() + "\n")
            executable("uname", "#!/bin/bash\nprintf 'aarch64\\n'")
            executable("proot-distro", """
                #!/usr/bin/python3
                import os, sys
                args = sys.argv[1:]
                i = args.index('-c')
                code = args[i + 1].replace('/root', os.environ['GUEST'])
                code = code.replace('/usr/local/bin/opencode', os.environ['GUEST'] + '/local-opencode')
                # Every fixture curl stays offline even when production sets the guest PATH.
                code = code.replace('export PATH="', 'export PATH="' + os.environ['FIXTURE'] + '/bin:')
                os.execv('/bin/bash', ['bash', '--noprofile', '--norc', '-c', code] + args[i + 2:])
            """)
            executable("curl", """
                #!/usr/bin/python3
                import os, sys, time
                from pathlib import Path
                root = Path(os.environ['FIXTURE'])
                args = sys.argv[1:]
                urls = [url for url in args if url.startswith('https://')]
                if len(urls) != 1 or urls[0] not in (
                    'https://opencode.ai/install', 'https://opencode.ai/v2/install'):
                    sys.exit(22)
                with (root / 'requests').open('a') as log: log.write(urls[0] + '\n')
                if os.environ.get('FAIL_DOWNLOAD') == 'script': sys.exit(22)
                if os.environ.get('HOLD_SCRIPT') == '1':
                    (root / 'held').touch()
                    deadline = time.monotonic() + 10
                    while not (root / 'release').exists() and time.monotonic() < deadline: time.sleep(.02)
                if os.environ.get('INVALID_INSTALLER') == '1':
                    sys.stdout.write('#!/bin/bash\nthis is invalid syntax (()\n')
                else:
                    sys.stdout.write((root / 'official-installer.sh').read_text())
            """)
            File(home, "opencode-local").mkdirs()
            File(home, "opencode-local/start.sh").writeText("#!/bin/bash\nexec " +
                LocalRuntimeCommands.quote(binary.path) + " serve --hostname 127.0.0.1 --port $port\n")
            File(home, "opencode-local/stop.sh").writeText("old stop script sentinel")
            File(home, "opencode-local/env").writeText("existing launch configuration sentinel")
            File(guest, "auth.json").writeText("authentication sentinel")
            File(guest, "project.txt").writeText("project sentinel")
        }

        private fun compile(output: File, version: String, brokenAfterReplacement: Boolean = false) {
            val source = File(root, "server-${System.nanoTime()}.c")
            source.writeText("""
                #include <arpa/inet.h>
                #include <signal.h>
                #include <stdio.h>
                #include <stdlib.h>
                #include <string.h>
                #include <sys/socket.h>
                #include <unistd.h>
                int main(int argc, char **argv) {
                    if (argc == 2 && !strcmp(argv[1], "--version")) {
                        const char *fixture = getenv("FIXTURE");
                        if (fixture && (getenv("OPENCODE_CONFIG") || getenv("OPENCODE_CONFIG_DIR") ||
                            getenv("OPENCODE_CONFIG_CONTENT") || getenv("OPENCODE_BIN_PATH") || getenv("OPENCODE_TEST_HOME"))) {
                            char marker[4096]; snprintf(marker, sizeof marker, "%s/config-accessed", fixture);
                            FILE *file = fopen(marker, "w"); if (file) fclose(file);
                            return 8;
                        }
                        if (${if (brokenAfterReplacement) 1 else 0} && strstr(argv[0], "/.opencode/bin/opencode")) return 7;
                        puts("$version"); return 0;
                    }
                    int port = 0;
                    for (int i = 1; i + 1 < argc; ++i) if (!strcmp(argv[i], "--port")) port = atoi(argv[++i]);
                    int s = socket(AF_INET, SOCK_STREAM, 0), yes = 1;
                    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
                    struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(port), .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
                    if (bind(s, (void *)&a, sizeof a) || listen(s, 8)) return 1;
                    signal(SIGPIPE, SIG_IGN);
                    const char response[] = "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nConnection: close\r\n\r\n1";
                    for (;;) { int c = accept(s, 0, 0); if (c < 0) continue; char request[4096]; read(c, request, sizeof request); write(c, response, sizeof response - 1); close(c); }
                }
            """.trimIndent())
            val compiler = ProcessBuilder("gcc", "-static", source.path, "-o", output.path).redirectErrorStream(true).start()
            val log = compiler.inputStream.bufferedReader().readText()
            assertTrue(compiler.waitFor(15, TimeUnit.SECONDS))
            assertEquals(log, 0, compiler.exitValue())
        }

        private fun executable(name: String, content: String) {
            File(bin, name).apply { writeText(content.trimIndent() + "\n"); setExecutable(true) }
        }
        fun script(expected: String = installedVersion) =
            LocalRuntimeLegacyUpdate.command(channel, expected, upgradeToV2 = upgradeToV2)
        fun spawn(script: String, extra: Map<String, String> = emptyMap()): Pair<Process, File> {
            val log = File(root, "task-${tasks.size}.log")
            val builder = ProcessBuilder("bash", "--noprofile", "--norc", "-c", script)
            builder.environment().putAll(mapOf("HOME" to home.path, "PREFIX" to prefix.path, "GUEST" to guest.path,
                "FIXTURE" to root.path, "OPENCODE_CONFIG" to "must not load",
                "OPENCODE_CONFIG_DIR" to "must not load", "OPENCODE_CONFIG_CONTENT" to "must not load",
                "OPENCODE_BIN_PATH" to "must not use", "OPENCODE_TEST_HOME" to "must not use",
                "TMPDIR" to File(root, "tmp").apply { mkdirs() }.path, "PATH" to "${bin.path}:/usr/bin:/bin") + extra)
            return (builder.redirectErrorStream(true).redirectOutput(log).start() to log).also { tasks += it }
        }
        fun finish(task: Pair<Process, File>): JsonObject {
            assertTrue("Update timeout: " + task.second.readText(), task.first.waitFor(45, TimeUnit.SECONDS))
            val output = task.second.readText().trim()
            assertEquals(output, 0, task.first.exitValue())
            return Json.parseToJsonElement(output).jsonObject
        }
        fun update(extra: Map<String, String> = emptyMap(), expected: String = installedVersion) =
            finish(spawn(script(expected), extra))
        fun version(): String {
            val process = ProcessBuilder(binary.path, "--version").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText().trim()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(output, 0, process.exitValue())
            return output
        }
        fun installerHomes() = File(root, "installer-homes").readLines()
        fun assertNoCustomInstallation() {
            for (path in listOf("runtime.sh", "active", "previous", "releases")) {
                assertFalse(File(home, "opencode-local/$path").exists())
            }
        }
        fun start(otherPort: Int = port): Process {
            val task = spawn("exec " + LocalRuntimeCommands.quote(binary.path) + " serve --hostname 127.0.0.1 --port $otherPort")
            awaitHealth(otherPort)
            return task.first
        }
        fun stop(process: Process) {
            process.destroy()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        }
        fun startFromOldScript(): Process {
            val task = spawn("exec bash " + LocalRuntimeCommands.quote(File(home, "opencode-local/start.sh").path))
            awaitHealth()
            return task.first
        }
        fun startFromCurrentClient(version: String): Process {
            val configuration = LocalRuntimeLaunchConfiguration(LocalServerChannel.V2, false, "", "localhost,127.0.0.1",
                false, "opencode", "fixture-password", true, 10)
            val task = spawn(LocalRuntimeLegacy.start(version, configuration, port))
            awaitHealth()
            return task.first
        }
        fun stopCurrentClient() {
            val task = spawn(LocalRuntimeLegacy.process(stop = true, port = port))
            assertTrue(task.first.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, task.first.exitValue())
            assertEquals("stopped", task.second.readText().trim())
        }
        fun healthy(port: Int = this.port): Boolean = try {
            val connection = URL("http://127.0.0.1:$port/global/health").openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
            connection.connectTimeout = 200; connection.readTimeout = 200
            try { connection.inputStream.use { it.read() }; connection.responseCode == 200 } finally { connection.disconnect() }
        } catch (_: Exception) { false }
        private fun awaitHealth(port: Int = this.port) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!healthy(port) && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue("Native server must actually serve HTTP", healthy(port))
        }
        fun preserved(): Map<String, List<Byte>> = listOf(File(home, "opencode-local/start.sh"),
            File(home, "opencode-local/stop.sh"), File(home, "opencode-local/env"),
            File(guest, "auth.json"), File(guest, "project.txt")).associate { file ->
            file.path to MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
        }
        override fun close() {
            tasks.asReversed().forEach { (process, _) -> if (process.isAlive) {
                @Suppress("UNCHECKED_CAST")
                val descendants = Process::class.java.getMethod("descendants").invoke(process) as java.util.stream.Stream<Any>
                descendants.use { children -> children.forEach { child ->
                    Class.forName("java.lang.ProcessHandle").getMethod("destroy").invoke(child)
                } }
                process.destroy()
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            } }
        }
    }
}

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

/** Native processes and atomic file replacements; official curl installers are offline fixtures. */
class LocalRuntimeLegacyUpdateTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun bothChannelsUseOfficialInstallersWithoutNpmOrRegistryBootstrapping() {
        val v1 = LocalRuntimeLegacyUpdate.command(LocalServerChannel.V1, "1.19.5", verifyOnly = true)
        val v2 = LocalRuntimeLegacyUpdate.command(LocalServerChannel.V2, "2.2.7", verifyOnly = true)
        assertTrue(v1.contains("guest install 'https://opencode.ai/install'"))
        assertFalse(v1.contains("guest install 'https://opencode.ai/v2/install'"))
        assertTrue(v2.contains("guest install 'https://opencode.ai/v2/install'"))
        for (script in listOf(v1, v2)) {
            assertFalse(script.contains("npm install"))
            assertFalse(script.contains("registry.npmjs.org"))
            assertTrue(script.contains("--no-modify-path"))
            assertTrue(script.contains("official-install.sh"))
        }
    }

    @Test fun legacyUpdatePreservesDataSymlinksOldClientAndAnotherRunningPort() {
        Fixture(symlink = true).use { f ->
            val data = f.preserved()
            val server = f.start()
            val otherPort = ServerSocket(0).use { it.localPort }
            val other = f.start(otherPort)
            val result = f.update()
            assertEquals("updated", result["result"]?.jsonPrimitive?.content)
            assertEquals("1.19.5", result["version"]?.jsonPrimitive?.content)
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
            assertTrue(other.isAlive)
            assertTrue(f.healthy(otherPort))
            assertTrue(java.nio.file.Files.isSymbolicLink(f.binary.toPath()))
            assertEquals(data, f.preserved())
            assertEquals("1.19.5", f.version())
            assertFalse(File(f.home, "opencode-local/runtime.sh").exists())
            assertFalse(File(f.root, "archive-escape").exists())
            assertFalse(File(f.root, "profile-accessed").exists())
            val oldClient = f.startFromOldScript()
            assertTrue(oldClient.isAlive)
            assertTrue(f.healthy())
        }
    }

    @Test fun oneWayUpgradePreservesTheExistingProfileAndOnlyStopsItsOwnServerAfterVerification() {
        Fixture(installedVersion = "1.19.5", candidateVersion = "2.2.5", releaseVersion = "2.2.5",
            upgradeToV2 = true, symlink = true).use { f ->
            val data = f.preserved()
            val original = f.binary.readBytes()
            val server = f.start()
            val otherPort = ServerSocket(0).use { it.localPort }
            val other = f.start(otherPort)
            val preview = f.update(verifyOnly = true)
            assertEquals("ready", preview["result"]?.jsonPrimitive?.content)
            assertEquals("2.2.5", preview["version"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            assertEquals("updated", f.update()["result"]?.jsonPrimitive?.content)
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
            assertTrue(other.isAlive)
            assertTrue(f.healthy(otherPort))
            assertEquals(data, f.preserved())
            assertEquals("2.2.5", f.version())
            assertFalse(File(f.home, "opencode-local/runtime.sh").exists())
            assertFalse(File(f.root, "profile-accessed").exists())
            assertTrue(f.startFromOldScript().isAlive)
            assertTrue(f.healthy())
        }
    }

    @Test fun failedV2CandidateNeverMigratesDataAndV2CannotUseTheV1UpgradeCommand() {
        Fixture(candidateVersion = "2.2.5", releaseVersion = "2.2.5",
            upgradeToV2 = true, brokenAfterReplacement = true).use { f ->
            val data = f.preserved()
            val original = f.binary.readBytes()
            f.start()
            assertEquals("verify", f.update()["reason"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertEquals(data, f.preserved())
            assertFalse(File(f.root, "profile-accessed").exists())
            assertTrue(f.startFromOldScript().isAlive)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalRuntimeLegacyUpdate.command(LocalServerChannel.V2, "2.2.5", upgradeToV2 = true)
        }
    }

    @Test fun upgradeTo227ThenCurrentClientLaunchKeepsResolvedBinaryLinksProfileAndOldLauncher() {
        Fixture(installedVersion = "1.19.5", candidateVersion = "2.2.7", releaseVersion = "2.2.7",
            upgradeToV2 = true, symlink = true).use { f ->
            val preserved = f.preserved()
            val originalServer = f.start()
            assertEquals("updated", f.update()["result"]?.jsonPrimitive?.content)
            assertTrue(originalServer.waitFor(5, TimeUnit.SECONDS))
            val binary = f.binary.readBytes()
            val link = java.nio.file.Files.readSymbolicLink(f.binary.toPath())
            val current = f.startFromCurrentClient("2.2.7")
            assertTrue(current.isAlive)
            assertEquals(preserved, f.preserved())
            assertArrayEquals(binary, f.binary.readBytes())
            assertEquals(link, java.nio.file.Files.readSymbolicLink(f.binary.toPath()))
            assertEquals("2.2.7", f.version())
            assertFalse(File(f.home, "opencode-local/runtime.sh").exists())
            f.stopCurrentClient()
            assertTrue(current.waitFor(5, TimeUnit.SECONDS))
            val old = f.startFromOldScript()
            assertTrue(old.isAlive)
            assertArrayEquals(binary, f.binary.readBytes())
            assertEquals(preserved, f.preserved())
        }
    }

    @Test fun downloadFailuresLeaveTheWorkingServerAndBinaryUntouched() {
        for (failure in listOf("metadata", "archive")) Fixture().use { f ->
            val original = f.binary.readBytes()
            val data = f.preserved()
            val server = f.start()
            assertEquals("download", f.update(mapOf("FAIL_DOWNLOAD" to failure))["reason"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            assertTrue(f.healthy())
            assertEquals(data, f.preserved())
            assertEquals("updated", f.update()["result"]?.jsonPrimitive?.content)
        }
    }

    @Test fun wrongChecksumOrCandidateVersionCannotStopOrReplaceTheExistingServer() {
        for (failure in listOf("checksum", "version")) Fixture(candidateVersion = if (failure == "version") "2.2.6" else "1.19.5").use { f ->
            val original = f.binary.readBytes()
            val server = f.start()
            val result = f.update(if (failure == "checksum") mapOf("CORRUPT_ARCHIVE" to "1") else emptyMap())
            assertEquals(if (failure == "checksum") "download" else "verify",
                result["reason"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            assertTrue(f.healthy())
        }
    }

    @Test fun alreadyCurrentAndNewerLocalVersionsDoNotDownloadOrStop() {
        for (version in listOf("1.19.5", "1.20.0")) Fixture(installedVersion = version).use { f ->
            val server = f.start()
            val original = f.binary.readBytes()
            assertEquals("unchanged", f.update()["result"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            assertEquals(1, f.requests.readLines().size)
        }
    }

    @Test fun latestStableResolutionStaysInsideV1OrV2() {
        Fixture().use { f ->
            assertEquals("1.19.5", f.update()["version"]?.jsonPrimitive?.content)
            assertEquals("https://opencode.ai/install\n", f.requests.readText())
        }
        Fixture(installedVersion = "2.2.5", candidateVersion = "2.2.6", releaseVersion = "2.2.6", channel = LocalServerChannel.V2).use { f ->
            assertEquals("2.2.6", f.update()["version"]?.jsonPrimitive?.content)
            assertEquals("2.2.6", f.version())
            assertTrue(f.requests.readText().contains("https://opencode.ai/v2/install"))
            assertFalse(f.requests.readText().contains("/opencode-ai"))
        }
    }

    @Test fun changedInstallationAndNewControllerCannotBeOverwritten() {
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

    @Test fun binaryChangeDuringDownloadCannotBeOverwritten() {
        Fixture().use { f ->
            val external = File(f.root, "external-opencode")
            f.compile(external, "1.18.5")
            val server = f.start()
            assertEquals("verify", f.update(mapOf("REPLACE_DURING_DOWNLOAD" to external.path))["reason"]?.jsonPrimitive?.content)
            assertEquals("1.18.5", f.version())
            assertTrue(server.isAlive)
            assertTrue(f.healthy())
        }
    }

    @Test fun failedPostReplacementProbeRestoresThePreviousBinary() {
        Fixture(brokenAfterReplacement = true).use { f ->
            val original = f.binary.readBytes()
            val data = f.preserved()
            val server = f.start()
            assertEquals("verify", f.update()["reason"]?.jsonPrimitive?.content)
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
            assertArrayEquals(original, f.binary.readBytes())
            assertEquals(data, f.preserved())
            assertEquals("1.18.4", f.version())
            f.startFromOldScript()
            assertTrue(f.healthy())
        }
    }

    @Test fun verificationOnlyNeverStopsOrReplacesAndConcurrentUpdatesAreRejected() {
        Fixture().use { f ->
            val server = f.start()
            val original = f.binary.readBytes()
            assertEquals("ready", f.update(verifyOnly = true)["result"]?.jsonPrimitive?.content)
            assertArrayEquals(original, f.binary.readBytes())
            assertTrue(server.isAlive)
            val first = f.spawn(f.script(), mapOf("HOLD_METADATA" to "1"))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!File(f.root, "held").exists() && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(File(f.root, "held").exists())
            assertEquals("busy", f.update()["reason"]?.jsonPrimitive?.content)
            File(f.root, "release").writeText("continue")
            assertEquals("updated", f.finish(first)["result"]?.jsonPrimitive?.content)
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
        }
    }

    private inner class Fixture(
        private val installedVersion: String = "1.18.4",
        candidateVersion: String = "1.19.5",
        private val releaseVersion: String = "1.19.5",
        private val channel: LocalServerChannel = LocalServerChannel.V1,
        private val upgradeToV2: Boolean = false,
        symlink: Boolean = false,
        brokenAfterReplacement: Boolean = false,
    ) : AutoCloseable {
        val root = temporary.newFolder()
        val home = File(root, "home").apply { mkdirs() }
        private val prefix = File(root, "prefix")
        private val guest = File(prefix, "var/lib/proot-distro/containers/opencode-debian/rootfs/root").apply { mkdirs() }
        private val bin = File(root, "bin").apply { mkdirs() }
        val binary = File(guest, ".opencode/bin/opencode").apply { parentFile!!.mkdirs() }
        private val target = if (symlink) File(guest, "original/opencode").apply { parentFile!!.mkdirs() } else binary
        val requests = File(root, "requests")
        val port = ServerSocket(0).use { it.localPort }
        private val tasks = mutableListOf<Pair<Process, File>>()

        private val destination = if (upgradeToV2) LocalServerChannel.V2 else channel
        private val packageName = if (destination == LocalServerChannel.V1) "opencode-ai" else "@opencode/cli"
        private val binaryPackage = if (destination == LocalServerChannel.V1) "opencode-linux-arm64" else "@opencode/cli-linux-arm64"
        init {
            compile(target, installedVersion)
            if (symlink) java.nio.file.Files.createSymbolicLink(binary.toPath(), target.toPath())
            val candidate = File(root, "package/bin/opencode").apply { parentFile!!.mkdirs() }
            compile(candidate, candidateVersion, brokenAfterReplacement)
            val archive = File(root, "package.tgz")
            val pack = ProcessBuilder("python3", "-c", """
                import io, sys, tarfile
                with tarfile.open(sys.argv[2], 'w:gz') as archive:
                    archive.add(sys.argv[1], arcname='package/bin/opencode')
                    entry = tarfile.TarInfo('../../archive-escape')
                    entry.size = 1
                    archive.addfile(entry, io.BytesIO(b'x'))
            """.trimIndent(), candidate.path, archive.path).redirectErrorStream(true).start()
            val packOutput = pack.inputStream.bufferedReader().readText()
            assertTrue(pack.waitFor(10, TimeUnit.SECONDS))
            assertEquals(packOutput, 0, pack.exitValue())
            val integrity = java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-512").digest(archive.readBytes()))
            val versions = listOf("${destination.major}.0.9", "${destination.major}.0.10", releaseVersion,
                "${destination.major}.99.0-beta.1", if (destination == LocalServerChannel.V1) "2.99.0" else "3.99.0")
            File(root, "versions.json").writeText(buildJsonObject {
                putJsonObject("versions") { versions.forEach { version ->
                    putJsonObject(version) { putJsonObject("optionalDependencies") { put(binaryPackage, version) } }
                } }
            }.toString())
            File(root, "package.json").writeText(buildJsonObject {
                put("name", binaryPackage); put("version", releaseVersion)
                putJsonObject("dist") {
                    put("tarball", "https://registry.npmjs.org/$binaryPackage/-/${binaryPackage.substringAfterLast('/')}-$releaseVersion.tgz")
                    put("integrity", "sha512-$integrity")
                }
            }.toString())
            executable("uname", "#!/bin/bash\nprintf 'aarch64\\n'")
            executable("proot-distro", """
                #!/usr/bin/python3
                import os, sys
                args = sys.argv[1:]
                i = args.index('-c')
                code = args[i + 1].replace('/root', os.environ['GUEST'])
                if '--bind' in args:
                    binding = args[args.index('--bind') + 1].split(':')[0]
                    code = code.replace('/oc-remote-update', binding)
                code = code.replace('/usr/local/bin/opencode', os.environ['GUEST'] + '/local-opencode')
                # The production installer isolates PATH; keep fixture-only curl stub reachable.
                code = code.replace('export PATH="/usr/bin:/bin"',
                                    'export PATH="' + os.environ['FIXTURE'] + '/bin:/usr/bin:/bin"')
                os.execv('/bin/bash', ['bash', '--noprofile', '--norc', '-c', code] + args[i + 2:])
            """)
            executable("curl", """
                #!/usr/bin/python3
                import os, shutil, sys, time
                from pathlib import Path
                root = Path(os.environ['FIXTURE'])
                args = sys.argv[1:]
                urls = [url for url in args if url.startswith('https://')]
                if len(urls) != 1 or urls[0] not in (
                    'https://opencode.ai/install', 'https://opencode.ai/v2/install'):
                    sys.exit(22)
                url = urls[0]
                output = args[args.index('-o') + 1]
                with (root / 'requests').open('a') as log: log.write(url + '\n')
                if os.environ.get('FAIL_DOWNLOAD') == 'metadata': sys.exit(22)
                if os.environ.get('HOLD_METADATA') == '1':
                    (root / 'held').touch()
                    deadline = time.monotonic() + 10
                    while not (root / 'release').exists() and time.monotonic() < deadline: time.sleep(.02)
                if os.environ.get('REPLACE_DURING_DOWNLOAD'):
                    replacement = os.environ['TARGET'] + '.external'
                    shutil.copyfile(os.environ['REPLACE_DURING_DOWNLOAD'], replacement)
                    os.chmod(replacement, 0o755)
                    os.replace(replacement, os.environ['TARGET'])
                if os.environ.get('CORRUPT_ARCHIVE') == '1':
                    Path(output).write_text('#!/bin/bash\nthis is invalid syntax (()\n')
                else:
                    Path(output).write_text('\n'.join([
                        '#!/bin/bash',
                        'set -e',
                        'echo "Official installer fixture banner"',
                        '[[ "${'$'}1" == "--no-modify-path" ]] || exit 3',
                        '[[ "${'$'}{FAIL_DOWNLOAD:-}" != "archive" ]] || exit 4',
                        'mkdir -p "${'$'}HOME/.opencode/bin"',
                        'cp "${'$'}FIXTURE/package/bin/opencode" "${'$'}HOME/.opencode/bin/opencode"',
                        'chmod 700 "${'$'}HOME/.opencode/bin/opencode"',
                    ]) + '\n')
            """)
            File(home, "opencode-local").mkdirs()
            File(home, "opencode-local/start.sh").writeText("#!/bin/bash\nexec " +
                LocalRuntimeCommands.quote(binary.path) + " serve --hostname 127.0.0.1 --port $port\n")
            File(home, "opencode-local/stop.sh").writeText("old stop script sentinel")
            File(home, "opencode-local/env").writeText("existing launch configuration sentinel")
            File(guest, "auth.json").writeText("authentication sentinel")
            File(guest, "project.txt").writeText("project sentinel")
        }

        fun compile(output: File, version: String, brokenAfterReplacement: Boolean = false) {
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
                        const char *home = getenv("HOME"), *guest = getenv("GUEST"), *fixture = getenv("FIXTURE");
                        if (fixture && ((home && guest && !strcmp(home, guest)) || getenv("OPENCODE_CONFIG") ||
                            getenv("OPENCODE_CONFIG_DIR") || getenv("OPENCODE_CONFIG_CONTENT"))) {
                            char marker[4096]; snprintf(marker, sizeof marker, "%s/profile-accessed", fixture);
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
        fun script(expected: String = installedVersion, verifyOnly: Boolean = false) =
            LocalRuntimeLegacyUpdate.command(channel, expected, port, verifyOnly, upgradeToV2)
        fun spawn(script: String, extra: Map<String, String> = emptyMap()): Pair<Process, File> {
            val log = File(root, "task-${tasks.size}.log")
            val builder = ProcessBuilder("bash", "--noprofile", "--norc", "-c", script)
            builder.environment().putAll(mapOf("HOME" to home.path, "PREFIX" to prefix.path, "GUEST" to guest.path,
                "FIXTURE" to root.path, "TARGET" to target.path, "PACKAGE_NAME" to packageName,
                "OPENCODE_CONFIG" to "profile must not be loaded",
                "TMPDIR" to File(root, "tmp").apply { mkdirs() }.path, "PATH" to "${bin.path}:/usr/bin:/bin") + extra)
            return (builder.redirectErrorStream(true).redirectOutput(log).start() to log).also { tasks += it }
        }
        fun finish(task: Pair<Process, File>): JsonObject {
            assertTrue("Update timeout: " + task.second.readText(), task.first.waitFor(45, TimeUnit.SECONDS))
            val output = task.second.readText().trim()
            assertEquals(output, 0, task.first.exitValue())
            return Json.parseToJsonElement(output).jsonObject
        }
        fun update(extra: Map<String, String> = emptyMap(), expected: String = installedVersion, verifyOnly: Boolean = false) =
            finish(spawn(script(expected, verifyOnly), extra))
        fun version(): String {
            val process = ProcessBuilder(binary.path, "--version").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText().trim()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(output, 0, process.exitValue())
            return output
        }
        fun start(otherPort: Int = port): Process {
            val task = spawn("exec " + LocalRuntimeCommands.quote(binary.path) + " serve --hostname 127.0.0.1 --port $otherPort")
            awaitHealth(otherPort)
            return task.first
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

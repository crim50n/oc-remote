package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Real shell/process/HTTP checks with isolated proot and CLI fixtures; the published scripts stay unchanged. */
class LocalRuntimeLegacyTest {
    @get:Rule val temporary = TemporaryFolder()
    private val config = LocalRuntimeLaunchConfiguration(LocalServerChannel.V1, false, "", "localhost,127.0.0.1",
        false, "", "", true, 10)


    @Test fun memoryUsageReadsOnlyTheVerifiedServerAndRejectsAmbiguousProcesses() {
        Fixture().use { f ->
            val other = f.manual(otherPort = ServerSocket(0).use { it.localPort }, hold = true)
            fun memory() = f.command(LocalRuntimeLegacy.memoryUsage(f.port)).let {
                assertEquals(it.second, 0, it.first)
                it.second.trim()
            }
            assertEquals("null", memory())
            val server = f.manual()
            f.awaitHealth()
            val pid = Process::class.java.getMethod("pid").invoke(server)
            val expected = File("/proc/$pid/status").readLines().first { it.startsWith("VmRSS:") }
                .split(Regex("\\s+"))[1].toLong() * 1024
            val actual = memory().toLong()
            assertTrue("RSS must belong to this server, allowing small allocator changes",
                kotlin.math.abs(actual - expected) < 1024 * 1024)
            assertTrue(other.isAlive)
            val duplicate = f.manual(hold = true)
            f.awaitProcess("ambiguous")
            assertEquals("null", memory())
            assertTrue(server.isAlive)
            assertTrue(duplicate.isAlive)
            assertFalse(File(f.home, "opencode-local/runtime.sh").exists())
        }
    }

    @Test fun directLegacyStartAndProcessStopPreserveOtherJobsScriptsAndData() {
        Fixture().use { f ->
            val hashes = f.preservedHashes()
            val unrelated = ProcessBuilder("/bin/bash", "-c", "exec -a 'proot-distro login opencode-debian other-job' sleep 60").start()
            try {
                val launch = f.start("first")
                f.awaitHealth()
                assertTrue(launch.isAlive)
                assertEquals("running", f.command("bash \"${'$'}HOME/opencode-local/status.sh\"").second.trim())
                assertEquals("running", f.command(f.process(false)).second.trim())
                val duplicate = f.start("duplicate")
                assertTrue(duplicate.waitFor(5, TimeUnit.SECONDS))
                assertNotEquals(0, duplicate.exitValue())
                assertEquals(0, f.command(f.process(true)).first)
                assertTrue(launch.waitFor(5, TimeUnit.SECONDS))
                assertTrue("Other distro jobs must survive scoped Stop", unrelated.isAlive)
                assertFalse(f.healthy())
                assertEquals(hashes, f.preservedHashes())
                assertFalse(File(f.home, "opencode-local/runtime.sh").exists())
                assertFalse(File(f.root, "forbidden").exists())
                assertFalse("New startup must never invoke the old self-update or repair path", File(f.root, "legacy-refresh").exists())

                // The old client's direct launcher still works in the very same environment.
                val controller = File(f.home, "opencode-local/runtime.sh").apply { writeText("new controller sentinel\n") }
                val newLauncher = File(f.home, "opencode-local/runtime-start.sh").apply { writeText("new launcher sentinel\n") }
                val old = f.spawn("bash \"${'$'}HOME/opencode-local/start.sh\"")
                f.awaitHealth()
                assertTrue(old.isAlive)
                val rejected = f.start("new-client-while-old-running")
                assertTrue(rejected.waitFor(5, TimeUnit.SECONDS))
                assertNotEquals(0, rejected.exitValue())
                assertEquals(hashes, f.preservedHashes())
                assertEquals("new controller sentinel\n", controller.readText())
                assertEquals("new launcher sentinel\n", newLauncher.readText())
                assertEquals("stopped", f.command(f.process(true)).second.trim())
                assertTrue(old.waitFor(5, TimeUnit.SECONDS))
                assertTrue("The old launcher is unchanged", File(f.root, "legacy-refresh").exists())
            } finally { unrelated.destroyForcibly(); unrelated.waitFor() }
        }
    }

    @Test fun wrongVersionOrNewControllerCannotLaunchOrMigrateTheOldEnvironment() {
        Fixture().use { f ->
            val hashes = f.preservedHashes()
            val wrong = f.start("wrong-version", version = "1.19.5")
            assertTrue(wrong.waitFor(5, TimeUnit.SECONDS)); assertNotEquals(0, wrong.exitValue())
            assertFalse(f.healthy())
            val control = File(f.home, "opencode-local/runtime.sh").apply { writeText("exit 99\n") }
            val changed = f.start("controller-appeared")
            assertTrue(changed.waitFor(5, TimeUnit.SECONDS)); assertNotEquals(0, changed.exitValue())
            assertEquals("exit 99\n", control.readText())
            assertEquals(hashes, f.preservedHashes())
            assertFalse(File(f.root, "forbidden").exists())
        }
    }

    @Test fun directLegacyArgumentsPreserveLiteralCredentialsWithoutRunningTheOldLauncher() {
        Fixture().use { f ->
            val password = "literal \"quote\" ${'$'}(touch ${f.root}/forbidden) `touch ${f.root}/forbidden` \\ end"
            val username = "user${'$'}HOME\"name"
            val launch = f.start("quoted", configuration = config.copy(username = username, password = password))
            f.awaitHealth()
            val captured = File(f.root, "credentials").readLines()
            assertEquals(username, captured[0])
            assertEquals(password, captured[1])
            assertFalse(File(f.root, "forbidden").exists())
            assertEquals(0, f.command(f.process(true)).first)
            assertTrue(launch.waitFor(5, TimeUnit.SECONDS))
        }
    }

    @Test fun successfulDispatchCannotConfirmFailedNotStartedWrongVersionOrStaleCommands() = runTest {
        suspend fun verify(exited: Boolean = false, current: Boolean = true, health: LocalHealthObservation) =
            verifyLegacyRuntimeStart("1.18.4", 1200, { current }, { exited }, { health })
        assertEquals(LocalStartOutcome.UNACKNOWLEDGED, verify(exited = true, health = LocalHealthObservation(true, "1.18.4")))
        assertEquals(LocalStartOutcome.TIMEOUT, verify(health = LocalHealthObservation(false)))
        assertEquals(LocalStartOutcome.TIMEOUT, verify(health = LocalHealthObservation(true, "2.2.5")))
        assertEquals(LocalStartOutcome.TIMEOUT, verify(health = LocalHealthObservation(true, "1.19.5")))
        assertEquals(LocalStartOutcome.STALE, verify(current = false, health = LocalHealthObservation(true, "1.18.4")))
        assertEquals(LocalStartOutcome.READY, verify(health = LocalHealthObservation(true, "1.18.4")))
    }

    @Test fun legacyCommandExitBetweenHealthSamplesCannotBecomeReady() = runTest {
        var exited = false
        val outcome = verifyLegacyRuntimeStart("1.18.4", 1200, { true }, { exited }) {
            exited = true
            LocalHealthObservation(true, "1.18.4")
        }
        assertEquals(LocalStartOutcome.UNACKNOWLEDGED, outcome)
    }

    @Test fun unchangedLegacyCommandFailureNeverStartsHttpOrUpgradesTheCli() {
        Fixture().use { f ->
            val hashes = f.preservedHashes()
            val failed = f.start("failed", failServe = true)
            assertTrue(failed.waitFor(5, TimeUnit.SECONDS))
            assertNotEquals(0, failed.exitValue())
            assertFalse(f.healthy())
            assertFalse(File(f.root, "forbidden").exists())
            assertEquals(hashes, f.preservedHashes())
        }
    }

    @Test fun ignoredOldPidRecordsNeverStopAnotherProcess() {
        Fixture().use { f ->
            val unrelated = ProcessBuilder("/bin/bash", "-c", "printf '%s\\n' \"${'$'}${'$'}\"; exec sleep 30").start()
            val pid = unrelated.inputStream.bufferedReader().readLine().toLong()
            try {
                val record = File(f.home, "opencode-local/.ocremote-legacy/stale").apply { parentFile!!.mkdirs() }
                record.writeText("$pid 0\n")
                assertEquals(0, f.command(f.process(true)).first)
                assertTrue(unrelated.isAlive)
                record.writeText("-1 0\n")
                assertEquals(0, f.command(f.process(true)).first)
                assertTrue(unrelated.isAlive)
            } finally { unrelated.destroyForcibly(); unrelated.waitFor() }
        }
    }

    @Test fun serverStartedOutsideTheAppNeedsNoLaunchRecordAndOtherPortSurvives() {
        Fixture().use { f ->
            val otherPort = ServerSocket(0).use { it.localPort }
            val other = f.manual(otherPort)
            f.awaitHealth(otherPort)
            val manual = f.manual()
            f.awaitHealth()
            assertFalse(File(f.home, "opencode-local/.ocremote-legacy").exists())
            assertEquals("running", f.command(f.process(false)).second.trim())
            assertEquals("stopped", f.command(f.process(true)).second.trim())
            assertTrue(manual.waitFor(5, TimeUnit.SECONDS))
            assertTrue(other.isAlive)
            assertTrue(f.healthy(otherPort))
        }
    }

    @Test fun actualProotLoaderIsIdentifiedWithoutStoppingOtherPortsOrContainers() {
        val proot = System.getenv("OC_REMOTE_TEST_PROOT")?.let(::File)
        org.junit.Assume.assumeTrue("Set OC_REMOTE_TEST_PROOT for the Linux PRoot integration check", proot?.canExecute() == true)
        Fixture().use { f ->
            f.useNativeProot(proot!!)
            val otherPort = ServerSocket(0).use { it.localPort }
            val otherServer = f.manualProot(otherPort)
            val otherContainer = f.manualProot(otherContainer = true, hold = true)
            val server = f.manualProot()
            f.awaitHealth(otherPort)
            f.awaitHealth()
            // Host-JVM API accessed reflectively because Android's Process stub omits pid().
            val pid = Process::class.java.getMethod("pid").invoke(server)
            val child = File("/proc/$pid/task/$pid/children").readText().trim().split(" ").single()
            val executable = java.nio.file.Files.readSymbolicLink(File("/proc/$child/exe").toPath()).toString()
            assertFalse("This test must exercise PRoot's loader, not the direct executable fixture", executable.contains("/rootfs/"))
            assertTrue(File("/proc/$child/maps").readText().contains("/rootfs/root/.opencode/bin/opencode"))
            assertEquals("running", f.command(f.process(false)).second.trim())
            val rss = f.command(LocalRuntimeLegacy.memoryUsage(f.port)).second.trim().toLong()
            val expectedRss = File("/proc/$child/status").readLines().first { it.startsWith("VmRSS:") }
                .split(Regex("\\s+"))[1].toLong() * 1024
            assertTrue("PRoot must report the guest server RSS, not its supervisor",
                kotlin.math.abs(rss - expectedRss) < 256 * 1024)
            assertEquals("stopped", f.command(f.process(true)).second.trim())
            assertEquals("null", f.command(LocalRuntimeLegacy.memoryUsage(f.port)).second.trim())
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
            assertFalse(f.healthy())
            assertTrue("Another port must remain available", f.healthy(otherPort))
            assertTrue(otherServer.isAlive)
            assertTrue("The same command in another container must not be signalled", otherContainer.isAlive)
        }
    }

    @Test fun defaultEndpointIsVerifiedFromTheProcessesListeningSocket() {
        Fixture().use { f ->
            val manual = f.manual(implicit = true)
            f.awaitHealth()
            assertEquals("running", f.command(f.process(false)).second.trim())
            assertEquals("stopped", f.command(f.process(true)).second.trim())
            assertTrue(manual.waitFor(5, TimeUnit.SECONDS))
        }
    }

    @Test fun ambiguousProcessesAreNeverSignalled() {
        Fixture().use { f ->
            val server = f.manual()
            f.awaitHealth()
            val second = f.manual(hold = true)
            f.awaitProcess("ambiguous")
            assertEquals("ambiguous", f.command(f.process(true)).second.trim())
            assertTrue(server.isAlive)
            assertTrue(second.isAlive)
        }
    }

    @Test fun wrongHttpCredentialsDoNotPreventProcessConfirmedStop() {
        Fixture().use { f ->
            val server = f.manual(authFail = true)
            f.awaitProcess("running")
            assertFalse(f.healthy())
            assertEquals("stopped", f.command(f.process(true)).second.trim())
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
        }
    }

    @Test fun changedCommandLineAndLostHttpCannotConfirmProcessExit() {
        Fixture().use { f ->
            val server = f.manual(reexecOnTerm = true)
            f.awaitHealth()
            assertEquals("timeout", f.command(f.process(true)).second.trim())
            assertTrue("The original PID still exists after exec; HTTP failure cannot prove Stop", server.isAlive)
            assertFalse(f.healthy())
        }
    }

    @Test fun existingV2CanStartWithoutControllerOrBranchMigration() {
        Fixture("2.2.7").use { f ->
            val before = f.preservedHashes()
            val server = f.start("v2", "2.2.7", config.copy(channel = LocalServerChannel.V2))
            f.awaitHealth()
            assertEquals("stopped", f.command(f.process(true)).second.trim())
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
            assertEquals(before, f.preservedHashes())
            assertFalse(File(f.root, "legacy-refresh").exists())
        }
    }

    @Test fun installed227UsesTheExistingProfileOnProot4And5AndRemainsUsableByOld115Launcher() {
        for (oldLayout in listOf(true, false)) Fixture("2.2.7", oldLayout, versionPrefix = "opencode v").use { f ->
            val before = f.preservedHashes()
            val binary = f.binaryBytes()
            val server = f.start("upgraded-v2", "2.2.7", config.copy(channel = LocalServerChannel.V2))
            f.awaitHealth()
            assertEquals(listOf(f.guest.path, "existing sign-in"), File(f.root, "serve-profile").readLines())
            assertEquals("stopped", f.command(f.process(true)).second.trim())
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
            assertEquals(before, f.preservedHashes())
            assertArrayEquals(binary, f.binaryBytes())
            assertFalse(File(f.home, "opencode-local/runtime.sh").exists())
            val old = f.spawn("bash \"${'$'}HOME/opencode-local/start.sh\"")
            f.awaitHealth()
            assertTrue(old.isAlive)
            assertEquals(before, f.preservedHashes())
            assertArrayEquals(binary, f.binaryBytes())
            assertEquals("stopped", f.command(f.process(true)).second.trim())
            assertTrue(old.waitFor(5, TimeUnit.SECONDS))
        }
    }

    @Test fun actualSubprocessExitsRetainCodesAndPhaseWithoutInventingUnsupportedFlagCause() {
        for (unsupported in listOf(true, false)) Fixture("2.2.7").use { f ->
            val before = f.preservedHashes()
            val server = f.start("exit", "2.2.7", config.copy(channel = LocalServerChannel.V2),
                failServe = !unsupported, unsupportedFlag = unsupported)
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
            val code = if (unsupported) 2 else 7
            assertEquals(code, server.exitValue())
            val output = f.output(server)
            val failure = runCatching { acceptedTermuxOutput(code, -1, output, output.length.toLong()) }.exceptionOrNull()!!
            val issue = localRuntimeIssue(failure)
            assertEquals(LocalRuntimeIssueStage.PROCESS_EXIT, issue.stage)
            assertEquals(LocalRuntimeIssuePhase.SERVE, issue.phase)
            assertEquals(LocalRuntimeIssueReason.PROCESS_EXITED, issue.reason)
            assertEquals(code, issue.exitCode)
            assertEquals(-1, issue.resultCode)
            assertFalse(failure.toString().contains("fixture-secret"))
            assertFalse(f.healthy())
            assertEquals(before, f.preservedHashes())
        }
    }

    @Test fun versionProbeSubprocessExitCannotBeMisreportedAsServeFailure() {
        Fixture("2.2.7", probeExit = 126).use { f ->
            val server = f.start("probe-exit", "2.2.7", config.copy(channel = LocalServerChannel.V2))
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
            assertEquals(126, server.exitValue())
            val output = f.output(server)
            val failure = runCatching { acceptedTermuxOutput(126, -1, output, output.length.toLong()) }.exceptionOrNull()!!
            assertEquals(LocalRuntimeIssuePhase.VERSION_PROBE, localRuntimeIssue(failure).phase)
            assertEquals(LocalRuntimeIssueReason.VERSION_PROBE_FAILED, localRuntimeIssue(failure).reason)
            assertFalse(File(f.root, "serve-profile").exists())
        }
    }

    @Test fun liveSubprocessWithoutCallbackOrHttpRemainsReadinessTimeout() = runTest {
        Fixture("2.2.7").use { f ->
            val server = f.start("held", "2.2.7", config.copy(channel = LocalServerChannel.V2), holdServe = true)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!File(f.root, "held").exists() && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue("The stub must have actually entered serve", File(f.root, "held").exists())
            val callback = kotlinx.coroutines.CompletableDeferred<String?>()
            val outcome = verifyLegacyRuntimeStart("2.2.7", 1000, { true }, {
                if (callback.isCompleted) consumeLocalRuntimeStartExit { callback.await() }
                false
            }, { LocalHealthObservation(f.healthy()) })
            assertEquals(LocalStartOutcome.TIMEOUT, outcome)
            assertTrue(server.isAlive)
            assertFalse(callback.isCompleted)
        }
    }

    private inner class Fixture(
        private val version: String = "1.18.4",
        oldLayout: Boolean = false,
        private val versionPrefix: String = "",
        private val probeExit: Int = 0,
    ) : AutoCloseable {
        val root = temporary.newFolder()
        val home = File(root, "home").apply { mkdirs() }
        private val prefix = File(root, "prefix").apply { mkdirs(); resolve("bin").mkdirs() }
        val guest = File(prefix, if (oldLayout) "var/lib/proot-distro/installed-rootfs/opencode-debian/root"
            else "var/lib/proot-distro/containers/opencode-debian/rootfs/root").apply { mkdirs() }
        private val bin = File(root, "bin").apply { mkdirs() }
        private val tasks = mutableListOf<Process>()
        val port = ServerSocket(0).use { it.localPort }
        init {
            executable("curl", """
                #!/bin/bash
                args=("${'$'}@")
                for i in "${'$'}{!args[@]}"; do
                    if [[ "${'$'}{args[i]}" == http://127.0.0.1:4096/* ]]; then
                        args[i]="${'$'}{args[i]/:4096\//:${'$'}FIXTURE_PORT/}"
                        exec /usr/bin/curl "${'$'}{args[@]}"
                    fi
                done
                printf 'refresh\n' >> "${'$'}FIXTURE/legacy-refresh"
                exit 22
            """)
            executable("proot-distro", """
                #!/usr/bin/python3
                import os, signal, subprocess, sys
                code = sys.argv[-1].replace('/root', os.environ['GUEST']).replace('/usr/local/bin/opencode', os.environ['GUEST'] + '/local-opencode')
                child = subprocess.Popen(['/bin/bash', '--noprofile', '--norc', '-c', code], start_new_session=True)
                def forward(signum, frame):
                    try: os.killpg(child.pid, signum)
                    except ProcessLookupError: pass
                for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP): signal.signal(sig, forward)
                sys.exit(child.wait())
            """)
            val interpreter = File(guest.parentFile!!, "usr/bin/python3").apply { parentFile!!.mkdirs() }
            File("/usr/bin/python3").copyTo(interpreter)
            interpreter.setExecutable(true)
            val binary = File(guest, ".opencode/bin/opencode").apply { parentFile!!.mkdirs() }
            binary.writeText("""
                #!${interpreter.path}
                import http.server, json, os, signal, sys
                if os.environ.get('FIXTURE_REEXEC_ON_TERM') == '1':
                    signal.signal(signal.SIGTERM, lambda signum, frame: os.execl('/bin/sleep', 'sleep', '60'))
                if sys.argv[1] == '--version':
                    print(os.environ.get('FIXTURE_VERSION_PREFIX', '') + os.environ['FIXTURE_VERSION'])
                    sys.exit(int(os.environ.get('FIXTURE_PROBE_EXIT', '0')))
                if sys.argv[1] != 'serve': open(os.environ['FIXTURE'] + '/forbidden', 'w').write('unexpected CLI action'); sys.exit(99)
                if os.environ.get('FIXTURE_UNSUPPORTED_FLAG') == '1' and '--hostname' in sys.argv:
                    print('Unknown option --hostname fixture-secret stdout')
                    print('fixture-secret stderr', file=sys.stderr)
                    sys.exit(2)
                if os.environ.get('FIXTURE_FAIL') == '1': sys.exit(7)
                if os.environ.get('FIXTURE_HOLD') == '1':
                    import time
                    open(os.environ['FIXTURE'] + '/held', 'w').close()
                    time.sleep(60)
                    sys.exit(0)
                with open(os.environ['FIXTURE'] + '/credentials', 'w') as f:
                    f.write(os.environ.get('OPENCODE_SERVER_USERNAME', '') + '\n' + os.environ.get('OPENCODE_SERVER_PASSWORD', '') + '\n')
                with open(os.environ['FIXTURE'] + '/serve-profile', 'w') as f:
                    f.write(os.environ['HOME'] + '\n' + open(os.environ['GUEST'] + '/auth.json').read() + '\n')
                class Handler(http.server.BaseHTTPRequestHandler):
                    def do_GET(self):
                        body = json.dumps({'healthy': True, 'version': os.environ['FIXTURE_VERSION']}, separators=(',', ':')).encode()
                        self.send_response(401 if os.environ.get('FIXTURE_AUTH_FAIL') == '1' else 200); self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body)
                    def log_message(self, *args): pass
                http.server.HTTPServer.allow_reuse_address = True
                listen_port = int(sys.argv[sys.argv.index('--port') + 1]) if '--port' in sys.argv else int(os.environ['FIXTURE_PORT'])
                http.server.HTTPServer(('127.0.0.1', listen_port), Handler).serve_forever()
            """.trimIndent() + "\n")
            binary.setExecutable(true)
            val setup = File("../scripts/opencode-local-setup.sh").readText()
            assertEquals("Published v1.15 legacy source must remain immutable",
                "e47692830cd624e0f7a86ca9080f168c7ee71dd8909a28338344ebc20c826cf7",
                MessageDigest.getInstance("SHA-256").digest(setup.toByteArray()).joinToString("") { "%02x".format(it) })
            File(home, "opencode-local").mkdirs()
            File(home, "opencode-local/setup.sh").writeText(setup)
            assertEquals(0, command("bash \"${'$'}HOME/opencode-local/setup.sh\" --skip-self-update refresh-runtime").first)
            File(home, "opencode-local/env").appendText("\nPORT=$port\n")
            File(guest, "auth.json").writeText("existing sign-in")
            File(guest, "project.txt").writeText("existing project")
            File(guest, ".config/opencode/config.json").apply { parentFile!!.mkdirs(); writeText("existing config") }
        }
        private fun executable(name: String, text: String) = File(bin, name).apply { writeText(text.trimIndent() + "\n"); setExecutable(true) }
        fun spawn(script: String, failServe: Boolean = false, hold: Boolean = false, authFail: Boolean = false,
            reexecOnTerm: Boolean = false, unsupportedFlag: Boolean = false): Process = ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-c", script).apply {
            environment().putAll(mapOf("HOME" to home.path, "PREFIX" to prefix.path, "GUEST" to guest.path,
                "FIXTURE" to root.path, "FIXTURE_PORT" to port.toString(), "FIXTURE_VERSION" to version, "TERMUX_VERSION" to "fixture", "PATH" to "${bin.path}:/usr/bin:/bin"))
            environment()["FIXTURE_FAIL"] = if (failServe) "1" else "0"
            environment()["FIXTURE_UNSUPPORTED_FLAG"] = if (unsupportedFlag) "1" else "0"
            environment()["FIXTURE_VERSION_PREFIX"] = versionPrefix
            environment()["FIXTURE_PROBE_EXIT"] = probeExit.toString()
            environment()["FIXTURE_HOLD"] = if (hold) "1" else "0"
            environment()["FIXTURE_AUTH_FAIL"] = if (authFail) "1" else "0"
            environment()["FIXTURE_REEXEC_ON_TERM"] = if (reexecOnTerm) "1" else "0"
            redirectErrorStream(true); redirectOutput(File(root, "task-${tasks.size}.log"))
        }.start().also { tasks.add(it) }
        fun start(id: String, version: String = "1.18.4", configuration: LocalRuntimeLaunchConfiguration = config,
            failServe: Boolean = false, unsupportedFlag: Boolean = false, holdServe: Boolean = false) =
            spawn(LocalRuntimeLegacy.start(version, configuration, port), failServe, hold = holdServe,
                unsupportedFlag = unsupportedFlag)
        fun output(task: Process): String = File(root, "task-${tasks.indexOf(task)}.log").readText()
        fun binaryBytes(): ByteArray = File(guest, ".opencode/bin/opencode").readBytes()
        fun process(stop: Boolean) = LocalRuntimeLegacy.process(stop, port)
        fun manual(otherPort: Int = port, hold: Boolean = false, authFail: Boolean = false, implicit: Boolean = false, reexecOnTerm: Boolean = false) =
            spawn("exec " + LocalRuntimeCommands.quote(File(guest, ".opencode/bin/opencode").path) +
                " serve" + if (implicit) "" else " --hostname 127.0.0.1 --port $otherPort", hold = hold, authFail = authFail, reexecOnTerm = reexecOnTerm)
        fun useNativeProot(proot: File) {
            proot.copyTo(File(prefix, "bin/proot")).setExecutable(true)
            val source = File(root, "native-server.c")
            source.writeText("""
                #include <arpa/inet.h>
                #include <signal.h>
                #include <stdlib.h>
                #include <string.h>
                #include <sys/socket.h>
                #include <unistd.h>
                int main(int argc, char **argv) {
                    if (getenv("FIXTURE_HOLD") && !strcmp(getenv("FIXTURE_HOLD"), "1")) { for (;;) pause(); }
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
            val binary = File(guest, ".opencode/bin/opencode")
            val compiler = ProcessBuilder("gcc", "-static", source.path, "-o", binary.path).redirectErrorStream(true).start()
            val output = compiler.inputStream.bufferedReader().readText()
            assertTrue(compiler.waitFor(15, TimeUnit.SECONDS))
            assertEquals(output, 0, compiler.exitValue())
        }
        fun manualProot(otherPort: Int = port, otherContainer: Boolean = false, hold: Boolean = false): Process {
            val rootfs = if (otherContainer) File(prefix, "var/lib/proot-distro/containers/other/rootfs").apply {
                val binary = resolve("root/.opencode/bin/opencode")
                binary.parentFile!!.mkdirs()
                File(guest, ".opencode/bin/opencode").copyTo(binary).setExecutable(true)
            } else guest.parentFile!!
            return spawn("exec " + LocalRuntimeCommands.quote(File(prefix, "bin/proot").path) +
                " -r " + LocalRuntimeCommands.quote(rootfs.path) +
                " -w /root /root/.opencode/bin/opencode serve --hostname 127.0.0.1 --port $otherPort", hold = hold)
        }
        fun awaitProcess(expected: String) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            var actual = ""
            while (System.nanoTime() < deadline) {
                actual = command(process(false)).second.trim()
                if (actual == expected) return
                Thread.sleep(100)
            }
            assertEquals(expected, actual)
        }
        fun command(script: String): Pair<Int, String> {
            val log = File(root, "task-${tasks.size}.log")
            val task = spawn(script)
            assertTrue("Command timeout: ${log.readText()}", task.waitFor(15, TimeUnit.SECONDS))
            return task.exitValue() to log.readText()
        }
        fun healthy(port: Int = this.port): Boolean = try {
            val conn = URL("http://127.0.0.1:$port/global/health").openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
            conn.connectTimeout = 200; conn.readTimeout = 200
            try { conn.inputStream.use { it.read() }; conn.responseCode == 200 } finally { conn.disconnect() }
        } catch (_: Exception) { false }
        fun awaitHealth(port: Int = this.port) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (!healthy(port) && System.nanoTime() < deadline) Thread.sleep(50)
            assertTrue("Unchanged legacy launcher must actually serve HTTP: " +
                root.listFiles()!!.filter { it.name.startsWith("task-") }.joinToString { it.readText().take(5000) }, healthy(port))
        }
        fun preservedHashes(): Map<String, String> = listOf("opencode-local/setup.sh", "opencode-local/start.sh",
            "opencode-local/status.sh", "opencode-local/stop.sh", "opencode-local/env").associateWith {
            MessageDigest.getInstance("SHA-256").digest(File(home, it).readBytes()).joinToString("") { b -> "%02x".format(b) }
        } + listOf("auth.json", "project.txt", ".config/opencode/config.json").associateWith { File(guest, it).readText() }
        override fun close() {
            tasks.asReversed().forEach { if (it.isAlive) {
                // Clean up only descendants of processes created by this isolated host fixture.
                @Suppress("UNCHECKED_CAST")
                val descendants = Process::class.java.getMethod("descendants").invoke(it) as java.util.stream.Stream<Any>
                descendants.use { children -> children.forEach { child ->
                    Class.forName("java.lang.ProcessHandle").getMethod("destroy").invoke(child)
                } }
                it.destroy()
                if (!it.waitFor(3, TimeUnit.SECONDS)) it.destroyForcibly()
            } }
        }
    }
}

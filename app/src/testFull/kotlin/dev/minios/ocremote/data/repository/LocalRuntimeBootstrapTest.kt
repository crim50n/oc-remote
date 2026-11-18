package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Executes only the generated bootstrap against a local fake curl and a harmless marker script. */
class LocalRuntimeBootstrapTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `validated downloads run both exact branch flags and clean temporary files`() {
        for (channel in LocalServerChannel.entries) {
            val fixture = fixture()
            assertEquals(0, fixture.run(channel))
            assertTrue(fixture.marker.isFile)
            assertEquals(listOf("install", "--channel", channel.argument), fixture.arguments.readText().split('\u0000').dropLast(1))
            assertTrue(fixture.temporaryDirectory.listFiles()!!.isEmpty())
            val urls = fixture.urls.readLines()
            assertEquals(2, urls.size)
            assertEquals(LocalRuntimeCommands.SETUP_URL, urls[0].substringBefore('?'))
            assertEquals(LocalRuntimeCommands.SETUP_DIGEST_URL, urls[1].substringBefore('?'))
            assertEquals(urls[0].substringAfter('?'), urls[1].substringAfter('?'))
        }
    }

    @Test fun `checksum mismatch never executes downloaded script`() {
        val fixture = fixture()
        fixture.digest.writeText("0".repeat(64) + "  opencode-local-runtime.sh\n")
        assertNotEquals(0, fixture.run())
        fixture.assertNotExecutedAndClean()
    }

    @Test fun `control refresh verifies both published files and runs no installation flags`() {
        val fixture = fixture()
        assertEquals(0, fixture.run(command = LocalRuntimeCommands.refreshController()))
        assertEquals(listOf("upgrade-control"), fixture.arguments.readText().split('\u0000').dropLast(1))
        assertEquals(2, fixture.urls.readLines().size)
        assertTrue(fixture.temporaryDirectory.listFiles()!!.isEmpty())
    }

    @Test fun `either failed download even with a partial output never executes script`() {
        for (failure in listOf("script", "digest")) {
            val fixture = fixture()
            assertNotEquals(0, fixture.run(failDownload = failure))
            fixture.assertNotExecutedAndClean()
        }
    }

    @Test fun `unexpected basename extra entries and digest shell syntax are rejected as data`() {
        for (invalid in listOf(
            "0".repeat(64) + "  ../opencode-local-runtime.sh\n",
            "0".repeat(64) + "  opencode-local-runtime.sh\n" + "0".repeat(64) + "  other.sh\n",
            "\$(touch \"\$MARKER\")  opencode-local-runtime.sh\n",
        )) {
            val fixture = fixture()
            fixture.digest.writeText(invalid)
            assertNotEquals(0, fixture.run())
            fixture.assertNotExecutedAndClean()
        }
    }

    private fun fixture(): Fixture {
        val root = temporary.newFolder()
        val bin = File(root, "bin").apply { mkdir() }
        val source = File(root, "payload").apply {
            writeText("""
                #!/usr/bin/env bash
                set -eu
                printf executed > "${'$'}MARKER"
                printf '%s\0' "${'$'}@" > "${'$'}RESULT_ARGS"
            """.trimIndent())
        }
        val digest = File(root, "digest").apply {
            val hash = MessageDigest.getInstance("SHA-256").digest(source.readBytes()).joinToString("") { "%02x".format(it) }
            writeText("$hash  opencode-local-runtime.sh\n")
        }
        File(bin, "curl").apply {
            writeText("""
                #!/usr/bin/env bash
                set -eu
                url=''; out=''
                while (( ${'$'}# )); do
                    case "${'$'}1" in
                        -H) shift 2 ;;
                        -o) out="${'$'}2"; shift 2 ;;
                        https:*) url="${'$'}1"; shift ;;
                        *) shift ;;
                    esac
                done
                printf '%s\n' "${'$'}url" >> "${'$'}URLS"
                if [[ "${'$'}url" == *opencode-local-runtime.sha256?* ]]; then
                    cp -- "${'$'}DIGEST" "${'$'}out"
                    [[ "${'$'}FAIL_DOWNLOAD" != digest ]] || exit 22
                else
                    cp -- "${'$'}SOURCE" "${'$'}out"
                    [[ "${'$'}FAIL_DOWNLOAD" != script ]] || exit 22
                fi
            """.trimIndent())
            check(setExecutable(true))
        }
        // Exercise nested shell quoting with a hostile-looking TMPDIR, without executing its text.
        val work = File(root, "temp ' \$(touch DO_NOT_CREATE)").apply { mkdir() }
        return Fixture(bin, source, digest, work, File(root, "marker"), File(root, "args"), File(root, "urls"))
    }

    private data class Fixture(
        val bin: File, val source: File, val digest: File, val temporaryDirectory: File,
        val marker: File, val arguments: File, val urls: File,
    ) {
        fun run(channel: LocalServerChannel = LocalServerChannel.V1, failDownload: String = "",
            command: String = LocalRuntimeCommands.setup(channel)): Int {
            val builder = ProcessBuilder("bash", "-c", command)
                .directory(source.parentFile).redirectErrorStream(true)
            builder.environment().putAll(mapOf(
                "PATH" to "${bin.absolutePath}:${System.getenv("PATH")}",
                "SOURCE" to source.absolutePath, "DIGEST" to digest.absolutePath,
                "MARKER" to marker.absolutePath, "RESULT_ARGS" to arguments.absolutePath,
                "URLS" to urls.absolutePath, "TMPDIR" to temporaryDirectory.absolutePath,
                "FAIL_DOWNLOAD" to failDownload,
            ))
            val process = builder.start()
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("Offline bootstrap fixture timed out")
            }
            return process.exitValue()
        }

        fun assertNotExecutedAndClean() {
            assertFalse(marker.exists())
            assertFalse(arguments.exists())
            assertTrue(temporaryDirectory.listFiles()!!.isEmpty())
        }
    }
}

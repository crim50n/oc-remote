package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

class VoiceRejectionCaptureTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val failures = mutableListOf<Unit>()

    private fun store(directory: File, enabled: Boolean = true) =
        VoiceRejectionCapture(directory, json, enabled) { failures += Unit }

    private fun error(message: String = "private provider reason", param: String = "delegation.responses.tools") =
        buildJsonObject {
            put("type", "error")
            put("client_event_id", "PRIVATE_ROOT_EVENT")
            put("transcript", "PRIVATE_TRANSCRIPT")
            put("audio", "PRIVATE_AUDIO")
            putJsonObject("error") {
                put("type", "invalid_request_error")
                put("code", "invalid_request_error")
                put("event_id", "PRIVATE_EVENT")
                put("message", message)
                put("param", param)
                put("authorization", "PRIVATE_AUTH")
                putJsonObject("arguments") { put("text", "PRIVATE_PROMPT") }
            }
        }

    private fun record(directory: File) =
        json.parseToJsonElement(File(directory, VoiceRejectionCapture.FILE_NAME).readText()).jsonObject

    @Test fun capturesOnlyFirstLiveInvalidRequestMessageAndParamNotEnvelope() {
        val directory = temporary.newFolder()
        val capture = store(directory).start()
        capture.capture(VoiceEngine.LIVE, error())
        capture.capture(VoiceEngine.LIVE, error("second reason", "second param"))
        val retained = record(directory)
        assertEquals(setOf("message", "param"), retained.keys)
        assertEquals("private provider reason", retained.getValue("message").jsonPrimitive.content)
        assertEquals("delegation.responses.tools", retained.getValue("param").jsonPrimitive.content)
        assertFalse(retained.toString().contains("PRIVATE_"))
        assertFalse(capture.toString().contains("private provider reason"))
        assertEquals(listOf(VoiceRejectionCapture.FILE_NAME), directory.list()!!.toList())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(File(directory, VoiceRejectionCapture.FILE_NAME).toPath()))
        assertTrue(failures.isEmpty())
    }

    @Test fun newVoiceStartClearsRecordAndOldSessionCannotOverwriteNewRecord() {
        val directory = temporary.newFolder()
        val owner = store(directory)
        val old = owner.start()
        old.capture(VoiceEngine.LIVE, error("old"))
        val next = owner.start()
        assertFalse(File(directory, VoiceRejectionCapture.FILE_NAME).exists())
        old.capture(VoiceEngine.LIVE, error("late old"))
        assertFalse(File(directory, VoiceRejectionCapture.FILE_NAME).exists())
        next.capture(VoiceEngine.LIVE, error("new"))
        assertEquals("new", record(directory).getValue("message").jsonPrimitive.content)
    }

    @Test fun differentOwnersShareGenerationSoLateCallbackCannotPublishIntoNewVoiceStart() {
        val directory = temporary.newFolder()
        val old = store(directory).start()
        val next = store(directory).start()
        old.capture(VoiceEngine.LIVE, error("late stale owner"))
        assertFalse(File(directory, VoiceRejectionCapture.FILE_NAME).exists())
        next.capture(VoiceEngine.LIVE, error("current owner"))
        assertEquals("current owner", record(directory).getValue("message").jsonPrimitive.content)
    }

    @Test fun nonLiveAndNonMatchingEventsDoNotSpendFirstCapture() {
        val directory = temporary.newFolder()
        val capture = store(directory).start()
        for (engine in VoiceEngine.entries.filter { it != VoiceEngine.LIVE }) capture.capture(engine, error())
        for (root in listOf(
            buildJsonObject { put("type", "session.output_transcript.delta"); put("delta", "PRIVATE_TRANSCRIPT") },
            buildJsonObject { put("type", "error"); put("error", JsonNull) },
            buildJsonObject { put("type", "error"); putJsonObject("error") { put("type", "server_error") } },
        )) capture.capture(VoiceEngine.LIVE, root)
        assertFalse(File(directory, VoiceRejectionCapture.FILE_NAME).exists())
        capture.capture(VoiceEngine.LIVE, error("first matching"))
        assertEquals("first matching", record(directory).getValue("message").jsonPrimitive.content)
    }

    @Test fun nullAbsentAndMalformedFieldsNeverSerializeNestedObjectsOrArguments() {
        val directory = temporary.newFolder()
        for (fields in listOf(
            emptyMap(),
            mapOf("message" to JsonNull, "param" to JsonNull),
            mapOf("message" to buildJsonObject { put("arguments", "PRIVATE_ARGS") }, "param" to JsonArray(listOf(JsonPrimitive("PRIVATE")))),
            mapOf("message" to JsonPrimitive(false), "param" to JsonPrimitive(42)),
        )) {
            val capture = store(directory).start()
            capture.capture(VoiceEngine.LIVE, buildJsonObject {
                put("type", "error")
                put("error", buildJsonObject { put("type", "invalid_request_error"); fields.forEach { (key, value) -> put(key, value) } })
            })
            assertEquals(buildJsonObject { put("message", JsonNull); put("param", JsonNull) }, record(directory))
        }
    }

    @Test fun unicodeAndEscapedControlTextStayWithinCharacterAndByteBounds() {
        val directory = temporary.newFolder()
        val capture = store(directory).start()
        capture.capture(VoiceEngine.LIVE, error("\u0000".repeat(20_000), "\u0001".repeat(20_000)))
        val file = File(directory, VoiceRejectionCapture.FILE_NAME)
        assertTrue(file.length() <= VoiceRejectionCapture.MAX_RECORD_BYTES)
        assertEquals(VoiceRejectionCapture.MAX_MESSAGE_CHARS, record(directory).getValue("message").jsonPrimitive.content.length)
        assertEquals(VoiceRejectionCapture.MAX_PARAM_CHARS, record(directory).getValue("param").jsonPrimitive.content.length)
        val next = store(directory).start()
        next.capture(VoiceEngine.LIVE, error("x".repeat(VoiceRejectionCapture.MAX_MESSAGE_CHARS - 1) + "\uD83D\uDE00more"))
        val text = record(directory).getValue("message").jsonPrimitive.content
        assertEquals(VoiceRejectionCapture.MAX_MESSAGE_CHARS - 1, text.length)
        assertFalse(Character.isHighSurrogate(text.last()))
    }

    @Test fun disabledCaptureDoesNotCreateResetOrModifyPrivateFilesOrReport() {
        val directory = temporary.newFolder()
        val file = File(directory, VoiceRejectionCapture.FILE_NAME)
        file.writeText("existing private evidence")
        val disabled = store(directory, enabled = false).start()
        disabled.capture(VoiceEngine.LIVE, error("must not persist"))
        assertEquals("existing private evidence", file.readText())
        assertTrue(failures.isEmpty())
        val absentDirectory = File(directory, "not-created")
        store(absentDirectory, enabled = false).start().capture(VoiceEngine.LIVE, error())
        assertFalse(absentDirectory.exists())
    }

    @Test fun resetFailureDisablesCaptureAndNeverMasksProviderFailure() {
        val directory = temporary.newFile()
        val capture = VoiceRejectionCapture(directory, json, enabled = true) {
            throw IllegalStateException("PRIVATE_LOGGER_FAILURE")
        }.start()
        try {
            voiceEvent(json, VoiceEngine.LIVE, error("PRIVATE_REASON").toString(), rejectionCapture = capture)
            fail("Handshake rejection must still fail")
        } catch (e: VoiceFailure) {
            assertEquals(VoiceFailure.Reason.CONNECTION, e.reason)
            assertFalse(e.stackTraceToString().contains("PRIVATE_REASON"))
            assertFalse(e.stackTraceToString().contains("PRIVATE_LOGGER_FAILURE"))
        }
    }

    @Test fun directoryLookupIsDeferredAndItsFailureIsOptionalIncludingDisabledBuilds() {
        var lookups = 0
        val capture = VoiceRejectionCapture({
            lookups++
            throw IllegalStateException("PRIVATE_DIRECTORY_FAILURE")
        }, json, enabled = true) { failures += Unit }
        assertEquals(0, lookups)
        val session = capture.start()
        assertEquals(1, lookups)
        assertEquals(1, failures.size)
        session.capture(VoiceEngine.LIVE, error())
        assertEquals(1, lookups)
        VoiceRejectionCapture({
            fail("Disabled capture must not look up app storage")
            temporary.root
        }, json, enabled = false).start().capture(VoiceEngine.LIVE, error())
    }

    @Test fun failedWriteIsBestEffortAndNeverRetriesOrMasksOriginalParserResult() {
        val directory = temporary.newFolder()
        val capture = store(directory).start()
        val blocked = File(directory, ".voice-live-rejection.tmp")
        assertTrue(blocked.mkdir())
        File(blocked, "obstruction").writeText("fixture")
        val result = voiceEvent(json, VoiceEngine.LIVE, error().toString(),
            allowLiveRejections = true, rejectionCapture = capture)
        assertNotNull(result.rejection)
        assertEquals(1, failures.size)
        capture.capture(VoiceEngine.LIVE, error("no second attempt"))
        assertEquals(1, failures.size)
        assertFalse(File(directory, VoiceRejectionCapture.FILE_NAME).exists())
    }

    @Test fun parserCapturesBeforeFatalityDecisionWhilePublicDiagnosticRemainsSanitized() {
        val directory = temporary.newFolder()
        val capture = store(directory).start()
        val root = error("PRIVATE_PROVIDER_REASON", "PRIVATE_PARAMETER").toMutableMap()
        root["error"] = JsonObject(root.getValue("error").jsonObject + ("code" to JsonPrimitive("session_expired")))
        try {
            voiceEvent(json, VoiceEngine.LIVE, JsonObject(root).toString(),
                allowLiveRejections = true, rejectionCapture = capture)
            fail("Fatal code must not recover")
        } catch (e: VoiceFailure) {
            assertEquals("session_expired", e.diagnostic.providerCode)
            assertEquals(VoiceFailure.Reason.CONNECTION, e.reason)
            assertFalse((e.diagnostic.fields() + e.stackTraceToString()).contains("PRIVATE_"))
        }
        assertEquals("PRIVATE_PROVIDER_REASON", record(directory).getValue("message").jsonPrimitive.content)
        assertEquals("PRIVATE_PARAMETER", record(directory).getValue("param").jsonPrimitive.content)
    }
}

package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceEmbeddedToolLeaseTest {
    private fun input(id: String? = "request_one", text: String = "Inspect the coding session",
        current: () -> Boolean = { true }) =
        VoiceReasoningInput(text, emptyList(), requestId = id, admissionCurrent = current)

    private fun send() = buildJsonObject {
        put("server_id", "server_one"); put("session_id", "ses_target")
        put("text", "Inspect the project"); put("delivery", "steer")
    }
    private fun reason(result: String) = Json.parseToJsonElement(result).jsonObject["reason"]?.jsonPrimitive?.content
    private val accepted = """{"status":"accepted","task_id":"app_01234567890123456789012345678901"}"""

    @Test fun absentRequestContextAllowsReadsButNeverMutations() = runBlocking {
        val calls = mutableListOf<String>()
        val lease = VoiceEmbeddedToolLease({ true }, { name, _ -> calls += name; accepted })
        assertEquals("user_request_context_required", reason(lease.execute("send_message", send(), input(null, ""))))
        assertEquals("user_request_context_required", reason(lease.execute("send_message", send(), input("id", ""))))
        assertEquals("user_request_context_required", reason(lease.execute("send_message", send(), input(null))))
        assertEquals(accepted, lease.execute("list_servers", buildJsonObject {}, input(null, "")))
        assertEquals(listOf("list_servers"), calls)
        lease.close()
    }

    @Test fun newInputRetiresAdmissionsButReadResultsRemainAvailable() = runBlocking {
        var currentInput = true
        val old = input(current = { currentInput })
        val calls = mutableListOf<String>()
        val lease = VoiceEmbeddedToolLease({ true }, { name, _ ->
            calls += name
            if (name == "list_servers") assertFalse(voiceAdmissionCurrent().invoke())
            accepted
        })
        currentInput = false
        assertEquals("new_input_before_admission", reason(lease.execute("send_message", send(), old)))
        assertEquals(accepted, lease.execute("list_servers", buildJsonObject {}, old))
        assertEquals(accepted, lease.execute("send_message", send(), input("request_two")))
        assertEquals(listOf("list_servers", "send_message"), calls)
        lease.close()
    }

    @Test fun eachCodingPathSharesOneAdmissionAcrossToolRounds() = runBlocking {
        val create = buildJsonObject {
            put("draft_id", JsonNull); put("server_id", "server_one")
            put("directory", "/project"); put("title", JsonNull); put("text", "Inspect project")
        }
        val screenshot = buildJsonObject {
            put("server_id", "server_one"); put("session_id", "ses_target")
            put("feedback", "Inspect this screen"); put("delivery", "steer")
        }
        val calls = listOf("delegate" to buildJsonObject { put("text", "Inspect project") },
            "send_message" to send(), "create_session" to create, "capture_app_screenshot" to screenshot)
        for ((firstName, firstArgs) in calls) {
            var admissions = 0
            val lease = VoiceEmbeddedToolLease({ true }, { _, _ -> admissions++; accepted },
                submitOriginal = { admissions++; accepted })
            assertEquals(accepted, lease.execute(firstName, firstArgs, input()))
            for ((nextName, nextArgs) in calls)
                assertEquals("one_coding_task_per_request", reason(lease.execute(nextName, nextArgs, input())))
            assertEquals(1, admissions)
            lease.close()
        }
    }

    @Test fun concurrentCallsWithinOneRequestCannotAdmitTwice() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var admissions = 0
        val lease = VoiceEmbeddedToolLease({ true }, { _, _ ->
            admissions++
            entered.complete(Unit)
            release.await()
            accepted
        })
        val first = async { lease.execute("send_message", send(), input()) }
        entered.await()
        val second = async { lease.execute("send_message", send(), input()) }
        yield()
        release.complete(Unit)
        assertEquals(accepted, first.await())
        assertEquals("one_coding_task_per_request", reason(second.await()))
        assertEquals(1, admissions)
        lease.close()
    }

    @Test fun uncertainFailureConsumesAdmissionAndNeverReturnsPrivateException() = runBlocking {
        var attempts = 0
        val lease = VoiceEmbeddedToolLease({ true }, { _, _ ->
            attempts++
            throw IllegalStateException("Bearer private-credential and a private request body")
        })
        val failed = lease.execute("send_message", send(), input())
        assertEquals("tool_failed", reason(failed))
        assertFalse(failed.contains("private-credential"))
        assertEquals("one_coding_task_per_request", reason(lease.execute("send_message", send(), input())))
        assertEquals(1, attempts)
        lease.close()
    }

    @Test fun otherSessionGuardLeavesCorrectlyAddressedAdmissionAvailable() = runBlocking {
        val calls = mutableListOf<String>()
        val lease = VoiceEmbeddedToolLease({ true }, { name, _ -> calls += name; accepted },
            submitOriginal = { error("Original session must not receive another session's task") })
        val request = input(text = "Send this task to another coding session")
        assertEquals("other_session_requires_send_message", reason(lease.execute("delegate",
            buildJsonObject { put("text", "Inspect project") }, request)))
        assertEquals(accepted, lease.execute("send_message", send(), request))
        assertEquals(listOf("send_message"), calls)
        lease.close()
    }

    @Test fun nativeLifecycleAndLogActionsNeedTheirExplicitUserRequest() = runBlocking {
        val calls = mutableListOf<String>()
        val lease = VoiceEmbeddedToolLease({ true }, { name, _ -> calls += name; accepted })
        assertEquals("explicit_end_request_required", reason(lease.execute("end_call", buildJsonObject {}, input())))
        assertEquals("explicit_log_request_required", reason(lease.execute("send_call_log", buildJsonObject {}, input())))
        assertEquals(accepted, lease.execute("end_call", buildJsonObject {}, input("end", "End this call")))
        assertEquals(accepted, lease.execute("send_call_log", buildJsonObject {}, input("log", "Share voice diagnostics")))
        assertEquals(listOf("end_call", "send_call_log"), calls)
        lease.close()
    }

    @Test fun invalidArgumentsAndReadFailuresAreRecoverableAndSanitized() = runBlocking {
        var reads = 0
        val lease = VoiceEmbeddedToolLease({ true }, { name, args ->
            assertEquals("read_session", name)
            reads++
            assertEquals(JsonPrimitive(8), args["limit"])
            if (args["session_id"] == JsonPrimitive("ses_missing"))
                throw IllegalArgumentException("private location")
            accepted
        })
        val bad = lease.execute("read_session", buildJsonObject { put("session_id", "../../private") }, input())
        assertEquals("invalid_tool_arguments", reason(bad))
        assertFalse(bad.contains("../../private"))
        assertEquals("read_unavailable", reason(lease.execute("read_session",
            buildJsonObject { put("session_id", "ses_missing") }, input())))
        assertEquals(accepted, lease.execute("read_session",
            buildJsonObject { put("session_id", "ses_known") }, input()))
        assertEquals(2, reads)
        lease.close()
    }

    @Test fun oneRequestIdCannotAcquireDifferentUserAuthority() = runBlocking {
        var executions = 0
        val lease = VoiceEmbeddedToolLease({ true }, { _, _ -> executions++; accepted })
        lease.execute("list_servers", buildJsonObject {}, input())
        assertEquals("request_context_changed", reason(lease.execute("end_call",
            buildJsonObject {}, input(text = "End this call"))))
        assertEquals(1, executions)
        lease.close()
    }

    @Test fun boundedRequestRegistryNeverForgetsASpentAdmission() = runBlocking {
        var admissions = 0
        val lease = VoiceEmbeddedToolLease({ true }, { name, _ ->
            if (name == "send_message") admissions++
            accepted
        })
        assertEquals(accepted, lease.execute("send_message", send(), input("first")))
        for (index in 1..255)
            assertEquals(accepted, lease.execute("list_servers", buildJsonObject {}, input("read_$index")))
        assertEquals("request_capacity", reason(lease.execute("list_servers", buildJsonObject {}, input("overflow"))))
        assertEquals("one_coding_task_per_request", reason(lease.execute("send_message", send(), input("first"))))
        assertEquals(1, admissions)
        lease.close()
    }

    @Test fun instructionsFollowViewAndCloseRetiresNativeResourcesOnce() = runBlocking {
        var session = "ses_first"
        var releases = 0
        val lease = VoiceEmbeddedToolLease({ true }, { _, _ -> accepted },
            context = { buildJsonObject { put("session_id", session) } }, release = { releases++ })
        val first = lease.instructions()
        assertTrue(first.contains("embedded Responses delegator"))
        assertFalse(first.contains("independently selected"))
        assertFalse(first.contains("independent phone assistant"))
        assertTrue(first.contains("ses_first"))
        session = "ses_second"
        assertTrue(lease.instructions().contains("ses_second"))
        lease.close()
        lease.close()
        assertEquals(1, releases)
        assertEquals("call_closed", reason(lease.execute("list_servers", buildJsonObject {}, input())))
    }
}

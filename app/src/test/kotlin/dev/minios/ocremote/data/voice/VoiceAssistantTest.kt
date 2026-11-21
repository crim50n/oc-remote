package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceAssistantTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun input(text: String = "Analyze this session") = VoiceReasoningInput(text, emptyList())
    private fun output(vararg items: JsonObject) = buildJsonObject {
        put("status", "completed"); put("output", JsonArray(items.toList()))
    }
    private fun message(text: String) = buildJsonObject {
        put("type", "message"); put("role", "assistant"); put("status", "completed")
        putJsonArray("content") { add(buildJsonObject { put("type", "output_text"); put("text", text) }) }
    }
    private fun function(name: String, arguments: JsonObject, id: String = "call_1") = buildJsonObject {
        put("type", "function_call"); put("status", "completed"); put("call_id", id)
        put("name", name); put("arguments", arguments.toString())
    }

    @Test fun omittedReadOnlyParametersUseSafeDefaultsWithoutChangingMutations() {
        val local = VoiceAssistantProtocol.normalizedReadOnlyArguments("read_session", buildJsonObject {})
        assertEquals(setOf("cursor"), local.keys)
        VoiceAssistantProtocol.validate("read_session", local)
        val other = VoiceAssistantProtocol.normalizedReadOnlyArguments("read_session", buildJsonObject {
            put("session_id", "ses_other")
        })
        VoiceAssistantProtocol.validate("read_session", other)
        assertEquals(JsonPrimitive("ses_other"), other["session_id"])
        assertEquals(JsonNull, other["server_id"])
        assertEquals(JsonNull, other["cursor"])
        assertEquals(JsonPrimitive(8), other["limit"])
        val search = VoiceAssistantProtocol.normalizedReadOnlyArguments("search_sessions", buildJsonObject {
            put("query", "tests")
        })
        VoiceAssistantProtocol.validate("search_sessions", search)
        assertEquals(JsonPrimitive(20), search["limit"])
        assertEquals(JsonNull, search["cursor"])
        val older = VoiceAssistantProtocol.normalizedReadOnlyArguments("search_sessions", buildJsonObject {
            put("query", "tests")
            put("cursor", "opaque-next-page")
            put("server_id", "server-1")
            put("limit", 10)
        })
        VoiceAssistantProtocol.validate("search_sessions", older)
        assertEquals(JsonPrimitive("opaque-next-page"), older["cursor"])
        for (invalid in listOf("bad\nline", "x".repeat(2049), "")) {
            assertThrows(IllegalArgumentException::class.java) {
                VoiceAssistantProtocol.validate("search_sessions", buildJsonObject {
                    put("query", "tests")
                    put("server_id", JsonNull)
                    put("limit", 10)
                    put("cursor", invalid)
                })
            }
        }
        val list = VoiceAssistantProtocol.normalizedReadOnlyArguments("list_sessions", buildJsonObject {})
        VoiceAssistantProtocol.validate("list_sessions", list)
        assertEquals(JsonNull, list["cursor"])
        for (name in listOf("list_sessions", "search_sessions")) {
            val tool = VoiceAssistantProtocol.tools.single { it["name"]?.jsonPrimitive?.content == name }
            val parameters = tool["parameters"]!!.jsonObject
            val declared = parameters["properties"]!!.jsonObject.keys
            val required = parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
            assertEquals("Strict tool schema must require every nullable field", declared, required)
        }
        val write = buildJsonObject { put("session_id", "ses_other") }
        assertEquals(write, VoiceAssistantProtocol.normalizedReadOnlyArguments("send_message", write))
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantProtocol.validate("send_message", write)
        }
    }

    @Test fun invalidReadArgumentsReturnToolErrorAndDoNotKillAssistant() = runBlocking {
        var requests = 0
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val bad = execute("read_session", buildJsonObject { put("session_id", "../../private") })
            assertTrue(bad.contains("invalid_tool_arguments"))
            val valid = execute("read_session", buildJsonObject { put("session_id", "ses_known") })
            assertTrue(valid.contains("verified history"))
            val missing = execute("read_session", buildJsonObject { put("session_id", "ses_missing") })
            assertTrue(missing.contains("read_unavailable"))
            "History was retrieved for one session; the other was unavailable."
        }, { name, arguments ->
            requests++
            assertEquals("read_session", name)
            assertEquals(JsonPrimitive(8), arguments["limit"])
            when (arguments["session_id"]?.jsonPrimitive?.content) {
                "ses_known" -> "{\"status\":\"ok\",\"text\":\"verified history\"}"
                else -> throw IllegalArgumentException("history parse failure")
            }
        }, { true }).use { worker ->
            val answer = withTimeout(5000) { worker.agent.decide(input()) } as VoiceReasoningDecision.Answer
            assertEquals(2, requests)
            assertFalse(answer.sessionBound)
            assertTrue(answer.text.contains("retrieved"))
        }
    }

    @Test fun interruptSessionIsExplicitlyScopedWithoutExtraConfirmation() {
        val tools = VoiceAssistantProtocol.tools.associateBy { it["name"]!!.jsonPrimitive.content }
        val interrupt = tools.getValue("interrupt_session")
        val description = interrupt["description"]!!.jsonPrimitive.content
        assertTrue(description.contains("explicit user intent"))
        assertTrue(description.contains("exact server/session IDs"))
        assertFalse(description.contains("confirmation"))
        VoiceAssistantProtocol.validate("interrupt_session", buildJsonObject {
            put("server_id", "server_one"); put("session_id", "ses_target")
        })
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantProtocol.validate("interrupt_session", buildJsonObject {
                put("server_id", "server_one"); put("session_id", "ses_target")
                put("confirmation", true)
            })
        }
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantProtocol.validate("interrupt_session", buildJsonObject {
                put("server_id", "server_one"); put("session_id", "ses_../other")
                put("extra", "no")
            })
        }
    }

    @Test fun callLifecycleToolsAreScopedToExplicitUserRequests() = runBlocking {
        assertTrue(VoiceAssistantProtocol.explicitlyEndsCall("Заверши голосовой звонок"))
        assertTrue(VoiceAssistantProtocol.explicitlyEndsCall("End this call"))
        assertFalse(VoiceAssistantProtocol.explicitlyEndsCall("Analyze this call"))
        assertTrue(VoiceAssistantProtocol.explicitlyRequestsCallLog("Отправь лог звонка"))
        assertTrue(VoiceAssistantProtocol.explicitlyRequestsCallLog("Share voice diagnostics"))
        assertFalse(VoiceAssistantProtocol.explicitlyRequestsCallLog("Explain logging"))
        for (name in listOf("end_call", "send_call_log")) {
            VoiceAssistantProtocol.validate(name, buildJsonObject {})
            assertThrows(IllegalArgumentException::class.java) {
                VoiceAssistantProtocol.validate(name, buildJsonObject { put("force", true) })
            }
        }
        var calls = 0
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val denied = execute("end_call", buildJsonObject {})
            assertTrue(denied.contains("explicit_end_request_required"))
            val deniedLog = execute("send_call_log", buildJsonObject {})
            assertTrue(deniedLog.contains("explicit_log_request_required"))
            "Nothing was terminated or shared."
        }, { _, _ -> calls++; error("No calls allowed") }, { true }).use { worker ->
            val answer = withTimeout(5000) { worker.agent.decide(input("Summarize this conversation")) }
            assertTrue(answer is VoiceReasoningDecision.Answer)
            assertEquals(0, calls)
        }
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            assertTrue(execute("end_call", buildJsonObject {}).contains("end_requested"))
            "Ending voice."
        }, { name, _ ->
            calls++; assertEquals("end_call", name); "{\"status\":\"end_requested\"}"
        }, { true }).use { worker ->
            assertTrue(withTimeout(5000) { worker.agent.decide(input("End this call")) } is VoiceReasoningDecision.Answer)
        }
        assertEquals(1, calls)
    }

    @Test fun otherSessionTargetGuardRecognizesExplicitRequestsWithoutAffectingOriginal() {
        assertTrue(VoiceAssistantProtocol.explicitlyOtherSession(
            "Find a different session named OC Remote and delegate a read-only task"))
        assertTrue(VoiceAssistantProtocol.explicitlyOtherSession(
            "Please analyze this in another coding session"))
        assertTrue(VoiceAssistantProtocol.explicitlyOtherSession(
            "Отправь задание в другую сессию и не меняй файлы"))
        assertTrue(VoiceAssistantProtocol.explicitlyOtherSession(
            "Проверь результаты в другой сессии"))
        assertTrue(VoiceAssistantProtocol.explicitlyOtherSession(
            "Работай в другом чате"))
        assertFalse(VoiceAssistantProtocol.explicitlyOtherSession(
            "Inspect files in this session"))
        assertFalse(VoiceAssistantProtocol.explicitlyOtherSession(
            "How many sessions exist?"))
        assertFalse(VoiceAssistantProtocol.explicitlyOtherSession(
            "What did the assistant say earlier?"))
    }

    @Test fun explicitlyQueuedMessagesAreAllowedButUnknownDeliveryIsRejected() {
        val send = VoiceAssistantProtocol.tools.first { it["name"] == JsonPrimitive("send_message") }
        val schema = send.getValue("parameters").jsonObject.getValue("properties").jsonObject
            .getValue("delivery").jsonObject.getValue("enum").jsonArray
        assertEquals(setOf(JsonPrimitive("steer"), JsonPrimitive("queue")), schema.toSet())
        val allowed = buildJsonObject {
            put("server_id", "server"); put("session_id", "ses_another")
            put("text", "Run after the current task"); put("delivery", "queue")
        }
        VoiceAssistantProtocol.validate("send_message", allowed)
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantProtocol.validate("send_message", JsonObject(allowed + ("delivery" to JsonPrimitive("immediate"))))
        }
    }

    @Test fun explicitOtherSessionMustNotUseOriginalDelegateByContract() = runBlocking {
        val policy = VoiceAssistantProtocol.POLICY
        assertTrue(policy.contains("TARGET SELECTION IS THE FIRST STEP"))
        assertTrue(policy.contains("NEVER call delegate for this request"))
        assertTrue(policy.contains("use send_message with those IDs"))
        val tools = VoiceAssistantProtocol.tools.associateBy {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        val send = tools.getValue("send_message")["description"]!!.jsonPrimitive.content
        val original = tools.getValue("delegate")["description"]!!.jsonPrimitive.content
        assertTrue(send.contains("REQUIRED when a user targets another"))
        assertTrue(original.contains("ONLY for the exact ORIGINAL coding session"))
        val destinationServer = "server_known"
        val destinationSession = "ses_elsewhere"
        val sent = mutableListOf<String>()
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val refused = execute("delegate", buildJsonObject {
                put("text", "Inspect the other session")
            })
            assertTrue("Wrong-target delegation must be rejected before admission",
                refused.contains("other_session_requires_send_message"))
            val found = execute("search_sessions", buildJsonObject {
                put("server_id", destinationServer); put("query", "OC Remote"); put("limit", 5)
            })
            assertTrue(found.contains(destinationSession))
            val reply = execute("send_message", buildJsonObject {
                put("server_id", destinationServer)
                put("session_id", destinationSession)
                put("text", "Read and analyze only; do not change files")
                put("delivery", "steer")
            })
            assertTrue(reply.contains("task_test"))
            "Read-only task submitted to the other session."
        }, { name, args ->
            sent += name
            when (name) {
                "search_sessions" -> "{\"status\":\"ok\",\"sessions\":[{\"session_id\":\"ses_elsewhere\"}]}"
                "send_message" -> {
                    assertEquals(destinationServer, args["server_id"]!!.jsonPrimitive.content)
                    assertEquals(destinationSession, args["session_id"]!!.jsonPrimitive.content)
                    "{\"status\":\"accepted\",\"task_id\":\"task_test\"}"
                }
                "delegate" -> error("Original session must never be targeted")
                else -> error("Unexpected tool $name")
            }
        }, { true }).use { worker ->
            val result = withTimeout(5000) { worker.agent.decide(
                input("Send a read-only task to a different session named OC Remote")
            ) }
            assertTrue(result is VoiceReasoningDecision.Answer)
            assertEquals(listOf("search_sessions", "send_message"), sent)
        }
    }

    @Test fun readOnlyRequestRetainsItsRestrictionsAndNeedsNoCodingSubmission() = runBlocking {
        var reads = 0
        val backend = VoiceAssistantBackend { request, execute ->
            assertTrue(request.utterance.contains("Do not delete"))
            assertNull(VoiceAssistantProtocol.input(request)["codingActionAllowed"])
            val result = execute("read_session", buildJsonObject { put("cursor", JsonNull) })
            "Verified chat: $result"
        }
        VoiceAssistantWorker(backend, { name, _ ->
            assertEquals("read_session", name); reads++; "read-only project facts"
        }, { true }).use { worker ->
            val result = withTimeout(5000) { worker.agent.decide(
                VoiceReasoningInput("Do not delete. Explain removal.", emptyList())) }
            assertTrue(result is VoiceReasoningDecision.Answer)
            assertTrue((result as VoiceReasoningDecision.Answer).text.contains("read-only project facts"))
            assertEquals(1, reads)
        }
    }

    @Test fun mixedMessageAndToolReadsHistoryAndContinuesSameBackendWithoutCodingPrompt() = runBlocking {
        val sent = mutableListOf<JsonArray>()
        var reads = 0
        val backend = VoiceResponsesAssistant(json, { history ->
            sent += history
            if (sent.size == 1) output(message("Checking the chat"), function("read_session", buildJsonObject { put("cursor", JsonNull) }))
            else {
                assertEquals("function_call_output", history.last().jsonObject["type"]!!.jsonPrimitive.content)
                assertTrue(history.last().toString().contains("confirmed test count 731"))
                output(message("The session records 731 verified tests."))
            }
        })
        VoiceAssistantWorker(backend, { name, _ ->
            assertEquals("read_session", name); reads++; "confirmed test count 731"
        }, { true }).use { worker ->
            val result = withTimeout(5000) { worker.agent.decide(input()) }
            assertEquals("The session records 731 verified tests.", (result as VoiceReasoningDecision.Answer).text)
            assertTrue(result.sessionBound)
        }
        assertEquals(1, reads)
        assertEquals(2, sent.size)
    }

    @Test fun codingResultReturnsToSelectedAssistantAndNotDirectlyToVoice() = runBlocking {
        var received: String? = null
        val backend = VoiceAssistantBackend { _, execute ->
            received = execute("delegate", buildJsonObject { put("text", "Inspect files read-only") })
            assertTrue(received!!.contains("verified files"))
            "Selected assistant analyzed the verified files."
        }
        VoiceAssistantWorker(backend, { _, _ -> error("Not a read") }, { true }).use { worker ->
            val decision = withTimeout(5000) { worker.agent.decide(input()) } as VoiceReasoningDecision.Delegate
            assertEquals("Inspect files read-only", decision.text)
            assertNull(received)
            val answer = withTimeout(5000) { requireNotNull(decision.resume).invoke("verified files") }
            assertEquals("Selected assistant analyzed the verified files.", (answer as VoiceReasoningDecision.Answer).text)
            try { decision.resume!!.invoke("replay"); fail("Continuation must be single use") }
            catch (_: IllegalStateException) { }
        }
    }

    @Test fun independentRequestsAreSerializedAndKeepToolConversationHistory() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        VoiceAssistantWorker(VoiceAssistantBackend { request, _ ->
            order += request.utterance
            if (request.utterance == "first") { started.complete(Unit); release.await() }
            request.utterance
        }, { _, _ -> error("No tool") }, { true }).use { worker ->
            val first = async { worker.agent.decide(input("first")) }
            started.await()
            val second = async { worker.agent.decide(input("second")) }
            delay(30)
            assertEquals(listOf("first"), order)
            release.complete(Unit)
            withTimeout(5000) { first.await(); second.await() }
            assertEquals(listOf("first", "second"), order)
        }
    }

    @Test fun secondTaskCannotReplayAnUncertainFirstAction() = runBlocking {
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val first = execute("delegate", buildJsonObject { put("text", "One task") })
            assertTrue(first.contains("uncertain"))
            val second = execute("delegate", buildJsonObject { put("text", "Repeat task") })
            assertTrue(second.contains("one_coding_task_per_request"))
            "The original task is uncertain; inspect the chat."
        }, { _, _ -> error("No read") }, { true }).use { worker ->
            val decision = withTimeout(5000) { worker.agent.decide(input()) } as VoiceReasoningDecision.Delegate
            val result = withTimeout(5000) { decision.resume!!.invoke(VoiceAssistantProtocol.error("uncertain")) }
            assertTrue(result is VoiceReasoningDecision.Answer)
        }
    }

    @Test fun responsesToolLoopNormalizesPartialReadSessionArguments() = runBlocking {
        var calls = 0
        val backend = VoiceResponsesAssistant(json, { history ->
            if (history.none { it.jsonObject["type"] == JsonPrimitive("function_call_output") })
                output(function("read_session", buildJsonObject { put("session_id", "ses_selected") }))
            else {
                assertTrue(history.last().toString().contains("verified-history"))
                output(message("Verified history from selected session"))
            }
        })
        VoiceAssistantWorker(backend, { name, args ->
            calls++
            assertEquals("read_session", name)
            assertEquals(JsonPrimitive("ses_selected"), args["session_id"])
            assertEquals(JsonNull, args["server_id"])
            assertEquals(JsonPrimitive(8), args["limit"])
            "{\"status\":\"ok\",\"messages\":[\"verified-history\"]}"
        }, { true }).use { worker ->
            val answer = withTimeout(5000) { worker.agent.decide(input()) } as VoiceReasoningDecision.Answer
            assertEquals(1, calls)
            assertFalse(answer.sessionBound)
            assertEquals("Verified history from selected session", answer.text)
        }
    }

    @Test fun invalidReadInResponsesReturnsToolErrorAndConversationRecovers() = runBlocking {
        var calls = 0
        val backend = VoiceResponsesAssistant(json, { history ->
            if (history.none { it.jsonObject["type"] == JsonPrimitive("function_call_output") })
                output(function("read_session", buildJsonObject { put("session_id", "../../private") }))
            else {
                assertTrue(history.last().toString().contains("invalid_tool_arguments"))
                output(message("I could not read that session."))
            }
        })
        VoiceAssistantWorker(backend, { _, _ -> calls++; error("No read expected") }, { true }).use { worker ->
            val answer = withTimeout(5000) { worker.agent.decide(input()) } as VoiceReasoningDecision.Answer
            assertEquals(0, calls)
            assertFalse(answer.sessionBound)
            assertEquals("I could not read that session.", answer.text)
        }
    }

    @Test fun malformedMixedResponseIsRejectedBeforeAnyValidToolExecutes() = runBlocking {
        var count = 0
        val backend = VoiceResponsesAssistant(json, {
            output(function("read_session", buildJsonObject { put("cursor", JsonNull) }),
                function("unregistered", buildJsonObject {}, "call_2"))
        })
        try { backend.run(input()) { _, _ -> count++; "no" }; fail("Unknown tool must reject complete batch") }
        catch (_: VoiceDelegationFailure) { }
        assertEquals(0, count)
    }

    @Test fun nativeMcpChecksServerSessionMetadataAndDeduplicatesOwnedCalls() = runBlocking {
        var count = 0
        val rpc = VoiceAssistantMcp(json, "ses_owned") { name, _ -> count++; "Result from $name" }
        fun request(id: Int, method: String, params: JsonObject = buildJsonObject {}) = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params)
        }
        rpc.reply(request(1, "initialize"))
        rpc.reply(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/initialized") })
        val tools = rpc.reply(request(2, "tools/list"))!!["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(setOf("connect_server", "disconnect_server", "reconnect_server", "local_runtime_status", "start_local_server", "stop_local_server", "restart_local_server", "reply_permission", "answer_question", "dismiss_question", "new_session_draft", "create_session", "list_models", "switch_model", "read_session", "list_requests", "session_status", "list_servers", "list_sessions", "search_sessions", "list_projects", "pin_session", "unpin_session", "open_session", "list_queued", "steer_queued", "cancel_queued", "send_message", "wait_for_session", "interrupt_session", "capture_app_screenshot", "send_call_log", "end_call", "delegate"), tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet())
        fun call(owner: String) = request(3, "tools/call", buildJsonObject {
            put("name", "read_session"); putJsonObject("arguments") { put("cursor", JsonNull) }
            putJsonObject("_meta") { put("ai.opencode/sessionID", owner) }
        })
        assertNotNull(rpc.reply(call("ses_other"))!!["error"])
        assertEquals(0, count)
        val first = rpc.reply(call("ses_owned"))
        assertNotNull(first!!["result"])
        assertEquals(first, rpc.reply(call("ses_owned")))
        assertEquals(1, count)
    }

    @Test fun assistantPermissionsExposeOnlyKnownToolsNotShellOrOtherSessions() {
        val permissions = reasoningPermissions("voice_" + "a".repeat(24))
        assertEquals(35, permissions.size)
        assertEquals(JsonPrimitive("deny"), permissions.first().jsonObject["effect"])
        assertEquals(setOf("connect_server", "disconnect_server", "reconnect_server", "local_runtime_status", "start_local_server", "stop_local_server", "restart_local_server", "reply_permission", "answer_question", "dismiss_question", "new_session_draft", "create_session", "list_models", "switch_model", "read_session", "list_requests", "session_status", "list_servers", "list_sessions", "search_sessions", "list_projects", "pin_session", "unpin_session", "open_session", "list_queued", "steer_queued", "cancel_queued", "send_message", "wait_for_session", "interrupt_session", "capture_app_screenshot", "send_call_log", "end_call", "delegate"), permissions.drop(1).map {
            assertEquals(JsonPrimitive("allow"), it.jsonObject["effect"])
            it.jsonObject["action"]!!.jsonPrimitive.content.removePrefix("voice_" + "a".repeat(24) + "_")
        }.toSet())
    }

    @Test fun newSpeechDoesNotCancelReasoningOrSilentlyHideItsAnswer() {
        var now = 0L
        var retired = 0
        val pending = mutableListOf<String>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No coding") }, { true }, { now },
            reason = { id, _ -> pending += id }, retireReasoning = { retired++ })
        fun transcript(id: String, text: String, start: Long, end: Long) = client.receive(buildJsonObject {
            put("type", "session.input_transcript.delta"); put("event_id", id); put("delta", text)
            put("start_ms", start); put("end_ms", end)
        })
        transcript("one", "Analyze", 10, 20)
        client.receive(buildJsonObject {
            put("type", "session.delegation.created"); put("event_id", "event"); put("offset_ms", 25)
            putJsonObject("delegation") { put("id", "task"); put("type", "delegation"); put("target", "client") }
        })
        now = 600; client.tick()
        assertEquals(listOf("task"), pending)
        transcript("two", "I am still here", 30, 40)
        assertEquals(0, retired)
        assertTrue(client.reasoningCurrent("task"))
        client.reasoned("task", VoiceReasoningDecision.Answer("Verified result"))
        val events = mutableListOf<JsonObject>()
        client.flush { events += it; true }
        assertEquals(JsonPrimitive("session.commentary.append"), events.single()["type"])
        assertTrue(events.single().toString().contains("Verified result"))
    }

    @Test fun russianLongAnswersKeepAllCodepointsAcrossBoundedAppends() {
        val text = "Проверенный результат: сохранена вся история. 😀\n".repeat(100)
        val events = VoiceLiveClientProtocol().updates("task", text, false, true)
        assertTrue(events.size > 1)
        val restored = events.joinToString("") { event ->
            assertEquals(JsonPrimitive("task"), event["delegation_id"])
            val content = event.getValue("content").jsonPrimitive.content
            assertTrue(content.toByteArray().size <= 480)
            content.substringAfter("\n")
        }
        assertEquals(text, restored)
        assertEquals(events.size, events.map { it["event_id"] }.distinct().size)
    }

    @Test fun completeToolRoundIsRetainedForFollowUpWithoutReexecutingRead() = runBlocking {
        var turn = 0
        var reads = 0
        val backend = VoiceResponsesAssistant(json, { history ->
            when (++turn) {
                1 -> output(function("read_session", buildJsonObject { put("cursor", JsonNull) }))
                2 -> output(message("Result 73"))
                else -> {
                    assertTrue(history.any { it.jsonObject["type"] == JsonPrimitive("function_call_output") && it.toString().contains("fact=73") })
                    output(message("Previously read 73"))
                }
            }
        })
        backend.run(input()) { _, _ -> reads++; "fact=73" }
        assertEquals("Previously read 73", backend.run(input("What was the count?")) { _, _ -> error("Must reuse retained context") })
        assertEquals(1, reads)
    }
    @Test fun historyProjectionRetainsToolOutcomesWithExplicitClippingAndExcludesReasoning() {
        val message = buildJsonObject {
            put("id", "msg_example"); put("type", "assistant")
            putJsonArray("content") {
                add(buildJsonObject { put("type", "reasoning"); put("text", "PRIVATE_REASONING") })
                add(buildJsonObject { put("type", "text"); put("text", "Observed build result") })
                add(buildJsonObject {
                    put("type", "tool"); put("name", "shell")
                    putJsonObject("state") {
                        put("status", "completed"); putJsonObject("input") { put("command", "run tests") }
                        putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", "731 tests passed. " + "x".repeat(900)) }) }
                    }
                })
            }
        }
        val projected = voiceAssistantMessage(message)
        assertFalse(projected.toString().contains("PRIVATE_REASONING"))
        val tool = projected.getValue("tools").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("completed"), tool["status"])
        assertTrue(tool["output"]!!.jsonPrimitive.content.startsWith("731 tests passed."))
        assertEquals(JsonPrimitive(true), tool["outputTruncated"])
    }

    @Test fun failedSessionReadCanBeExplainedWithoutPretendingTheAssistantSawSessionData() = runBlocking {
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val error = execute("read_session", buildJsonObject { put("cursor", JsonNull) })
            assertTrue(error.contains("stale_scope"))
            "The original session is no longer available."
        }, { _, _ -> throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE) }, { true }).use { worker ->
            val answer = withTimeout(5000) { worker.agent.decide(input()) } as VoiceReasoningDecision.Answer
            assertFalse(answer.sessionBound)
            assertTrue(answer.text.contains("no longer"))
        }
    }

}

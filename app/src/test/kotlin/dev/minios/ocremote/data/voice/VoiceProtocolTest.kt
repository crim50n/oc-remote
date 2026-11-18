package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

class VoiceProtocolTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun ticket(url: String, token: String = "short-token", expiry: Long = 2000000000) =
        VoiceTicket("websocket", url = url, token = token, expiresAt = expiry)

    @Test fun providerCredentialsAreEphemeralAndRestrictedToExactTlsEndpoints() {
        val openai = voiceSocketRequest(VoiceEngine.REALTIME, "gpt-realtime-2.1",
            ticket("wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1"), 1000)
        assertEquals("Bearer short-token", openai.header("Authorization"))
        assertEquals(1, openai.headers.size)
        val grok = voiceSocketRequest(VoiceEngine.GROK, "grok-voice-3.0",
            ticket("wss://api.x.ai/v1/realtime?model=grok-voice-3.0"), 1000)
        assertNull(grok.header("Authorization"))
        assertEquals("xai-client-secret.short-token", grok.header("Sec-WebSocket-Protocol"))
        val google = voiceSocketRequest(VoiceEngine.GEMINI, "gemini-3.8-live",
            ticket("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained", "auth_tokens/a/b"), 1000)
        assertTrue(google.headers.size == 0)
        assertEquals("auth_tokens/a/b", google.url.queryParameter("access_token"))
    }

    @Test fun endpointInjectionRedirectScopeAndExpiredTokensAreRejected() {
        for (url in listOf("ws://api.openai.com/v1/realtime?model=gpt-realtime",
            "wss://api.openai.com.evil.test/v1/realtime?model=gpt-realtime",
            "wss://api.openai.com:8443/v1/realtime?model=gpt-realtime",
            "wss://user:pass@api.openai.com/v1/realtime?model=gpt-realtime",
            "wss://api.openai.com/other?model=gpt-realtime",
            "wss://api.openai.com/v1/realtime?model=gpt-realtime&token=leak",
            "wss://api.openai.com/v1/realtime?model=wrong",
            "wss://api.openai.com/v1/realtime?model=gpt-realtime&model=gpt-realtime")) {
            try { voiceSocketRequest(VoiceEngine.REALTIME, "gpt-realtime", ticket(url), 1000); fail(url) }
            catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.PROTOCOL, e.reason) }
        }
        try {
            voiceSocketRequest(VoiceEngine.REALTIME, "gpt-realtime", ticket("wss://api.openai.com/v1/realtime?model=gpt-realtime", expiry = 1), 1000)
            fail()
        } catch (_: VoiceFailure) { }
    }

    @Test fun providerAudioFramesContainActualPcmAndCorrectRateNotWavOrFakeEvents() {
        val pcm = byteArrayOf(0, 0, 127, 0, -128, -1)
        for (engine in listOf(VoiceEngine.REALTIME, VoiceEngine.GROK)) {
            assertEquals(json.parseToJsonElement("""{"type":"input_audio_buffer.append","audio":"AAB/AID/"}"""), voiceAudio(engine, pcm))
            val decoded = voiceEvent(json, engine, """{"type":"response.output_audio.delta","delta":"AAB/AID/","item_id":"i","content_index":0}""")
            assertArrayEquals(pcm, decoded.audio.single())
            assertEquals("i", decoded.itemId)
            assertFalse(voiceEvent(json, engine, """{"type":"session.created"}""").ready)
            assertTrue(voiceEvent(json, engine, """{"type":"session.updated"}""").ready)
            assertTrue(voiceEvent(json, engine, """{"type":"input_audio_buffer.speech_started"}""").interrupted)
        }
        assertEquals(json.parseToJsonElement("""{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=16000","data":"AAB/AID/"}}}"""), voiceAudio(VoiceEngine.GEMINI, pcm))
        val google = voiceEvent(json, VoiceEngine.GEMINI, """{"serverContent":{"interrupted":true,"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAB/AID/"}},{"text":"Hi"}]}}}""")
        assertTrue(google.interrupted)
        assertArrayEquals(pcm, google.audio.single())
        assertEquals("Hi", google.transcript.first { it.text.isNotEmpty() }.text)
        assertTrue(voiceEvent(json, VoiceEngine.GEMINI, """{"setupComplete":{}}""").ready)
        assertTrue(voiceEvent(json, VoiceEngine.LIVE, """{"type":"session.started"}""").ready)
    }

    @Test fun malformedAndOversizedAudioFailsWithoutPayloadDiagnostics() {
        for (raw in listOf("""{"type":"error","error":{"message":"PRIVATE_TOKEN"}}""",
            """{"type":"response.output_audio.delta","delta":"PRIVATE_TOKEN"}""",
            """{"type":"response.output_audio.delta","delta":"AA=="}""", "[".repeat(1000),
            """{"type":"response.output_audio.delta","delta":"${"A".repeat(350004)}"}""")) {
            try { voiceEvent(json, VoiceEngine.REALTIME, raw); fail() }
            catch (e: VoiceFailure) { assertFalse(e.stackTraceToString().contains("PRIVATE_TOKEN")) }
        }
    }

    @Test fun absentAndNullErrorAllowOrdinaryReadyTranscriptAndResponseEnvelopes() {
        for (engine in VoiceEngine.entries) {
            for (suffix in listOf("", ""","error":null""")) {
                assertNull(voiceEvent(json, engine, """{"type":"ignored"$suffix}""").rejection)
            }
        }
        for (suffix in listOf("", ""","error":null""")) {
            assertTrue(voiceEvent(json, VoiceEngine.LIVE, """{"type":"session.started"$suffix}""").ready)
            assertEquals("hello", voiceEvent(json, VoiceEngine.LIVE,
                """{"type":"session.output_transcript.delta","delta":"hello"$suffix}""").transcript.single().text)
            assertNull(voiceEvent(json, VoiceEngine.LIVE,
                """{"type":"response.event","delegation_id":"del_1","event":{"type":"response.created","response":{"id":"resp_1"}}$suffix}""").rejection)
            assertTrue(voiceEvent(json, VoiceEngine.REALTIME,
                """{"type":"session.updated"$suffix}""").ready)
        }
    }

    @Test fun malformedNonNullErrorsAndMissingOrNullActualErrorFailClosed() {
        val malformed = listOf(
            """{"type":"error"}""",
            """{"type":"error","error":null}""",
            """{"type":"session.started","error":{}}""",
        ) + listOf("true", "0", "\"PRIVATE_TOKEN\"", "[]").map {
            """{"type":"error","error":$it}"""
        } + listOf(
            "type" to JsonObject(emptyMap()), "code" to JsonPrimitive(1),
            "message" to JsonArray(emptyList()), "event_id" to JsonPrimitive(false),
            "event_id" to JsonPrimitive(""), "event_id" to JsonPrimitive("x".repeat(257)),
        ).map { (field, value) ->
            buildJsonObject {
                put("type", "error")
                putJsonObject("error") { put("type", "invalid_request_error"); put(field, value) }
            }.toString()
        }
        for (raw in malformed) {
            try {
                voiceEvent(json, VoiceEngine.LIVE, raw, allowLiveRejections = true)
                fail(raw)
            } catch (e: VoiceFailure) {
                assertEquals(VoiceFailure.Reason.PROTOCOL, e.reason)
                assertFalse(e.stackTraceToString().contains("PRIVATE_TOKEN"))
            }
        }
    }

    @Test fun exactUpstreamRejectionUsesErrorEventIdThenRootFallbackAndRetainsOnlySafeMetadata() {
        val sample = """{"type":"error","client_event_id":"unrelated","error":{"type":"invalid_request_error","code":"conversation_already_has_active_response","message":"PRIVATE_TOKEN","event_id":"request_1"}}"""
        val rejection = requireNotNull(voiceEvent(json, VoiceEngine.LIVE, sample, allowLiveRejections = true).rejection)
        assertEquals("request_1", rejection.requestId)
        assertEquals("conversation_already_has_active_response", rejection.diagnostic.providerCode)
        assertEquals(VoiceFault.PROTOCOL, rejection.diagnostic.fault)
        assertFalse((rejection.toString() + rejection.diagnostic).contains("PRIVATE_TOKEN"))
        assertFalse(rejection.toString().contains("request_1"))
        for (eventId in listOf("", ""","event_id":null""")) {
            val fallback = voiceEvent(json, VoiceEngine.LIVE,
                """{"type":"error","client_event_id":"fallback","error":{"type":"invalid_request_error","code":null,"message":null$eventId}}""",
                allowLiveRejections = true)
            assertEquals("fallback", fallback.rejection?.requestId)
        }
        assertNull(voiceEvent(json, VoiceEngine.LIVE,
            """{"type":"error","error":{"type":"invalid_request_error"}}""",
            allowLiveRejections = true).rejection?.requestId)
    }

    @Test fun requestRejectionStillFailsDuringHandshakeStandaloneAndOtherEngines() {
        val raw = """{"type":"error","error":{"type":"invalid_request_error","code":"conversation_already_has_active_response","event_id":"request_1"}}"""
        for (engine in VoiceEngine.entries) {
            try { voiceEvent(json, engine, raw); fail(engine.name) }
            catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.CONNECTION, e.reason) }
            if (engine != VoiceEngine.LIVE) {
                try { voiceEvent(json, engine, raw, allowLiveRejections = true); fail(engine.name) }
                catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.CONNECTION, e.reason) }
            }
        }
    }

    @Test fun fatalCodesTypesAndUnknownErrorClassesAreNeverRecovered() {
        val errors = listOf("session_expired", "invalid_api_key", "insufficient_quota", "billing_hard_limit_reached")
            .map { """{"type":"invalid_request_error","code":"$it"}""" } +
            listOf("authentication_error", "permission_error", "server_error", "future_error")
                .map { """{"type":"$it","code":"conversation_already_has_active_response"}""" } +
            listOf("{}", """{"type":null,"code":null,"message":null,"event_id":null}""")
        for (error in errors) {
            try {
                voiceEvent(json, VoiceEngine.LIVE, """{"type":"error","error":$error}""", allowLiveRejections = true)
                fail(error)
            } catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.CONNECTION, e.reason) }
        }
    }

    @Test fun malformedRootCorrelationCannotBecomeRecoverableRejection() {
        for (id in listOf("null", "false", "[]", "\"\"", "\"${"x".repeat(257)}\"")) {
            try {
                voiceEvent(json, VoiceEngine.LIVE,
                    """{"type":"error","client_event_id":$id,"error":{"type":"invalid_request_error"}}""",
                    allowLiveRejections = true)
                fail(id)
            } catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.PROTOCOL, e.reason) }
        }
    }

    @Test fun officialNestedClientEventAliasIsLastFallbackWithSafePresenceMetadata() {
        val variants = listOf(
            Triple("", "", VoiceCorrelationSource.ERROR_CLIENT_EVENT_ID),
            Triple(""","client_event_id":"root"""", "", VoiceCorrelationSource.ROOT_CLIENT_EVENT_ID),
            Triple(""","client_event_id":"root"""", ""","event_id":"event"""", VoiceCorrelationSource.ERROR_EVENT_ID),
        )
        for ((root, event, source) in variants) {
            val result = requireNotNull(voiceEvent(json, VoiceEngine.LIVE,
                """{"type":"error"$root,"error":{"type":"invalid_request_error","client_event_id":"nested"$event}}""",
                allowLiveRejections = true).rejection)
            assertEquals(source, result.correlation.source)
            assertEquals(when (source) {
                VoiceCorrelationSource.ERROR_EVENT_ID -> "event"
                VoiceCorrelationSource.ROOT_CLIENT_EVENT_ID -> "root"
                else -> "nested"
            }, result.requestId)
            assertTrue(result.correlation.hasErrorClientEventId)
            assertEquals(root.isNotEmpty(), result.correlation.hasRootClientEventId)
            assertEquals(event.isNotEmpty(), result.correlation.hasErrorEventId)
            assertSame(result.correlation, result.atStage(VoiceStage.RTC_RECEIVE).correlation)
        }
        val nullable = requireNotNull(voiceEvent(json, VoiceEngine.LIVE,
            """{"type":"error","error":{"type":"invalid_request_error","event_id":null,"client_event_id":"nested"}}""",
            allowLiveRejections = true).rejection)
        assertEquals("nested", nullable.requestId)
        assertTrue(nullable.correlation.hasErrorEventId)
    }

    @Test fun malformedPresentCorrelationFieldsCannotRebindUsingNestedAliasOrOverride() {
        for (bad in listOf("false", "42", "[]", "{}", "\"\"", "\" \"", "\"${"x".repeat(257)}\"")) {
            for (raw in listOf(
                """{"type":"error","error":{"type":"invalid_request_error","event_id":$bad,"client_event_id":"nested"}}""",
                """{"type":"error","client_event_id":$bad,"error":{"type":"invalid_request_error","client_event_id":"nested"}}""",
                """{"type":"error","client_event_id":"root","error":{"type":"invalid_request_error","event_id":"event","client_event_id":$bad}}""",
            )) {
                try { voiceEvent(json, VoiceEngine.LIVE, raw, allowLiveRejections = true); fail() }
                catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.PROTOCOL, e.reason) }
            }
        }
        val missing = requireNotNull(voiceEvent(json, VoiceEngine.LIVE,
            """{"type":"error","error":{"type":"invalid_request_error","client_event_id":null}}""",
            allowLiveRejections = true).rejection)
        assertNull(missing.requestId)
        assertEquals(VoiceCorrelationSource.NONE, missing.correlation.source)
        assertTrue(missing.correlation.hasErrorClientEventId)
    }

    @Test fun nestedAliasNeverRecoversFatalErrorOrHandshake() {
        for (raw in listOf(
            """{"type":"error","error":{"type":"authentication_error","client_event_id":"nested"}}""",
            """{"type":"error","error":{"type":"invalid_request_error","code":"session_expired","client_event_id":"nested"}}""",
        )) {
            try { voiceEvent(json, VoiceEngine.LIVE, raw, allowLiveRejections = true); fail() }
            catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.CONNECTION, e.reason) }
        }
        try {
            voiceEvent(json, VoiceEngine.LIVE,
                """{"type":"error","error":{"type":"invalid_request_error","client_event_id":"nested"}}""")
            fail()
        } catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.CONNECTION, e.reason) }
    }

    @Test fun sessionShapesFollowActualEngineSchemasAndHaveNoChatSessionIdentity() {
        val live = voiceSession(VoiceEngine.LIVE, "instruction")
        assertEquals(buildJsonObject { put("type", "client") }, live["delegation"])
        assertNull(live["tools"])
        assertFalse(live.toString().contains("gpt-6.1-sol"))
        assertEquals("instruction", live["instructions"]!!.jsonPrimitive.content)
        assertFalse(live.toString().contains("sessionID"))
        val realtime = voiceSession(VoiceEngine.REALTIME, "instruction")
        assertEquals("realtime", realtime["type"]!!.jsonPrimitive.content)
        assertEquals("server_vad", realtime["audio"]!!.jsonObject["input"]!!.jsonObject["turn_detection"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val grok = voiceSession(VoiceEngine.GROK, "instruction")
        assertNull(grok["type"])
        assertEquals("server_vad", grok["turn_detection"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val google = voiceSetup(VoiceEngine.GEMINI, "gemini-3.8-live", voiceSession(VoiceEngine.GEMINI, "instruction"))
        assertEquals("models/gemini-3.8-live", google["setup"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        assertEquals(JsonArray(listOf(JsonPrimitive("AUDIO"))), google["setup"]!!.jsonObject["generationConfig"]!!.jsonObject["responseModalities"])
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun providerDeadlineReportsFailureButOwnerCancellationRemainsCancellation() = runTest {
        val deadline = async { try { voiceTimeout(100) { awaitCancellation() }; null } catch (e: Exception) { e } }
        advanceTimeBy(101); runCurrent()
        assertEquals(VoiceFailure.Reason.CONNECTION, (deadline.await() as VoiceFailure).reason)
        var cancelled = false
        val owner = launch {
            try { voiceTimeout(10000) { awaitCancellation() } }
            catch (_: CancellationException) { cancelled = true }
        }
        runCurrent(); owner.cancelAndJoin()
        assertTrue(cancelled)
    }
}

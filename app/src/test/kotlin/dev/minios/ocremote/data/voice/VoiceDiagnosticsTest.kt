package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.ui.screens.server.VoiceController
import dev.minios.ocremote.ui.screens.server.VoicePhase
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceDiagnosticsTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val secrets = listOf("sk_PRIVATE", "ek_PRIVATE", "Bearer PRIVATE", "SDP_PRIVATE",
        "TRANSCRIPT_PRIVATE", "https://private.example/?access_token=PRIVATE")

    @Test fun nestedMessagesSuppressedErrorsAndArbitraryFrameTextNeverEnterLogOrRetainedFailure() {
        val tls = SSLHandshakeException(secrets.joinToString(" "))
        tls.stackTrace = arrayOf(
            StackTraceElement("dev.minios.ocremote.secret", secrets[0], "VoiceWebRtc.kt", 132),
            StackTraceElement("dev.minios.ocremote.secret", "method", secrets[1], 99),
        )
        val outer = IOException(secrets.joinToString(" "), tls)
        outer.addSuppressed(IllegalArgumentException(secrets[4]))
        val retained = voiceFailure(outer, VoiceStage.BROKER_SESSION)
        assertNull(retained.cause)
        assertTrue(retained.suppressed.isEmpty())
        val safe = voiceDiagnostic(retained)
        assertEquals(VoiceFault.TLS, safe.fault)
        assertEquals(listOf("java.io.IOException", "javax.net.ssl.SSLHandshakeException"), safe.types)
        assertEquals(listOf("VoiceWebRtc.kt:132"), safe.locations)
        val output = voiceFailureLog(retained, VoiceTrace(VoiceStage.CALL_SETUP), CALL,
            VoiceCredentialSource.SERVER_BROKER, VoiceEngine.LIVE, "webrtc", true)
        assertTrue(output.contains("source=SERVER_BROKER engine=LIVE transport=webrtc coding=true"))
        assertTrue(output.contains("stage=BROKER_SESSION fault=TLS"))
        assertTrue(output.contains("call=$CALL"))
        assertRedacted(output + retained.stackTraceToString() + safe.toString())
    }

    @Test fun causeTraversalAndLocationsAreBoundedEvenForCycles() {
        val first = IOException(secrets[0])
        val second = IOException(secrets[1], first)
        first.initCause(second)
        assertEquals(2, voiceDiagnostic(first).types.size)
        var deep: Throwable = SocketTimeoutException(secrets[0])
        repeat(12) { deep = IOException(secrets[1], deep) }
        val snapshot = voiceDiagnostic(deep)
        assertEquals(4, snapshot.types.size)
        assertTrue(snapshot.locations.size <= 6)
        assertRedacted(snapshot.toString())
    }

    @Test fun secretBearingWrapperCannotEraseTypedHttpFailurePhaseOrStatus() {
        val underlying = voiceHttpFailure(429, VoiceStage.BROKER_SESSION)
        val wrapper = IllegalStateException(secrets.joinToString(" "), underlying)
        val safe = voiceFailure(wrapper, VoiceStage.CALL_SETUP)
        assertEquals(VoiceStage.BROKER_SESSION, safe.diagnostic.stage)
        assertEquals(VoiceFault.QUOTA, safe.diagnostic.fault)
        assertEquals(VoiceFailure.Reason.UNAVAILABLE, safe.reason)
        assertEquals(429, safe.diagnostic.httpStatus)
        assertRedacted(safe.diagnostic.toString() + safe.stackTraceToString())
        assertNull(safe.cause)
    }

    @Test fun everyPhaseBoundaryRetainsInnermostStageAndDoesNotTurnCancellationIntoFailure() = runTest {
        for (stage in VoiceStage.entries) {
            val trace = VoiceTrace(VoiceStage.CALL_SETUP)
            val failure = try {
                withContext(trace) {
                    voiceStage(VoiceStage.CALL_SETUP) {
                        voiceStage(stage) { throw SocketTimeoutException(secrets[0]) }
                    }
                }
            } catch (e: VoiceFailure) { e }
            assertEquals(stage, (failure as VoiceFailure).diagnostic.stage)
            assertEquals(when (stage) {
                VoiceStage.RESPONSE_PARSE -> VoiceFault.PROTOCOL
                VoiceStage.AUDIO_CAPTURE -> VoiceFault.MICROPHONE
                VoiceStage.AUDIO_PLAYBACK -> VoiceFault.AUDIO_PLAYBACK
                VoiceStage.AUDIO_FOCUS -> VoiceFault.AUDIO_FOCUS
                VoiceStage.AUDIO_ROUTE -> VoiceFault.AUDIO_ROUTE
                else -> VoiceFault.TIMEOUT
            }, failure.diagnostic.fault)
            assertEquals(stage, trace.stage)
            assertRedacted(failure.diagnostic.toString())
        }
        val cancellation = CancellationException(secrets[0])
        try { voiceStage(VoiceStage.PHONE_TOKEN) { throw cancellation } }
        catch (e: CancellationException) { assertSame(cancellation, e) }
    }

    @Test fun deadlineNamesTheStalledPhaseButParentCancellationStillPropagates() = runTest {
        val trace = VoiceTrace(VoiceStage.RTC_GATHER)
        try {
            withContext(trace) { voiceTimeout(10) { awaitCancellation() } }
            fail()
        } catch (e: VoiceFailure) {
            assertEquals(VoiceStage.RTC_GATHER, e.diagnostic.stage)
            assertEquals(VoiceFault.TIMEOUT, e.diagnostic.fault)
        }
        val job = launch(trace) { voiceTimeout(1000) { awaitCancellation() } }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    @Test fun providerCodesAreAnExactAllowlistNotAnEchoOfErrorMessagesOrArbitraryCodes() {
        for ((code, fault) in listOf("invalid_api_key" to VoiceFault.AUTH,
            "insufficient_quota" to VoiceFault.QUOTA, "model_not_found" to VoiceFault.UNSUPPORTED,
            "server_error" to VoiceFault.UNAVAILABLE)) {
            val root = buildJsonObject {
                putJsonObject("error") { put("code", code); put("message", secrets.joinToString(" ")) }
            }
            val failure = voiceProviderFailure(root)
            assertEquals(code, failure.diagnostic.providerCode)
            assertEquals(fault, failure.diagnostic.fault)
            assertRedacted(failure.diagnostic.toString() + failure.stackTraceToString())
        }
        for (code in secrets + "invalid_api_key_sk_PRIVATE") {
            val root = buildJsonObject { putJsonObject("error") { put("code", code); put("message", code) } }
            assertNull(voiceProviderFailure(root).diagnostic.providerCode)
        }
        try {
            voiceEvent(json, VoiceEngine.LIVE,
                """{"type":"error","error":{"code":"invalid_api_key","message":"sk_PRIVATE"}}""")
            fail()
        } catch (e: VoiceFailure) {
            assertEquals(VoiceFault.AUTH, e.diagnostic.fault)
            assertEquals("invalid_api_key", e.diagnostic.providerCode)
            assertRedacted(e.diagnostic.toString())
        }
    }

    @Test fun liveRejectionMetadataRetainsReceiveStageWithoutProviderMessageOrEventId() {
        val raw = buildJsonObject {
            put("type", "error")
            put("client_event_id", "PRIVATE_CLIENT_EVENT")
            putJsonObject("error") {
                put("type", "invalid_request_error")
                put("code", "conversation_already_has_active_response")
                put("event_id", "PRIVATE_REQUEST_EVENT")
                put("message", secrets.joinToString(" "))
            }
        }.toString()
        val rejection = requireNotNull(voiceEvent(json, VoiceEngine.LIVE, raw, allowLiveRejections = true).rejection)
            .atStage(VoiceStage.RTC_RECEIVE)
        assertEquals(VoiceStage.RTC_RECEIVE, rejection.diagnostic.stage)
        assertEquals(VoiceStage.RTC_RECEIVE, rejection.atStage(VoiceStage.DELEGATION_MEDIA).diagnostic.stage)
        assertEquals("conversation_already_has_active_response", rejection.diagnostic.providerCode)
        val retained = rejection.toString() + rejection.diagnostic.fields()
        assertFalse(retained.contains("PRIVATE_CLIENT_EVENT"))
        assertFalse(retained.contains("PRIVATE_REQUEST_EVENT"))
        assertRedacted(retained)
    }

    @Test fun fatalLiveProviderErrorKeepsOriginalReceiveStageAndSafeCode() {
        val raw = """{"type":"error","error":{"type":"invalid_request_error","code":"session_expired","message":"sk_PRIVATE","event_id":"PRIVATE_EVENT"}}"""
        try {
            voiceBoundary(VoiceStage.RTC_RECEIVE) {
                voiceEvent(json, VoiceEngine.LIVE, raw, allowLiveRejections = true)
            }
            fail()
        } catch (e: VoiceFailure) {
            assertEquals(VoiceStage.RTC_RECEIVE, e.diagnostic.stage)
            assertEquals("session_expired", e.diagnostic.providerCode)
            assertEquals(VoiceFault.AUTH, e.diagnostic.fault)
            assertFalse(e.diagnostic.fields().contains("PRIVATE_EVENT"))
            assertRedacted(e.diagnostic.fields() + e.stackTraceToString())
        }
    }

    @Test fun nestedAliasCorrelationAndParameterTelemetryNeverEchoProviderFields() {
        for ((parameter, category) in listOf(
            "tools" to VoiceErrorParameter.TOOLS, "delegation.responses.tools" to VoiceErrorParameter.TOOLS,
            "instructions" to VoiceErrorParameter.INSTRUCTIONS, "item" to VoiceErrorParameter.RESPONSE,
            secrets.joinToString(" ") to VoiceErrorParameter.OTHER,
        )) {
            val envelope = buildJsonObject {
                put("type", "error")
                putJsonObject("error") {
                    put("type", "invalid_request_error")
                    put("message", secrets.joinToString(" "))
                    put("client_event_id", "PRIVATE_CORRELATION")
                    put("param", parameter)
                }
            }
            val rejection = requireNotNull(voiceEvent(json, VoiceEngine.LIVE, envelope.toString(),
                allowLiveRejections = true).rejection).atStage(VoiceStage.RTC_RECEIVE)
            assertEquals(category, rejection.correlation.parameter)
            assertEquals(VoiceCorrelationSource.ERROR_CLIENT_EVENT_ID, rejection.correlation.source)
            val safe = rejection.correlation.fields() + rejection.diagnostic.fields() + rejection
            assertFalse(safe.contains("PRIVATE_CORRELATION"))
            assertRedacted(safe)
        }
    }

    @Test fun timeoutClassificationAndElapsedBudgetSurviveOuterFailureBoundaries() {
        val original = VoiceFailure(VoiceFailure.Reason.CONNECTION,
            VoiceDiagnostic(VoiceStage.DELEGATION_MEDIA, VoiceFault.TIMEOUT,
                watchdog = VoiceWatchdog.UNFINISHED_RESPONSE, elapsedMs = 60_000))
        val failure = voiceFailure(original, VoiceStage.RTC_RECEIVE)
        assertEquals(VoiceStage.DELEGATION_MEDIA, failure.diagnostic.stage)
        assertEquals(VoiceFault.TIMEOUT, failure.diagnostic.fault)
        assertEquals(VoiceWatchdog.UNFINISHED_RESPONSE, failure.diagnostic.watchdog)
        assertTrue(failure.diagnostic.fields().contains("watchdog=UNFINISHED_RESPONSE elapsedMs=60000"))
        assertTrue(failure.diagnostic.copy(elapsedMs = Long.MAX_VALUE).fields().contains("elapsedMs=300000"))
        assertRedacted(failure.diagnostic.fields())
    }

    @Test fun providerReasonCategoriesPreserveUsefulCodeMeaningWithoutEchoingUnknownCodes() {
        for ((code, reason) in listOf(
            "invalid_function_parameters" to VoiceProviderReason.TOOL_SCHEMA,
            "unsupported_parameter" to VoiceProviderReason.UNSUPPORTED_PARAMETER,
            "unknown_parameter" to VoiceProviderReason.UNKNOWN_PARAMETER,
            "context_length_exceeded" to VoiceProviderReason.INPUT_LIMIT,
            "invalid_function_parameters_sk_PRIVATE" to VoiceProviderReason.OTHER,
            secrets.joinToString(" ") to VoiceProviderReason.OTHER,
        )) {
            val root = buildJsonObject {
                put("type", "error")
                putJsonObject("error") {
                    put("type", "invalid_request_error"); put("code", code)
                    put("message", secrets.joinToString(" "))
                }
            }
            val rejection = requireNotNull(voiceEvent(json, VoiceEngine.LIVE, root.toString(),
                allowLiveRejections = true).rejection)
            val detail = requireNotNull(rejection.diagnostic.providerDetail)
            assertEquals(VoiceProviderCodeSource.TYPE, detail.codeSource)
            assertEquals(VoiceJsonShape.STRING, detail.codeShape)
            assertEquals(reason, detail.reason)
            assertEquals(if (reason == VoiceProviderReason.OTHER) VoiceProviderReasonSource.NONE
                else VoiceProviderReasonSource.CODE, detail.reasonSource)
            assertEquals("invalid_request_error", rejection.diagnostic.providerCode)
            assertRedacted(rejection.diagnostic.toString() + rejection.diagnostic.fields())
        }
        val empty = voiceProviderFailure(buildJsonObject {
            putJsonObject("error") { put("type", "invalid_request_error") }
        })
        assertEquals(VoiceJsonShape.ABSENT, empty.diagnostic.providerDetail?.codeShape)
        assertEquals(VoiceProviderReason.ABSENT, empty.diagnostic.providerDetail?.reason)
    }

    @Test fun providerMessageClassificationIsOnlyABoundedDiagnosticHintNotFatalityOrContent() {
        for ((prefix, reason) in listOf(
            "Invalid schema for function" to VoiceProviderReason.TOOL_SCHEMA,
            "Unsupported parameter:" to VoiceProviderReason.UNSUPPORTED_PARAMETER,
            "Unknown parameter:" to VoiceProviderReason.UNKNOWN_PARAMETER,
            "You do not have access to the model" to VoiceProviderReason.MODEL_ACCESS,
            "This model's maximum context length" to VoiceProviderReason.INPUT_LIMIT,
            "Unrecognized error" to VoiceProviderReason.OTHER,
        )) {
            val root = buildJsonObject {
                put("type", "error")
                putJsonObject("error") {
                    put("type", "invalid_request_error"); put("code", JsonNull)
                    put("message", "$prefix ${secrets.joinToString(" ")}")
                }
            }
            val rejection = requireNotNull(voiceEvent(json, VoiceEngine.LIVE, root.toString(),
                allowLiveRejections = true).rejection)
            val detail = requireNotNull(rejection.diagnostic.providerDetail)
            assertEquals(VoiceJsonShape.NULL, detail.codeShape)
            assertEquals(reason, detail.reason)
            assertEquals(if (reason == VoiceProviderReason.OTHER) VoiceProviderReasonSource.NONE
                else VoiceProviderReasonSource.MESSAGE, detail.reasonSource)
            assertNull(rejection.requestId)
            assertRedacted(rejection.diagnostic.fields() + detail + rejection)
        }
        val hostile = buildJsonObject {
            putJsonObject("error") {
                put("type", "invalid_request_error")
                put("message", "sk_PRIVATE".repeat(2000) + "Unknown parameter:")
            }
        }
        assertEquals(VoiceProviderReason.OTHER, voiceProviderFailure(hostile).diagnostic.providerDetail?.reason)
    }

    @Test fun liveEventVocabularyAndShapeDiagnosticsNeverRetainWireNamesIdsOrArguments() {
        for ((type, kind) in listOf(
            "response.in_progress" to VoiceLiveEventKind.IN_PROGRESS,
            "response.output_item.added" to VoiceLiveEventKind.OUTPUT_ITEM_ADDED,
            "response.function_call_arguments.done" to VoiceLiveEventKind.ARGUMENTS_DONE,
            "response.done" to VoiceLiveEventKind.DONE,
            "response.completed" to VoiceLiveEventKind.COMPLETED,
            secrets.joinToString(" ") to VoiceLiveEventKind.OTHER,
        )) {
            val root = buildJsonObject {
                put("type", "response.event")
                putJsonObject("event") {
                    put("type", type); put("response_id", "PRIVATE_RESPONSE")
                    putJsonObject("response") { put("id", "PRIVATE_NESTED_RESPONSE") }
                    putJsonObject("item") {
                        put("type", "function_call"); put("name", "PRIVATE_TOOL")
                        putJsonObject("arguments") { put("text", secrets.joinToString(" ")) }
                    }
                }
            }
            val diagnostic = voiceLiveEventDiagnostic(root)
            assertEquals(kind, diagnostic.kind)
            assertEquals(VoiceJsonShape.OBJECT, diagnostic.argumentsShape)
            assertEquals(VoiceJsonShape.OBJECT, diagnostic.responseShape)
            assertTrue(diagnostic.functionItem)
            assertTrue(diagnostic.hasEventResponseId)
            assertTrue(diagnostic.hasNestedResponseId)
            assertFalse(diagnostic.fields().contains("PRIVATE_"))
            assertRedacted(diagnostic.toString() + diagnostic.fields())
        }
        for ((value, shape) in listOf(
            JsonNull to VoiceJsonShape.NULL, JsonPrimitive("PRIVATE_EVENT") to VoiceJsonShape.STRING,
            JsonPrimitive(false) to VoiceJsonShape.BOOLEAN, JsonPrimitive(1) to VoiceJsonShape.NUMBER,
            JsonArray(emptyList()) to VoiceJsonShape.ARRAY,
        )) {
            val diagnostic = voiceLiveEventDiagnostic(buildJsonObject { put("event", value) })
            assertEquals(VoiceLiveEventKind.MISSING_TYPE, diagnostic.kind)
            assertEquals(shape, diagnostic.eventShape)
            assertFalse(diagnostic.toString().contains("PRIVATE_EVENT"))
        }
    }

    @Test fun actualBrokerHttpFailuresRetainStatusAndOnlyKnownProviderCode() = runBlocking {
        for ((status, fault) in listOf(401 to VoiceFault.AUTH, 403 to VoiceFault.AUTH,
            429 to VoiceFault.QUOTA, 404 to VoiceFault.UNSUPPORTED, 503 to VoiceFault.UNAVAILABLE,
            400 to VoiceFault.UNSUPPORTED, 500 to VoiceFault.UNSUPPORTED)) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
                else FixtureResponse("""{"error":{"code":"model_not_found","message":"sk_PRIVATE SDP_PRIVATE"}}""", status)
            }
            VoiceApi(json, voiceEngineFactory(engine)).use { api ->
                try { api.session(ServerConnection("https://fixture.example", "Bearer PRIVATE"),
                    "gpt-live-1", voiceSession(VoiceEngine.LIVE, ""), "webrtc", "SDP_PRIVATE") { true }; fail() }
                catch (e: VoiceFailure) {
                    assertEquals(VoiceStage.BROKER_SESSION, e.diagnostic.stage)
                    assertEquals(status, e.diagnostic.httpStatus)
                    assertEquals(fault, e.diagnostic.fault)
                    assertEquals("model_not_found", e.diagnostic.providerCode)
                    assertRedacted(e.diagnostic.toString() + e.stackTraceToString())
                }
            }
        }
    }

    @Test fun malformedOrOversizeHttpErrorBodyCannotHideKnownHttpStatusOrLeakContent() = runBlocking {
        for (body in listOf("sk_PRIVATE", """{"error":{"code":"sk_PRIVATE","message":"ek_PRIVATE"}}""",
            """{"error":{"message":"${"sk_PRIVATE".repeat(5000)}"}}""")) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
                else FixtureResponse(body, 429)
            }
            VoiceApi(json, voiceEngineFactory(engine)).use { api ->
                try { api.models(ServerConnection("https://fixture.example", null)) { true }; fail() }
                catch (e: VoiceFailure) {
                    assertEquals(429, e.diagnostic.httpStatus)
                    assertEquals(VoiceFault.QUOTA, e.diagnostic.fault)
                    assertNull(e.diagnostic.providerCode)
                    assertRedacted(e.diagnostic.toString())
                }
            }
        }
    }

    @Test fun actualBrokerDiscoveryTransportAndResponseParseFailuresRemainDistinct() = runBlocking {
        for (atDiscovery in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                if (!atDiscovery && request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
                else throw SSLHandshakeException(secrets.joinToString(" "))
            }
            VoiceApi(json, voiceEngineFactory(engine)).use { api ->
                try { api.models(ServerConnection("https://fixture.example", null)) { true }; fail() }
                catch (e: VoiceFailure) {
                    assertEquals(if (atDiscovery) VoiceStage.BROKER_DISCOVERY else VoiceStage.CATALOG, e.diagnostic.stage)
                    assertEquals(VoiceFault.TLS, e.diagnostic.fault)
                    assertRedacted(e.diagnostic.toString())
                }
            }
        }
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
            else FixtureResponse("""{"data":{"transport":{"token":"ek_PRIVATE"}}}""")
        }
        VoiceApi(json, voiceEngineFactory(engine)).use { api ->
            try { api.session(ServerConnection("https://fixture.example", null),
                "gpt-live-1", voiceSession(VoiceEngine.LIVE, ""), "webrtc", "SDP_PRIVATE") { true }; fail() }
            catch (e: VoiceFailure) {
                assertEquals(VoiceStage.RESPONSE_PARSE, e.diagnostic.stage)
                assertEquals(VoiceFailure.Reason.PROTOCOL, e.reason)
                assertEquals(VoiceFault.PROTOCOL, e.diagnostic.fault)
                assertRedacted(e.diagnostic.toString())
            }
        }
    }

    @Test fun brokerDiscoveryAuthRetainsHttpInsteadOfBecomingGenericNetworkFailure() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { FixtureResponse("""{"message":"sk_PRIVATE"}""", 401) }
        VoiceApi(json, voiceEngineFactory(engine)).use { api ->
            try { api.models(ServerConnection("https://fixture.example", "Bearer PRIVATE")) { true }; fail() }
            catch (e: VoiceFailure) {
                assertEquals(VoiceFailure.Reason.AUTH, e.reason)
                assertEquals(VoiceFault.AUTH, e.diagnostic.fault)
                assertEquals(401, e.diagnostic.httpStatus)
                assertEquals(VoiceStage.BROKER_DISCOVERY, e.diagnostic.stage)
                assertRedacted(e.diagnostic.toString())
            }
        }
    }

    @Test fun streamingReadTransportFailureSurvivesSharedParserWithoutRetainingItsCause() = runTest {
        val input = object : java.io.Reader() {
            override fun close() = Unit
            override fun read(buffer: CharArray, offset: Int, length: Int): Int =
                throw SSLHandshakeException(secrets.joinToString(" "))
        }
        try {
            voiceStage(VoiceStage.RESPONSE_PARSE) {
                dev.minios.ocremote.data.api.readV2Response(json,
                    voiceResponseReader(input, VoiceStage.BROKER_SESSION), "voice")
            }
            fail()
        } catch (e: VoiceFailure) {
            assertEquals(VoiceStage.BROKER_SESSION, e.diagnostic.stage)
            assertEquals(VoiceFault.TLS, e.diagnostic.fault)
            assertEquals(VoiceFailure.Reason.CONNECTION, e.reason)
            assertTrue(e.diagnostic.types.contains("javax.net.ssl.SSLHandshakeException"))
            assertNull(e.cause)
            assertRedacted(e.diagnostic.toString() + e.stackTraceToString())
        }
        try {
            voiceStage(VoiceStage.RESPONSE_PARSE) {
                dev.minios.ocremote.data.api.readV2Response(json, "sk_PRIVATE".reader(), "voice")
            }
            fail()
        } catch (e: VoiceFailure) {
            assertEquals(VoiceStage.RESPONSE_PARSE, e.diagnostic.stage)
            assertEquals(VoiceFault.PROTOCOL, e.diagnostic.fault)
            assertEquals(VoiceFailure.Reason.PROTOCOL, e.reason)
            assertRedacted(e.diagnostic.toString())
        }
    }

    @Test fun actualPhoneTokenFailureRetainsPhaseHttpAndAllowlistedCodeNotCredentials() = runBlocking {
        val engine = FixtureEngine {
            FixtureResponse("""{"error":{"code":"insufficient_quota","message":"sk_PRIVATE ek_PRIVATE"}}""", 429)
        }
        PhoneVoiceKey.fromUserInput("sk_PRIVATE".toCharArray()).use { key ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
                try { api.session(key, "gpt-realtime", voiceSession(VoiceEngine.REALTIME, ""), "websocket") { true }; fail() }
                catch (e: VoiceFailure) {
                    assertEquals(VoiceStage.PHONE_TOKEN, e.diagnostic.stage)
                    assertEquals(429, e.diagnostic.httpStatus)
                    assertEquals(VoiceFault.QUOTA, e.diagnostic.fault)
                    assertEquals("insufficient_quota", e.diagnostic.providerCode)
                    assertRedacted(e.diagnostic.toString())
                }
            }
        }
    }

    @Test fun closedPhoneKeyRetainsCredentialAuthClassificationBeforeAnyHttpCall() = runBlocking {
        val engine = FixtureEngine { error("No HTTP request is permitted") }
        val key = PhoneVoiceKey.fromUserInput("sk_PRIVATE".toCharArray()).also { it.close() }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
            try { api.session(key, "gpt-realtime", voiceSession(VoiceEngine.REALTIME, ""), "websocket") { true }; fail() }
            catch (e: VoiceFailure) {
                assertEquals(VoiceFailure.Reason.AUTH, e.reason)
                assertEquals(VoiceFault.AUTH, e.diagnostic.fault)
                assertEquals(VoiceStage.CREDENTIAL, e.diagnostic.stage)
                assertTrue(e.diagnostic.types.contains(PhoneVoiceKeyFailure::class.java.name))
                assertNull(e.cause)
                assertRedacted(e.diagnostic.toString() + e.stackTraceToString())
            }
            assertTrue(engine.requests.isEmpty())
        }
    }

    @Test fun controllerEmitsSanitizedErrorAtActualInnerStageAndRetainsItsExistingUiReason() = runTest {
        val logs = mutableListOf<String>()
        val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
        val controller = VoiceController(this, { VoiceModels(listOf(model), model.model) },
            { _, _, _, _, _, _, _ ->
                voiceStage(VoiceStage.RTC_REMOTE_SDP) { throw IOException(secrets.joinToString(" ")) }
            }, { true }, { 1 }, logs::add).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertEquals(VoiceFailure.Reason.CONNECTION, controller.state.value.error)
        assertEquals(1, logs.size)
        val log = logs.single()
        assertTrue(log.contains("stage=RTC_REMOTE_SDP fault=NETWORK"))
        assertTrue(log.contains("source=PHONE_OPENAI_KEY engine=LIVE transport=webrtc coding=false"))
        assertTrue(log.contains("types=java.io.IOException"))
        assertRedacted(log)
        controller.close()
    }

    @Test fun controllerWatchdogReportsLastSetupPhaseAndCancellationDoesNotLog() = runTest {
        val logs = mutableListOf<String>()
        val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
        val controller = VoiceController(this, { VoiceModels(listOf(model), model.model) },
            { _, _, _, _, _, _, _ -> voiceStage(VoiceStage.BROKER_SESSION) { awaitCancellation() } },
            { true }, { 1 }, logs::add).apply { credentialReady(true) }
        controller.open(); runCurrent()
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        advanceTimeBy(60_001); runCurrent()
        assertTrue(logs.single().contains("stage=BROKER_SESSION fault=TIMEOUT"))
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        controller.stop(); runCurrent()
        assertEquals(1, logs.size)
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        controller.close()
    }

    private fun assertRedacted(text: String) { secrets.forEach { assertFalse("Secret escaped", text.contains(it)) } }

    companion object {
        private const val CALL = "bc1a2abc-1234-4abc-9abc-a1b2c3d4e5f6"
    }
}

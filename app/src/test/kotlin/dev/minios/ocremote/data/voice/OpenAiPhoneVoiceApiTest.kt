package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.jsonBody
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class OpenAiPhoneVoiceApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val model = "gpt-realtime-2.1"
    private val session = voiceSession(VoiceEngine.REALTIME, "Fixture only")
    private val now = 2_000_000_000_000L
    private val offer = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
    private val answer = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=setup:active\r\n"

    private fun credential(
        value: String = "ek_EPHEMERAL_SECRET",
        expires: Long = now / 1000 + 60,
        type: String = "realtime",
        responseModel: String = model,
    ) = """{"value":"$value","expires_at":$expires,"session":{"id":"sess_fixture","type":"$type","model":"$responseModel"}}"""

    @Test fun everyListedPhoneModelIsSentExactlyWithoutDefaultOrFallbackSubstitution() = runBlocking {
        for (selected in OpenAiPhoneVoiceApi.REALTIME_MODELS) {
            val engine = FixtureEngine { request ->
                assertEquals(selected, request.jsonBody(json)["session"]!!.jsonObject["model"]!!.jsonPrimitive.content)
                FixtureResponse(credential(responseModel = selected))
            }
            PhoneVoiceKey.fromUserInput("sk_SYNTHETIC".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                    val ticket = api.session(key, selected, session, "websocket") { true }
                    val request = voiceSocketRequest(VoiceEngine.REALTIME, selected, ticket, now)
                    assertEquals(selected, request.url.queryParameter("model"))
                    assertEquals(1, engine.requests.size)
                }
            }
        }
    }

    @Test fun websocketExchangesOnlyAtAllowlistedHttpsAndReusesExistingTicketRequest() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            assertEquals(URLProtocol.HTTPS, request.url.protocol)
            assertEquals(443, request.url.port)
            assertEquals("/v1/realtime/client_secrets", request.url.encodedPath)
            assertTrue(request.url.parameters.isEmpty())
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("Bearer sk_PHONE_SECRET", request.headers[HttpHeaders.Authorization])
            assertEquals("no-store", request.headers[HttpHeaders.CacheControl])
            assertNull(request.headers["Cookie"])
            assertNull(request.headers["x-opencode-directory"])
            assertNull(request.headers["x-opencode-workspace"])
            assertNull(request.headers["OpenAI-Beta"])
            val body = request.jsonBody(json)
            assertEquals(setOf("expires_after", "session"), body.keys)
            assertEquals(buildJsonObject { put("anchor", "created_at"); put("seconds", 60) }, body["expires_after"])
            assertEquals(JsonObject(session + ("model" to JsonPrimitive(model))), body["session"])
            assertFalse(body.toString().contains("PHONE_SECRET"))
            FixtureResponse(credential())
        }
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                val ticket = api.session(key, model, session, "websocket") { true }
                assertEquals("VoiceTicket(redacted)", ticket.toString())
                val request = voiceSocketRequest(VoiceEngine.REALTIME, model, ticket, now)
                assertEquals("https://api.openai.com/v1/realtime?model=$model", request.url.toString())
                assertEquals("Bearer ek_EPHEMERAL_SECRET", request.header("Authorization"))
                assertFalse(request.headers.toString().contains("sk_PHONE"))
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun webrtcUsesOnlyEphemeralKeyAndDocumentedRawSdpVariant() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("https", request.url.protocol.name)
            assertEquals("api.openai.com", request.url.host)
            assertTrue(request.url.parameters.isEmpty()) // No undocumented dcid query.
            when (request.url.encodedPath) {
                "/v1/realtime/client_secrets" -> FixtureResponse(credential())
                "/v1/realtime/calls" -> {
                    assertEquals("Bearer ek_EPHEMERAL_SECRET", request.headers[HttpHeaders.Authorization])
                    assertEquals("application/sdp", request.body.contentType.toString())
                    assertEquals(offer, (request.body as OutgoingContent.ByteArrayContent).bytes().toString(Charsets.UTF_8))
                    FixtureResponse(answer, 201, headersOf(HttpHeaders.ContentType, "application/sdp"))
                }
                else -> error("Unexpected endpoint")
            }
        }
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                val ticket = api.session(key, model, session, "webrtc", offer) { true }
                assertEquals(answer, ticket.sdp)
                assertNull(ticket.token)
                assertNull(ticket.url)
                assertEquals(2, engine.requests.size)
            }
        }
    }

    @Test fun rejectsUnimplementedProviderModelAndTransportBeforeReadingKeyOrSending() = runBlocking {
        val engine = FixtureEngine { error("No calls permitted") }
        val key = PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).also { it.close() }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
            for ((unsupportedModel, transport) in listOf(
                "gpt-live-unsupported" to "webrtc", "grok-voice" to "websocket",
                "gemini-3.8-live" to "websocket", "gpt-realtime-invented" to "websocket",
                "gpt-4o-realtime-preview" to "websocket", model to "http",
            )) {
                failure(VoiceFailure.Reason.UNSUPPORTED) {
                    api.session(key, unsupportedModel, session, transport, offer) { true }
                }
            }
            assertTrue(engine.requests.isEmpty())
        }
    }

    @Test fun neverFollows307Or308AtEitherExchangeStage() = runBlocking {
        for (status in listOf(307, 308)) for (redirectCalls in listOf(false, true)) {
            val engine = FixtureEngine { request ->
                assertEquals("api.openai.com", request.url.host)
                if (redirectCalls && request.url.encodedPath == "/v1/realtime/client_secrets")
                    FixtureResponse(credential())
                else FixtureResponse("sk_PHONE_SECRET", status,
                    headersOf("Location", "https://configured-opencode.example/collect"))
            }
            PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                    failure(VoiceFailure.Reason.CONNECTION) {
                        api.session(key, model, session, "webrtc", offer) { true }
                    }
                }
            }
            assertEquals(if (redirectCalls) 2 else 1, engine.requests.size)
        }
    }

    @Test fun rejectsExpiredNearlyExpiredAndUnexpectedLongLivedCredentials() = runBlocking {
        for (seconds in listOf(-1, 0, 5, 66, 7200)) {
            val engine = FixtureEngine { FixtureResponse(credential(expires = now / 1000 + seconds)) }
            PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                    failure(if (seconds <= 5) VoiceFailure.Reason.AUTH else VoiceFailure.Reason.PROTOCOL) {
                        api.session(key, model, session, "webrtc", offer) { true }
                    }
                }
            }
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun expiredBetweenMintAndMediaNeverProducesATicketOrSdpPost() = runBlocking {
        var time = now
        val engine = FixtureEngine { time += 57_000; FixtureResponse(credential()) }
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { time }.use { api ->
                failure(VoiceFailure.Reason.AUTH) { api.session(key, model, session, "webrtc", offer) { true } }
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun slowOutboundHandshakeDoesNotRejectFreshProviderCredential() = runBlocking {
        var time = now
        val engine = FixtureEngine {
            time += 15_000
            FixtureResponse(credential(expires = time / 1000 + 60))
        }
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { time }.use { api ->
                val ticket = api.session(key, model, session, "websocket") { true }
                assertEquals(time / 1000 + 60, ticket.expiresAt)
            }
        }
    }

    @Test fun malformedLegacyUnsupportedAndDuplicateResponseShapesFailClosedWithoutSecrets() = runBlocking {
        val bodies = listOf(
            """{"client_secret":{"value":"ek_EPHEMERAL_SECRET","expires_at":2000000060}}""",
            """{"data":${credential()}}""",
            credential(value = "sk_PHONE_SECRET"),
            credential(type = "transcription"),
            credential(responseModel = "gpt-live-1"),
            credential().replace("2000000060", "\"2000000060\""),
            credential().replace("\"value\":", "\"value\":\"ek_OTHER\",\"value\":"),
            credential().replace("\"id\":\"sess_fixture\"", "\"id\":null"),
            "[".repeat(40) + "EPHEMERAL_SECRET",
            credential().replace("sess_fixture", "x".repeat(300_000)),
        )
        for (body in bodies) {
            val engine = FixtureEngine { FixtureResponse(body) }
            PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                    failure(VoiceFailure.Reason.PROTOCOL) { api.session(key, model, session, "websocket") { true } }
                }
            }
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun providerErrorsMapToSafeReasonsWithoutEchoOrCause() = runBlocking {
        for ((status, reason) in listOf(
            401 to VoiceFailure.Reason.AUTH, 403 to VoiceFailure.Reason.AUTH,
            404 to VoiceFailure.Reason.UNSUPPORTED, 405 to VoiceFailure.Reason.UNSUPPORTED,
            429 to VoiceFailure.Reason.UNAVAILABLE, 503 to VoiceFailure.Reason.UNAVAILABLE,
            500 to VoiceFailure.Reason.CONNECTION,
        )) {
            val engine = FixtureEngine { FixtureResponse("""{"error":"sk_PHONE_SECRET ek_EPHEMERAL_SECRET"}""", status) }
            PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                    failure(reason) { api.session(key, model, session, "websocket") { true } }
                }
            }
        }
    }

    @Test fun transportErrorsAndClosedKeyNeverExposeTheirOriginalDiagnostic() = runBlocking {
        val engine = FixtureEngine { throw IOException("sk_PHONE_SECRET ek_EPHEMERAL_SECRET") }
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                failure(VoiceFailure.Reason.CONNECTION) { api.session(key, model, session, "websocket") { true } }
                key.close()
                failure(VoiceFailure.Reason.AUTH) { api.session(key, model, session, "websocket") { true } }
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun staleRouteBeforeAndDuringExchangeDoesNotPublishOrConnect() = runBlocking {
        for (initial in listOf(false, true)) {
            var current = initial
            val engine = FixtureEngine { current = false; FixtureResponse(credential()) }
            PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                    try {
                        api.session(key, model, session, "webrtc", offer) { current }
                        fail("Expected cancellation")
                    } catch (_: CancellationException) { }
                }
            }
            assertEquals(if (initial) 1 else 0, engine.requests.size)
        }
    }

    @Test fun invalidSessionOfferAndSdpResponseAreRejectedWithoutProviderDiagnostics() = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath.endsWith("client_secrets")) FixtureResponse(credential())
            else FixtureResponse("sk_PHONE_SECRET", headers = headersOf(HttpHeaders.ContentType, "application/sdp"))
        }
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                failure(VoiceFailure.Reason.PROTOCOL) {
                    api.session(key, model, buildJsonObject { put("type", "live") }, "websocket") { true }
                }
                failure(VoiceFailure.Reason.PROTOCOL) { api.session(key, model, session, "webrtc", "bad") { true } }
                assertTrue(engine.requests.isEmpty())
                failure(VoiceFailure.Reason.PROTOCOL) { api.session(key, model, session, "webrtc", offer) { true } }
                assertEquals(2, engine.requests.size)
            }
        }
    }

    @Test fun staleSdpAnswerIsNeverPublishedAndSuccessfulCallDoesNotExpireWithMintToken() = runBlocking {
        for (stale in listOf(true, false)) {
            var current = true
            var time = now
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath.endsWith("client_secrets")) FixtureResponse(credential())
                else {
                    current = !stale
                    time += 61_000 // TTL gates new session creation, not an already accepted call.
                    FixtureResponse(answer, 201, headersOf(HttpHeaders.ContentType, "application/sdp"))
                }
            }
            PhoneVoiceKey.fromUserInput("sk_FIXTURE".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { time }.use { api ->
                    if (stale) {
                        try { api.session(key, model, session, "webrtc", offer) { current }; fail("Stale SDP") }
                        catch (_: CancellationException) { }
                    } else {
                        assertEquals(answer, api.session(key, model, session, "webrtc", offer) { current }.sdp)
                    }
                }
            }
            assertEquals(2, engine.requests.size)
        }
    }

    @Test fun sdpRejectionNeverRetriesMintingOrUsesLongLivedKeyAtCalls() = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath.endsWith("client_secrets")) FixtureResponse(credential())
            else {
                assertEquals("Bearer ek_EPHEMERAL_SECRET", request.headers[HttpHeaders.Authorization])
                FixtureResponse("""{"error":{"type":"permission_error","code":"model_not_found"}}""", 403)
            }
        }
        PhoneVoiceKey.fromUserInput("sk_FIXTURE".toCharArray()).use { key ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                failure(VoiceFailure.Reason.AUTH) { api.session(key, model, session, "webrtc", offer) { true } }
            }
        }
        assertEquals(2, engine.requests.size)
    }

    @Test fun rawSdpAnswerAcceptsSdpPlainTextWithParametersOrMissingContentType() = runBlocking {
        for (type in listOf(null, "application/sdp", "application/sdp; charset=utf-8",
            "text/plain", "text/plain; charset=utf-8", "Text/Plain; Charset=UTF-8")) {
            for (status in listOf(200, 201)) {
                val ticket = sdpResponse(answer, type, status)
                assertEquals("webrtc", ticket.type)
                assertEquals(answer, ticket.sdp)
                assertNull(ticket.token)
                assertNull(ticket.url)
            }
        }
    }

    @Test fun explicitJsonHtmlBinaryAndUnrelatedMimeAreNotAcceptedEvenWithSdpLookingBody() = runBlocking {
        for (type in listOf("application/json", "application/problem+json", "text/html",
            "application/octet-stream", "text/xml", "application/sdp-other", "text/plain-other")) {
            failure(VoiceFailure.Reason.PROTOCOL) { sdpResponse(answer, type) }
        }
    }

    @Test fun acceptedTextMimeOrMissingHeaderDoesNotMakeJsonHtmlMalformedOrNulBodyIntoSdp() = runBlocking {
        val invalidBodies = listOf("", "{}", """{"error":{"message":"EPHEMERAL_SECRET"}}""",
            "<html>upstream error</html>", "v=0", "v=0\r\na=setup:active\r\n",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n", answer + '\u0000')
        for (type in listOf(null, "text/plain; charset=utf-8", "application/sdp")) {
            for (body in invalidBodies) failure(VoiceFailure.Reason.PROTOCOL) { sdpResponse(body, type) }
        }
    }

    @Test fun rawSdpReadRetainsByteBudgetWithoutContentLengthIncludingMultibyteBodies() = runBlocking {
        for (type in listOf(null, "text/plain", "application/sdp")) {
            val atLimit = answer + "a=" + "x".repeat(128_000 - answer.length - 4) + "\r\n"
            assertEquals(128_000, atLimit.length)
            assertEquals(atLimit, sdpResponse(atLimit, type).sdp)
            failure(VoiceFailure.Reason.PROTOCOL) { sdpResponse(atLimit + "x", type) }
            val tooManyBytes = answer + "a=" + "é".repeat(64_000) + "\r\n"
            assertTrue(tooManyBytes.length < 128_000)
            assertTrue(tooManyBytes.toByteArray(Charsets.UTF_8).size > 128_000)
            failure(VoiceFailure.Reason.PROTOCOL) { sdpResponse(tooManyBytes, type) }
        }
    }

    @Test fun rawSdpCompatibilityCannotTurnHttpErrorsIntoAnswersOrTriggerRetry() = runBlocking {
        for (type in listOf(null, "text/plain", "application/sdp")) {
            for ((status, reason) in listOf(
                401 to VoiceFailure.Reason.AUTH, 403 to VoiceFailure.Reason.AUTH,
                404 to VoiceFailure.Reason.UNSUPPORTED, 405 to VoiceFailure.Reason.UNSUPPORTED,
                429 to VoiceFailure.Reason.UNAVAILABLE, 503 to VoiceFailure.Reason.UNAVAILABLE,
                500 to VoiceFailure.Reason.CONNECTION, 307 to VoiceFailure.Reason.CONNECTION,
                308 to VoiceFailure.Reason.CONNECTION,
            )) {
                failure(reason) { sdpResponse(answer, type, status) }
            }
        }
        failure(VoiceFailure.Reason.PROTOCOL) { sdpResponse("", null, 204) }
    }

    @Test fun credentialJsonMediaTypeValidationIsNotLoosenedBySdpCompatibility() = runBlocking {
        for (type in listOf(null, "text/plain", "application/sdp")) {
            val engine = FixtureEngine { FixtureResponse(credential(), headers = responseHeaders(type)) }
            PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                    failure(VoiceFailure.Reason.PROTOCOL) { api.session(key, model, session, "webrtc", offer) { true } }
                }
            }
            assertEquals(1, engine.requests.size) // Never advance to /calls on a non-JSON token response.
        }
    }

    @Test fun stalePlainOrUntypedSdpResponseCannotPublishTicket() = runBlocking {
        for (type in listOf(null, "text/plain; charset=utf-8")) {
            var current = true
            try {
                sdpResponse(answer, type, current = { current }, beforeAnswer = { current = false })
                fail("Stale raw SDP must not escape")
            } catch (_: CancellationException) { }
        }
    }

    @OptIn(io.ktor.util.InternalAPI::class)
    @Test fun cancellingOpenRawSdpResponseCannotPublishOrRetry() = runBlocking {
        for (type in listOf(null, "text/plain; charset=utf-8", "application/sdp")) withTimeout(10_000) {
            val body = ByteChannel(autoFlush = true)
            val answerRequested = CompletableDeferred<Unit>()
            val disposed = CompletableDeferred<Unit>()
            val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
            val published = java.util.concurrent.atomic.AtomicBoolean()
            val engine = object : HttpClientEngineBase("sdp-stream-fixture") {
                override val config = HttpClientEngineConfig()
                override val supportedCapabilities = setOf(io.ktor.client.plugins.HttpTimeout)
                override suspend fun execute(data: HttpRequestData): HttpResponseData {
                    paths += data.url.encodedPath
                    val token = data.url.encodedPath.endsWith("client_secrets")
                    val context = callContext()
                    if (!token) {
                        // Like the real engine, own the response body even if cancellation
                        // races HttpResponseData adoption by the client receive pipeline.
                        requireNotNull(context[Job]).invokeOnCompletion { cause ->
                            body.cancel(cause)
                            disposed.complete(Unit)
                        }
                        answerRequested.complete(Unit)
                    }
                    return HttpResponseData(HttpStatusCode.fromValue(if (token) 200 else 201), GMTDate(),
                        if (token) responseHeaders("application/json") else responseHeaders(type),
                        HttpProtocolVersion.HTTP_1_1, if (token) ByteReadChannel(credential()) else body, context)
                }
            }
            val factory = object : HttpClientEngineFactory<HttpClientEngineConfig> {
                override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine {
                    engine.config.apply(block)
                    return engine
                }
            }
            try {
                body.writeFully("v=0\r\n".toByteArray())
                PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
                    OpenAiPhoneVoiceApi(json, factory) { now }.use { api ->
                        val call = launch(Dispatchers.Default) {
                            api.session(key, model, session, "webrtc", offer) { true }
                            published.set(true)
                        }
                        answerRequested.await()
                        call.cancelAndJoin()
                        disposed.await()
                        assertTrue(call.isCancelled)
                        assertFalse(published.get())
                        assertTrue(body.isClosedForWrite)
                        assertEquals(listOf("/v1/realtime/client_secrets", "/v1/realtime/calls"), paths)
                    }
                }
            } finally { body.cancel(null) }
        }
    }

    @Test fun productionBoundedSdpReaderCancelsAfterEnteringAnOpenBody() = runBlocking {
        withTimeout(10_000) {
            val body = ByteChannel(autoFlush = true)
            val entered = CompletableDeferred<Unit>()
            val observed = object : ByteReadChannel by body {
                override suspend fun readAvailable(dst: ByteArray, offset: Int, length: Int): Int {
                    entered.complete(Unit)
                    return body.readAvailable(dst, offset, length)
                }
            }
            try {
                body.writeFully("v=0\r\n".toByteArray())
                val published = java.util.concurrent.atomic.AtomicBoolean()
                val reader = launch(Dispatchers.Default) {
                    readPhoneVoiceSdp(observed)
                    published.set(true)
                }
                entered.await()
                reader.cancelAndJoin()
                assertTrue(reader.isCancelled)
                assertFalse(published.get())
                assertTrue(body.isClosedForWrite)
            } finally { body.cancel(null) }
        }
    }

    private fun responseHeaders(type: String?) =
        type?.let { headersOf(HttpHeaders.ContentType, it) } ?: Headers.Empty

    private suspend fun sdpResponse(
        body: String,
        type: String?,
        status: Int = 201,
        current: () -> Boolean = { true },
        beforeAnswer: () -> Unit = {},
    ): VoiceTicket {
        val engine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            assertTrue(request.url.parameters.isEmpty())
            if (request.url.encodedPath == "/v1/realtime/client_secrets") {
                assertEquals("Bearer sk_PHONE_SECRET", request.headers[HttpHeaders.Authorization])
                assertEquals(model, request.jsonBody(json)["session"]!!.jsonObject["model"]!!.jsonPrimitive.content)
                FixtureResponse(credential())
            } else {
                assertEquals("/v1/realtime/calls", request.url.encodedPath)
                assertEquals("Bearer ek_EPHEMERAL_SECRET", request.headers[HttpHeaders.Authorization])
                assertEquals("application/sdp", request.body.contentType.toString())
                beforeAnswer()
                FixtureResponse(body, status, responseHeaders(type))
            }
        }
        try {
            PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)) { now }.use { api ->
                    return api.session(key, model, session, "webrtc", offer, current)
                }
            }
        } finally { assertEquals(2, engine.requests.size) }
    }

    private suspend fun failure(reason: VoiceFailure.Reason, action: suspend () -> Unit) {
        try { action(); fail("Expected VoiceFailure") }
        catch (error: VoiceFailure) {
            assertEquals(reason, error.reason)
            assertNull(error.cause)
            assertFalse(error.stackTraceToString().contains("PHONE_SECRET"))
            assertFalse(error.stackTraceToString().contains("EPHEMERAL_SECRET"))
        }
    }
}

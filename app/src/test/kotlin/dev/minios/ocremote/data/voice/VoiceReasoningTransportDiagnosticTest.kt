package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

class VoiceReasoningTransportDiagnosticTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://private.example", "Bearer PRIVATE_KEY")
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private val model = """{"id":"PRIVATE_MODEL","providerID":"PRIVATE_PROVIDER","variant":"default"}"""
    private val session = """{"id":"ses_PRIVATE_TARGET","projectID":"PRIVATE_PROJECT","agent":"build","model":$model,"location":{"directory":"/PRIVATE_DIRECTORY"},"time":{"created":1}}"""

    private enum class FailureAt(val operation: VoiceServerOperation, val generationAttempts: Int) {
        TARGET_BEFORE(VoiceServerOperation.GET_TARGET_SESSION, 0),
        SCRATCH(VoiceServerOperation.GET_REASONING_SESSION, 0),
        GENERATE(VoiceServerOperation.POST_REASONING_GENERATE, 1),
        TARGET_AFTER(VoiceServerOperation.GET_TARGET_SESSION, 1),
    }

    @Test fun permanentEofReportsEndpointAndPhaseWithOnlyOneGetRecoveryAndNoGenerationReplay() = runBlocking {
        withTimeout(15_000) {
            for (at in FailureAt.entries) {
                for (phase in listOf(VoiceServerPhase.BEFORE_RESPONSE, VoiceServerPhase.RESPONSE_BODY)) {
                    exercise(at, phase)
                }
            }
        }
    }

    @Test fun knownHttpFailureNamesHeadersAndDoesNotParseOrEchoItsBody() = runBlocking {
        exercise(FailureAt.SCRATCH, VoiceServerPhase.RESPONSE_HEADERS)
    }

    @Test fun malformedJsonStillReportsTheEndpointBodyAndObservedSuccessStatus() = runBlocking {
        exercise(FailureAt.GENERATE, VoiceServerPhase.RESPONSE_BODY, malformed = true)
    }

    @Test fun cancellationRemainsCancellationAndDoesNotRetryGeneration() = runBlocking {
        exercise(FailureAt.GENERATE, VoiceServerPhase.BEFORE_RESPONSE, cancel = true)
    }

    @Test fun transientHeaderEofRecoversEachGetWithoutReplayingAnyGenerationOrChangingScope() = runBlocking {
        for (at in listOf(FailureAt.TARGET_BEFORE, FailureAt.SCRATCH, FailureAt.TARGET_AFTER)) {
            exercise(at, VoiceServerPhase.BEFORE_RESPONSE, recoverOnce = true)
        }
    }

    @Test fun cancelledGetDoesNotRecover() = runBlocking {
        exercise(FailureAt.TARGET_BEFORE, VoiceServerPhase.BEFORE_RESPONSE, cancel = true)
    }

    @Test fun cancellationDuringTheSingleRecoveryPropagatesWithoutAThirdAttempt() = runBlocking {
        exercise(FailureAt.TARGET_BEFORE, VoiceServerPhase.BEFORE_RESPONSE,
            recoverOnce = true, cancelOnRecovery = true)
    }

    @Test fun tlsTimeoutAndNonEofNetworkFailuresDoNotRecoverGets() = runBlocking {
        for (failure in listOf(SSLException("PRIVATE", EOFException("PRIVATE")),
            SocketTimeoutException("PRIVATE"), IOException("PRIVATE"))) {
            exercise(FailureAt.TARGET_BEFORE, VoiceServerPhase.BEFORE_RESPONSE, injected = failure)
        }
    }

    @Test fun staleScopeAfterFirstEofFailsBeforeRecovery() = runBlocking {
        exercise(FailureAt.TARGET_BEFORE, VoiceServerPhase.BEFORE_RESPONSE, staleAfterFailure = true)
    }

    @Test fun createAdmitAndDeleteAreNeverRecoveredAfterHeaderEof() = runBlocking {
        for (operation in listOf(VoiceServerOperation.POST_REASONING_SESSION,
            VoiceServerOperation.POST_CODING_PROMPT, VoiceServerOperation.DELETE_REASONING_SESSION)) {
            ServerProtocolRegistry.clear()
            var armed = false
            var attempts = 0
            val engine = TransportEngine { request ->
                if (armed && request.method != HttpMethod.Get) {
                    attempts++
                    throw IOException("PRIVATE", EOFException("PRIVATE"))
                }
                200 to ByteReadChannel(if (request.url.encodedPath == "/api/info") """{"version":"2.3.0"}"""
                    else """{"data":$session}""")
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, engine.factory()).use { repository ->
                val target = repository.select("PRIVATE_SERVER", connection, "/PRIVATE_DIRECTORY", "ses_PRIVATE_TARGET")
                armed = true
                try {
                    when (operation) {
                        VoiceServerOperation.POST_REASONING_SESSION -> repository.reasoningSession(target)
                        VoiceServerOperation.POST_CODING_PROMPT -> repository.admit(target, "msg_private", "PRIVATE")
                        else -> repository.closeReasoning(target,
                            VoiceServerReasoning("ses_private_scratch", json.parseToJsonElement(model).jsonObject))
                    }
                    fail("Mutation EOF must fail without replay")
                } catch (failure: VoiceDelegationFailure) {
                    assertEquals(operation, failure.diagnostic.serverOperation)
                    assertEquals(VoiceServerPhase.BEFORE_RESPONSE, failure.diagnostic.serverPhase)
                }
            }
            assertEquals(1, attempts)
        }
    }

    private suspend fun exercise(
        at: FailureAt,
        phase: VoiceServerPhase,
        malformed: Boolean = false,
        cancel: Boolean = false,
        recoverOnce: Boolean = false,
        cancelOnRecovery: Boolean = false,
        injected: IOException? = null,
        staleAfterFailure: Boolean = false,
    ) {
        ServerProtocolRegistry.clear()
        var scratch: JsonObject? = null
        var armed = false
        var generationAttempts = 0
        var failures = 0
        var actualRevision = revision
        var recoveredRequest: HttpRequestData? = null
        var failedRequest: HttpRequestData? = null
        val cancellation = CancellationException("PRIVATE_PROMPT")
        val engine = TransportEngine { request ->
            val path = request.url.encodedPath
            if (path.endsWith("/generate")) generationAttempts++
            val isTarget = path == "/api/session/ses_PRIVATE_TARGET"
            val shouldFail = armed && when (at) {
                FailureAt.TARGET_BEFORE -> isTarget
                FailureAt.SCRATCH -> path == "/api/session/${scratch?.get("id")?.jsonPrimitive?.content}"
                FailureAt.GENERATE -> path.endsWith("/generate")
                FailureAt.TARGET_AFTER -> isTarget && generationAttempts == 1
            }
            if (shouldFail && recoverOnce && failures == 1) {
                recoveredRequest = request
                if (cancelOnRecovery) throw cancellation
            } else if (shouldFail) {
                failures++
                failedRequest = request
                if (staleAfterFailure) actualRevision = revision.copy(connected = false)
                if (cancel) throw cancellation
                val transportError = injected ?: IOException("PRIVATE_URL PRIVATE_KEY", EOFException("PRIVATE_PROMPT"))
                return@TransportEngine when (phase) {
                    VoiceServerPhase.BEFORE_RESPONSE -> throw transportError
                    VoiceServerPhase.RESPONSE_HEADERS -> 503 to ByteReadChannel("PRIVATE_ERROR_BODY")
                    VoiceServerPhase.RESPONSE_BODY -> 200 to if (malformed) ByteReadChannel("PRIVATE_JSON")
                        else ByteChannel(autoFlush = true).apply { close(transportError) }
                    else -> error("Unexpected fixture phase")
                }
            }
            200 to ByteReadChannel(when {
                path == "/api/info" -> """{"version":"2.3.0"}"""
                isTarget -> """{"data":$session}"""
                path == "/api/session" -> {
                    val body = request.jsonBody(json)
                    scratch = JsonObject(body + ("projectID" to JsonPrimitive("PRIVATE_PROJECT")) +
                        ("time" to buildJsonObject { put("created", 2) }))
                    buildJsonObject { put("data", requireNotNull(scratch)) }.toString()
                }
                path.endsWith("/generate") -> """{"data":{"text":"PRIVATE_GENERATED_TEXT"}}"""
                path == "/api/session/${scratch?.get("id")?.jsonPrimitive?.content}" ->
                    buildJsonObject { put("data", requireNotNull(scratch)) }.toString()
                else -> error("Unexpected endpoint; no coding admission, file reads or credential changes permitted")
            })
        }
        V2VoiceDelegationRepository(json, { _, _ -> actualRevision }, engine.factory()).use { repository ->
            val target = repository.select("PRIVATE_SERVER", connection, "/PRIVATE_DIRECTORY", "ses_PRIVATE_TARGET")
            val reasoning = repository.reasoningSession(target)
            armed = true
            try {
                val answer = repository.reason(target, reasoning, "PRIVATE_PROMPT")
                assertTrue("Only one recoverable GET may yield an answer", recoverOnce)
                assertEquals("PRIVATE_GENERATED_TEXT", answer)
            } catch (e: CancellationException) {
                assertTrue(cancel || cancelOnRecovery)
            } catch (e: VoiceDelegationFailure) {
                assertFalse(cancel)
                if (staleAfterFailure) {
                    assertEquals(VoiceDelegationFailure.Reason.STALE_SCOPE, e.reason)
                    return@use
                }
                val diagnostic = voiceDiagnostic(e, VoiceStage.CALL_SETUP)
                assertEquals(at.operation, diagnostic.serverOperation)
                assertEquals(phase, diagnostic.serverPhase)
                assertEquals(if (phase == VoiceServerPhase.BEFORE_RESPONSE) null
                    else if (phase == VoiceServerPhase.RESPONSE_HEADERS) 503 else 200, diagnostic.httpStatus)
                assertEquals(if (at == FailureAt.GENERATE) VoiceStage.DELEGATION_ADMIT
                    else VoiceStage.DELEGATION_READ, diagnostic.stage)
                assertEquals(VoiceDelegationFailure.Reason.NETWORK, e.reason)
                if (!malformed && injected == null && phase != VoiceServerPhase.RESPONSE_HEADERS) {
                    assertEquals(VoiceFault.NETWORK, diagnostic.fault)
                    assertTrue(diagnostic.types.contains("java.io.EOFException"))
                }
                assertNull(e.cause)
                assertTrue(e.suppressed.isEmpty())
                assertFalse((diagnostic.fields() + diagnostic + e.stackTraceToString()).contains("PRIVATE"))
                assertTrue(diagnostic.fields().contains("serverOperation=${at.operation.name} serverPhase=${phase.name}"))
            }
        }
        val getsOneRecovery = at != FailureAt.GENERATE && phase == VoiceServerPhase.BEFORE_RESPONSE &&
            !cancel && !recoverOnce && injected == null && !staleAfterFailure
        assertEquals(if (getsOneRecovery) 2 else 1, failures)
        assertEquals(if (recoverOnce && !cancelOnRecovery) 1 else at.generationAttempts, generationAttempts)
        if (recoverOnce) {
            val first = requireNotNull(failedRequest)
            val second = requireNotNull(recoveredRequest)
            assertEquals(first.url, second.url)
            assertEquals(first.method, second.method)
            assertEquals(first.headers, second.headers)
        } else assertNull(recoveredRequest)
        assertTrue(engine.requests.none { it.url.encodedPath.endsWith("/prompt") || "/credential" in it.url.encodedPath })
        assertEquals(1, engine.requests.count { it.method == HttpMethod.Post && it.url.encodedPath == "/api/session" })
    }

    @OptIn(io.ktor.util.InternalAPI::class)
    private class TransportEngine(
        private val handler: suspend (HttpRequestData) -> Pair<Int, ByteReadChannel>,
    ) : HttpClientEngineBase("voice-reasoning-transport") {
        override val config = HttpClientEngineConfig()
        override val supportedCapabilities = setOf(HttpTimeout)
        val requests = java.util.concurrent.CopyOnWriteArrayList<HttpRequestData>()

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            requests += data
            val (status, body) = handler(data)
            return HttpResponseData(HttpStatusCode.fromValue(status), GMTDate(),
                headersOf(HttpHeaders.ContentType, "application/json"), HttpProtocolVersion.HTTP_1_1, body, callContext())
        }

        fun factory() = object : HttpClientEngineFactory<HttpClientEngineConfig> {
            override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine {
                config.apply(block)
                return this@TransportEngine
            }
        }
    }
}

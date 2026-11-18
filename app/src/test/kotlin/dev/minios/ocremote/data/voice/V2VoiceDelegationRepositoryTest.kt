package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class V2VoiceDelegationRepositoryTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://coding.example", "Bearer CODING_SECRET")
    private val revision = ServerConnectionSnapshot(true, true, 3, 9)
    private val session = """{"id":"ses_target","projectID":"prj_target","agent":"build","model":{"id":"code-model","providerID":"provider/source-account","variant":"high"},"location":{"directory":"/project"},"time":{"created":1,"busy":2,"idle":3}}"""

    @Test fun actualV2AdmissionIdentityAndOrderedReplyWithoutModelAccountOrAgentMutations() = runBlocking {
        ServerProtocolRegistry.clear()
        var finished = false
        val engine = FixtureEngine { request ->
            assertEquals("Bearer CODING_SECRET", request.headers["Authorization"])
            if (request.url.encodedPath != "/api/info") assertEquals("/project", request.headers["x-opencode-directory"])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                "/api/session/ses_target/inbox" -> FixtureResponse("""{"data":[]}""")
                "/api/permission/request", "/api/form" -> FixtureResponse("""{"data":[]}""")
                "/api/session/ses_target/prompt" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(json.parseToJsonElement("""{"id":"msg_voice","text":"inspect","delivery":"steer","resume":true}"""),
                        request.jsonBody(json))
                    FixtureResponse("""{"data":{"id":"msg_voice","sessionID":"ses_target","type":"user","payload":{"text":"inspect"},"delivery":"steer","time":{"created":4}}}""")
                }
                "/api/session/ses_target/message" -> {
                    assertEquals("desc", request.url.parameters["order"])
                    assertEquals("100", request.url.parameters["limit"])
                    val idle = if (finished) """{"id":"msg_idle","type":"idle","outcome":"succeeded"},""" else ""
                    FixtureResponse("""{"data":[$idle{"id":"msg_answer","type":"assistant","time":{"completed":8},"content":[{"type":"text","text":"coding reply"}]},{"id":"msg_voice","type":"user","text":"inspect"},{"id":"msg_old","type":"idle","outcome":"succeeded"}],"cursor":{}}""")
                }
                else -> error("Unexpected mutation/read: ${request.url.encodedPath}")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server-A", connection, "/project", "ses_target")
            repository.preflight(target, true)
            assertTrue(repository.pending(target).isEmpty)
            val admission = repository.admit(target, "msg_voice", "inspect")
            assertEquals(VoicePromptAdmission("ses_target", "msg_voice"), admission)
            assertSame(VoiceCodingReply.Waiting, repository.reply(target, admission.promptId))
            finished = true
            assertEquals("coding reply", (repository.reply(target, admission.promptId) as VoiceCodingReply.Final).text)
            assertEquals("provider/source-account", target.identity.model!!["providerID"]!!.jsonPrimitive.content)
            assertFalse(target.toString().contains("CODING_SECRET"))
        }
        assertEquals(listOf("/api/session/ses_target/prompt"),
            engine.requests.filter { it.method != HttpMethod.Get }.map { it.url.encodedPath })
    }

    @Test fun pendingPermissionsAndNativeOrWebFormsUseExistingActualMechanisms() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                "/api/permission/request" -> FixtureResponse("""{"data":[{"id":"perm_target","sessionID":"ses_target","action":"shell","resources":["rm"],"save":["*"]},{"id":"perm_other","sessionID":"ses_other","action":"edit","resources":["*"]}]}""")
                "/api/form" -> FixtureResponse("""{"data":[{"id":"form_target","sessionID":"ses_target","title":"Question","fields":[{"key":"answer","type":"string","title":"Which file?"}]},{"id":"form_other","sessionID":"ses_other","fields":[]}]}""")
                else -> error("No prompt or implicit approval permitted")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_target")
            val pending = repository.pending(target)
            assertEquals("perm_target", pending.permissions.single().id)
            assertEquals("shell", pending.permissions.single().permission)
            assertEquals("form_target", pending.questions.single().id)
        }
        assertTrue(engine.requests.none { "/reply" in it.url.encodedPath || "/prompt" in it.url.encodedPath })
    }

    @Test fun runningSessionConsumesSteerBeforeNewStepAndNeverReturnsPreexistingAssistant() = runBlocking {
        ServerProtocolRegistry.clear()
        val busy = session.replace("\"busy\":2", "\"busy\":20")
        var reads = 0
        var admitted = false
        val old = """{"id":"msg_running","type":"assistant","time":{"completed":999},"content":[{"type":"text","text":"PREVIOUS task output"}]}"""
        val prompt = """{"id":"msg_voice","type":"user","text":"read current status"}"""
        val engine = FixtureEngine { request ->
            assertEquals("Bearer CODING_SECRET", request.headers["Authorization"])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$busy}""")
                "/api/session/ses_target/prompt" -> {
                    assertFalse(admitted)
                    admitted = true
                    assertEquals(json.parseToJsonElement("""{"id":"msg_voice","text":"read current status","delivery":"steer","resume":true}"""),
                        request.jsonBody(json))
                    FixtureResponse("""{"data":{"id":"msg_voice","sessionID":"ses_target","type":"user","delivery":"steer","payload":{"text":"read current status"}}}""")
                }
                "/api/session/ses_target/message" -> when (++reads) {
                    1 -> FixtureResponse("""{"data":[$old],"cursor":{}}""") // Still in inbox, old step completes.
                    2 -> FixtureResponse("""{"data":[$prompt,$old],"cursor":{}}""") // Consumed, no new step yet.
                    else -> FixtureResponse("""{"data":[{"id":"msg_idle","type":"idle","outcome":"succeeded"},{"id":"msg_new","type":"assistant","time":{"completed":30},"content":[{"type":"text","text":"Current steered reply"}]},$prompt,$old],"cursor":{}}""")
                }
                "/api/session/ses_target/inbox" -> FixtureResponse("""{"data":[{"id":"msg_voice","sessionID":"ses_target","type":"user","delivery":"steer","payload":{"text":"read current status"}},{"id":"msg_queued","sessionID":"ses_target","type":"user","delivery":"queue","payload":{"text":"unrelated queued work"}}]}""")
                else -> error("No interrupt, new session or account/model mutation is permitted")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server-A", connection, "/project", "ses_target")
            repository.preflight(target, requireIdle = true) // Legacy launch flag cannot blanket-reject busy.
            repository.admit(target, "msg_voice", "read current status")
            repeat(2) { assertSame(VoiceCodingReply.Waiting, repository.reply(target, "msg_voice")) }
            assertEquals("Current steered reply", (repository.reply(target, "msg_voice") as VoiceCodingReply.Final).text)
            assertEquals("provider/source-account", target.identity.model!!["providerID"]!!.jsonPrimitive.content)
        }
        assertEquals(listOf("/api/session/ses_target/prompt"),
            engine.requests.filter { it.method != HttpMethod.Get }.map { it.url.encodedPath })
    }

    @Test fun unknownOrOldSteerContractIsUnsupportedWithoutSessionMutation() = runBlocking {
        for (version in listOf("2.2.4", "2.1.4", "2.3.0-beta.1", "dev")) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                assertEquals("/api/info", request.url.encodedPath)
                FixtureResponse("""{"version":"$version","pid":1,"urls":[],"paths":{"tmp":"/tmp"}}""")
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
                try { repository.select("server", connection, "/project", "ses_target"); fail("Unsupported contract") }
                catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.UNSUPPORTED, e.reason) }
            }
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
        for (version in listOf("2.2.5", "v2.2.7", "2.3.0", "2.3.0+build")) assertTrue(supportsVoiceSteer(version))
    }

    @Test fun nonSteerAdmissionAckIsUncertainAndNeverRetried() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                "/api/session/ses_target/prompt" ->
                    FixtureResponse("""{"data":{"id":"msg_voice","sessionID":"ses_target","type":"user","delivery":"queue","payload":{"text":"inspect"}}}""")
                else -> error("No fallback or retries")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_target")
            try { repository.admit(target, "msg_voice", "inspect"); fail("Wrong delivery ACK") }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION, e.reason) }
        }
        assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
    }

    @Test fun launchContextReadsOnlyExactSessionAndBoundsUntrustedHistoryWithoutCredentialsOrTools() = runBlocking {
        ServerProtocolRegistry.clear()
        val busy = session.replace("\"busy\":2", "\"busy\":20").replace("\"projectID\"", "\"title\":\"Picked title\",\"projectID\"")
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$busy}""")
                "/api/session/ses_target/message" -> {
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    assertEquals("8", request.url.parameters["limit"])
                    assertEquals("desc", request.url.parameters["order"])
                    FixtureResponse("""{"data":[{"id":"msg_running","type":"assistant","content":[{"type":"text","text":"${"untrusted ".repeat(1000)}"},{"type":"tool","state":{"content":[{"type":"text","text":"PRIVATE_TOOL_OUTPUT"}]}}]}],"cursor":{"next":"older-history"}}""")
                }
                else -> error("No other session/project/account or mutation")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server-A", connection, "/project", "ses_target")
            val context = repository.context(target)
            assertSame(target, context.target)
            val facts = context.facts
            assertEquals("ses_target", facts["sessionID"]!!.jsonPrimitive.content)
            assertEquals("/project", facts["directory"]!!.jsonPrimitive.content)
            assertEquals("running", facts["observedStatus"]!!.jsonPrimitive.content)
            assertEquals("Picked title", facts["title"]!!.jsonPrimitive.content)
            assertEquals(512, facts["recentMessagesNewestFirst"]!!.jsonArray.single().jsonObject["excerpt"]!!.jsonPrimitive.content.length)
            assertTrue(facts.toString().length <= VoiceCodingContext.MAX_CONTEXT_CHARS)
            assertFalse(facts.toString().contains("CODING_SECRET"))
            assertFalse(facts.toString().contains("PRIVATE_TOOL_OUTPUT"))
            assertFalse(context.toString().contains("/project"))
        }
        assertEquals(1, engine.requests.count { it.url.encodedPath.endsWith("/message") })
    }

    @Test fun changedTargetDuringContextReadIsRejectedAndNeverInstalledOrSent() = runBlocking {
        ServerProtocolRegistry.clear()
        var changed = false
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":${if (changed) session.replace("/project", "/moved") else session}}""")
                "/api/session/ses_target/message" -> { changed = true; FixtureResponse("""{"data":[],"cursor":{}}""") }
                else -> error("No mutations")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server-A", connection, "/project", "ses_target")
            try { repository.context(target); fail("Stale context") }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.TARGET_CHANGED, e.reason) }
        }
        assertTrue(engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun deletedMovedRecreatedArchivedOrChangedModelTargetNeverSilentlyRetargets() = runBlocking {
        for ((status, changed) in listOf(
            404 to "{}",
            200 to session.replace("/project", "/moved"),
            200 to session.replace("\"created\":1", "\"created\":99"),
            200 to session.replace("provider/source-account", "provider/different-account"),
            200 to session.replace("\"idle\":3", "\"idle\":3,\"archived\":4"),
            200 to session.replace("ses_target", "ses_wrong"),
        )) {
            ServerProtocolRegistry.clear()
            var first = true
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                    "/api/session/ses_target" -> {
                        if (first) { first = false; FixtureResponse("""{"data":$session}""") }
                        else FixtureResponse("""{"data":$changed}""", status)
                    }
                    else -> error("No fallback or mutation")
                }
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
                val target = repository.select("server", connection, "/project", "ses_target")
                try { repository.preflight(target, true); fail("Expected stale target") }
                catch (e: VoiceDelegationFailure) {
                    assertTrue(e.reason in setOf(VoiceDelegationFailure.Reason.TARGET_CHANGED, VoiceDelegationFailure.Reason.TARGET_DELETED))
                }
            }
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }

    @Test fun staleConfigurationOrReconnectEpochPreventsAllFurtherRequestsIncludingAba() = runBlocking {
        ServerProtocolRegistry.clear()
        var live = revision
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
            else FixtureResponse("""{"data":$session}""")
        }
        V2VoiceDelegationRepository(json, { _, _ -> live }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_target")
            val before = engine.requests.size
            live = revision.copy(configurationRevision = revision.configurationRevision + 2)
            assertFalse(repository.isCurrent(target))
            try { repository.admit(target, "msg_never", "inspect"); fail() }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.STALE_SCOPE, e.reason) }
            live = revision.copy(connectionRevision = revision.connectionRevision + 2)
            try { repository.preflight(target, true); fail() }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.STALE_SCOPE, e.reason) }
            assertEquals(before, engine.requests.size)
        }
    }

    @Test fun replyPaginationRetainsServerOrderAndNeverFabricatesAssistantParentIds() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                "/api/session/ses_target/message" -> if (request.url.parameters["cursor"] == null) {
                    FixtureResponse("""{"data":[{"id":"msg_idle","type":"idle","outcome":"succeeded"},{"id":"msg_a","type":"assistant","time":{"completed":8},"content":[{"type":"text","text":"ordered answer"}]}],"cursor":{"next":"opaque/next"}}""")
                } else {
                    assertNull(request.url.parameters["order"])
                    assertEquals("opaque/next", request.url.parameters["cursor"])
                    FixtureResponse("""{"data":[{"id":"msg_voice","type":"user","text":"inspect"},{"id":"msg_old","type":"idle","outcome":"succeeded"}],"cursor":{}}""")
                }
                else -> error("Unexpected endpoint")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_target")
            assertEquals("ordered answer", (repository.reply(target, "msg_voice") as VoiceCodingReply.Final).text)
        }
    }

    @Test fun promptMovingFromInboxToTimelineBetweenReadsEventuallyDeliversFinalOnce() = runBlocking {
        ServerProtocolRegistry.clear()
        var promptId: String? = null
        var timelineReads = 0
        var projected = false
        var consumedBetweenReads = false
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                "/api/permission/request", "/api/form" -> FixtureResponse("""{"data":[]}""")
                "/api/session/ses_target/prompt" -> {
                    promptId = request.jsonBody(json)["id"]!!.jsonPrimitive.content
                    FixtureResponse("""{"data":{"id":"$promptId","sessionID":"ses_target","type":"user","delivery":"steer","payload":{"text":"inspect"}}}""")
                }
                "/api/session/ses_target/message" -> {
                    timelineReads++
                    if (!projected) {
                        // This snapshot predates consumption: our admitted prompt is still in inbox.
                        FixtureResponse("""{"data":[],"cursor":{}}""")
                    } else FixtureResponse("""{"data":[{"id":"msg_idle","type":"idle","outcome":"succeeded"},{"id":"msg_answer","type":"assistant","time":{"completed":8},"content":[{"type":"text","text":"correct raced answer"}]},{"id":"$promptId","type":"user","text":"inspect"}],"cursor":{}}""")
                }
                "/api/session/ses_target/inbox" -> {
                    if (promptId != null && timelineReads > 0) {
                        // Consumption happens AFTER transcript GET, BEFORE inbox GET is answered.
                        projected = true
                        consumedBetweenReads = true
                    }
                    FixtureResponse("""{"data":[]}""")
                }
                else -> error("Unexpected endpoint")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_target")
            val result = CompletableDeferred<List<JsonObject>>()
            var deliveries = 0
            val bridge = VoiceDelegationBridge(this, repository, VoiceDelegationProtocol(json), { _, events ->
                deliveries++
                result.complete(events)
                true
            }, {}, timeoutMs = 10_000, pollMs = 1)
            val owner = bridge.bind(VoiceCallIdentity("raced-call", 1), target, VoiceEngine.REALTIME)
            val tool = VoiceDelegationToolCall("raced-tool", "delegate", """{"text":"inspect"}""",
                VoiceDelegationDialect.REALTIME_FUNCTION)
            bridge.dispatch(owner, tool)
            val events = withTimeout(10_000) { result.await() }
            val output = json.parseToJsonElement(events.first()["item"]!!.jsonObject["output"]!!.jsonPrimitive.content).jsonObject
            assertTrue(consumedBetweenReads)
            assertEquals(2, timelineReads)
            assertEquals("completed", output["status"]!!.jsonPrimitive.content)
            assertEquals("correct raced answer", output["text"]!!.jsonPrimitive.content)
            assertTrue(bridge.dispatch(owner, tool) is VoiceDelegationDispatch.Duplicate)
            assertEquals(1, deliveries)
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            bridge.invalidate(owner)
        }
    }

    @Test fun wrongAdmissionAckOrDroppedResponseIsNotRetriedAndNeverBecomesAnAnswer() = runBlocking {
        for (wrongAck in listOf(true, false)) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                    "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                    "/api/session/ses_target/prompt" -> if (wrongAck) {
                        FixtureResponse("""{"data":{"id":"msg_wrong","sessionID":"ses_target","type":"user","payload":{"text":"inspect"}}}""")
                    } else throw java.io.IOException("SECRET response lost after admission")
                    else -> error("No retry or result read expected")
                }
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
                val target = repository.select("server", connection, "/project", "ses_target")
                try { repository.admit(target, "msg_voice", "inspect"); fail() }
                catch (e: VoiceDelegationFailure) {
                    assertEquals(if (wrongAck) VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION else VoiceDelegationFailure.Reason.NETWORK, e.reason)
                    assertFalse(e.stackTraceToString().contains("SECRET"))
                }
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            }
        }
    }

    @Test fun redirectCannotForwardCodingCredentialsAndUnsupportedVersionHasNoPromptPath() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            check(request.url.host == "coding.example")
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
            else FixtureResponse("", 307, headersOf("Location", "https://other.example/collect"))
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            try { repository.select("server", connection, "/project", "ses_target"); fail() }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.NETWORK, e.reason) }
            assertEquals(3, engine.requests.size)
        }
        ServerProtocolRegistry.clear()
        val v1 = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("{}", 404)
            else { assertEquals("/global/health", request.url.encodedPath); FixtureResponse("""{"healthy":true,"version":"1.19.5"}""") }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(v1)).use { repository ->
            try { repository.select("server", connection, "/project", "ses_target"); fail() }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.UNSUPPORTED, e.reason) }
        }
    }
}

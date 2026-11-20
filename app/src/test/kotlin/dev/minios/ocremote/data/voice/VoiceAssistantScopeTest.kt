package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceAssistantScopeTest {
    private val one = VoiceViewedSession("s1", "ses_one", "/one", "Allowed")
    private val other = VoiceViewedSession("s1", "ses_two", "/two", "OTHER_TITLE")
    private val foreign = VoiceViewedSession("s2", "ses_one", "/foreign", "FOREIGN_TITLE")
    private val tail = listOf(VoiceViewedMessage("assistant", "PRIVATE_HISTORY"))

    @Test fun grantsUseExactCompoundIdentityAndNeverGrowThroughNavigation() {
        val app = VoiceAssistantGrant(VoiceAssistantScope.APPLICATION)
        val server = VoiceAssistantGrant(VoiceAssistantScope.SERVER, "s1")
        val session = VoiceAssistantGrant(VoiceAssistantScope.SESSION, "s1", "ses_one")
        assertTrue(app.allowsSession("s2", "ses_other"))
        assertTrue(app.allowsApplicationActions)
        assertTrue(server.allowsSession("s1", "ses_two"))
        assertFalse(server.allowsSession("s2", "ses_one"))
        assertTrue(server.allowsSessionCreation)
        assertFalse(server.allowsApplicationActions)
        assertTrue(session.allowsSession("s1", "ses_one"))
        assertFalse(session.allowsSession("s1", "ses_two"))
        assertFalse(session.allowsSession("s2", "ses_one"))
        assertFalse(session.allowsSessionCreation)
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantGrant(VoiceAssistantScope.SESSION, "s1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantGrant(VoiceAssistantScope.APPLICATION, "s1")
        }
    }

    @Test fun sessionScopeRemovesForeignCurrentPreviousAndLastViewedContent() {
        val location = VoiceAppLocation(VoiceAppPage.CHAT, other, foreign, revision = 42,
            recentMessagesNewestFirst = tail, recentHistoryLoaded = true,
            previousViewedSession = foreign, previousTail = tail, viewedStatus = "running",
            viewedNeedsInput = true, isNewSession = false, managesSessions = true)
        val filtered = scopedVoiceAppLocation(location,
            VoiceAssistantGrant(VoiceAssistantScope.SESSION, "s1", "ses_one"))
        val exposed = voiceAppLocationContext(filtered).toString()
        assertEquals(42L, filtered.revision)
        assertNull(filtered.visibleSession)
        assertNull(filtered.lastViewedSession)
        assertNull(filtered.previousViewedSession)
        assertNull(filtered.viewedStatus)
        assertFalse(filtered.recentHistoryLoaded)
        assertTrue(filtered.recentMessagesNewestFirst.isEmpty())
        assertTrue(filtered.previousTail.isEmpty())
        assertFalse(exposed.contains("TITLE"))
        assertFalse(exposed.contains("PRIVATE_HISTORY"))
    }

    @Test fun serverScopeKeepsOwnViewedHistoryButClearsForeignPreviousTail() {
        val location = VoiceAppLocation(VoiceAppPage.VOICE, lastViewedSession = one,
            recentMessagesNewestFirst = tail, recentHistoryLoaded = true,
            previousViewedSession = foreign, previousTail = tail)
        val filtered = scopedVoiceAppLocation(location, VoiceAssistantGrant(VoiceAssistantScope.SERVER, "s1"))
        assertEquals(one, filtered.lastViewedSession)
        assertTrue(filtered.recentHistoryLoaded)
        assertEquals(tail, filtered.recentMessagesNewestFirst)
        assertNull(filtered.previousViewedSession)
        assertTrue(filtered.previousTail.isEmpty())
    }

    @Test fun retiredSessionIdentityClearsAllContextButDoesNotRetireBroaderScopes() {
        val location = VoiceAppLocation(VoiceAppPage.CHAT, one, one,
            recentMessagesNewestFirst = tail, recentHistoryLoaded = true,
            previousViewedSession = one, previousTail = tail, viewedStatus = "running")
        val retired = scopedVoiceAppLocation(location,
            VoiceAssistantGrant(VoiceAssistantScope.SESSION, "s1", "ses_one"), originalCurrent = false)
        assertNull(retired.visibleSession)
        assertNull(retired.lastViewedSession)
        assertNull(retired.previousViewedSession)
        assertTrue(retired.recentMessagesNewestFirst.isEmpty())
        assertTrue(retired.previousTail.isEmpty())
        assertFalse(retired.recentHistoryLoaded)
        assertNull(retired.viewedStatus)
        val broad = scopedVoiceAppLocation(location,
            VoiceAssistantGrant(VoiceAssistantScope.SERVER, "s1"), originalCurrent = false)
        assertEquals(one, broad.visibleSession)
        assertTrue(broad.recentHistoryLoaded)
    }

    @Test fun modelContextDeclaresCapturedAuthorityAndSchemasRemainStrict() {
        val context = VoiceAssistantProtocol.input(VoiceReasoningInput("read", emptyList(),
            grant = VoiceAssistantGrant(VoiceAssistantScope.SESSION, "s1", "ses_one")))
        assertEquals("session", context.getValue("accessScope").jsonObject["scope"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive("ses_one"), context.getValue("accessScope").jsonObject["session_id"])
        for (tool in VoiceAssistantProtocol.tools) {
            val schema = tool.getValue("parameters").jsonObject
            assertEquals(tool["name"].toString(), schema.getValue("properties").jsonObject.keys,
                schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
        }
        val models = VoiceAssistantProtocol.normalizedReadOnlyArguments("list_models", buildJsonObject {
            put("server_id", "s2"); put("directory", "/project")
        })
        VoiceAssistantProtocol.validate("list_models", models)
        VoiceAssistantProtocol.validate("list_sessions",
            VoiceAssistantProtocol.normalizedReadOnlyArguments("list_sessions",
                buildJsonObject { put("filter", "unread") }))
    }

    @Test fun originalDelegateReturnsReceiptWithoutLegacySuspensionAndCountsAsOneTask() = runBlocking {
        var originals = 0
        var explicit = 0
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            assertTrue(execute("delegate", buildJsonObject { put("text", "first") }).contains("queued"))
            assertTrue(execute("send_message", buildJsonObject {
                put("server_id", "s1"); put("session_id", "ses_one")
                put("text", "second"); put("delivery", "queue")
            }).contains("one_coding_task_per_request"))
            "The task was queued."
        }, read = { _, _ -> explicit++; error("A second coding write must not run") },
            current = { true }, submitOriginal = {
                originals++
                "{\"status\":\"queued\",\"task_id\":\"app_01234567890123456789012345678901\"}"
            }).use { worker ->
            assertTrue(withTimeout(5_000) {
                worker.agent.decide(VoiceReasoningInput("apply the change", emptyList()))
            } is VoiceReasoningDecision.Answer)
        }
        assertEquals(1, originals)
        assertEquals(0, explicit)
    }

    @Test fun initialTextInCreatedSessionUsesTheSamePerRequestSubmissionBudget() = runBlocking {
        var creates = 0
        var delegates = 0
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            execute("create_session", buildJsonObject {
                put("server_id", "s1"); put("directory", "/project"); put("text", "first task")
            })
            assertTrue(execute("delegate", buildJsonObject { put("text", "second") })
                .contains("one_coding_task_per_request"))
            "Created."
        }, read = { name, _ -> assertEquals("create_session", name); creates++; "{\"status\":\"created\"}" },
            current = { true }, submitOriginal = { delegates++; error("duplicate") }).use { worker ->
            withTimeout(5_000) { worker.agent.decide(VoiceReasoningInput("create a session", emptyList())) }
        }
        assertEquals(1, creates)
        assertEquals(0, delegates)
    }

    @Test fun originalAndExplicitQueueShareUncertainAdmissionQuarantine() = runBlocking {
        var attempts = 0
        val target = VoiceCodingTarget("s1", ServerConnection("https://example.test", null),
            ServerConnectionSnapshot(true, true, 1, 1), "ses_one",
            VoiceCodingIdentity("/one", "project", 1, null, null))
        val repository = object : VoiceDelegationRepository {
            override fun isCurrent(target: VoiceCodingTarget) = true
            override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = Unit
            override suspend fun pending(target: VoiceCodingTarget) = VoicePendingRequests()
            override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
                attempts++
                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NETWORK)
            }
            override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String, delivery: String) =
                admit(target, promptId, text)
            override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply =
                error("Uncertain admission must not infer another reply")
        }
        val tasks = VoiceScopedTasks(this, VoiceCallIdentity("same-ledger", 1), repository,
            { _, _ -> target }, { true })
        try {
            val receipt = Json.parseToJsonElement(tasks.send("s1", "ses_one", "first", "queue")).jsonObject
            val status = tasks.waitFor(receipt.getValue("task_id").jsonPrimitive.content, "s1", "ses_one", 5_000)
            assertTrue(status.contains("uncertain_admission"))
            VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
                assertTrue(execute("delegate", buildJsonObject { put("text", "repeat") }).contains("uncertain_admission"))
                "Admission was not confirmed."
            }, { _, _ -> error("No separate writer") }, { true },
                submitOriginal = { tasks.send("s1", "ses_one", it, "steer") }).use { worker ->
                withTimeout(5_000) { worker.agent.decide(VoiceReasoningInput("continue original task", emptyList())) }
            }
            assertEquals(1, attempts)
        } finally { tasks.close() }
    }
}

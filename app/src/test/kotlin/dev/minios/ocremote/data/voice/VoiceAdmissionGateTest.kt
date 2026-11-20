package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAdmissionGateTest {
    private val call = VoiceCallIdentity("admission-call", 1)
    private fun target() = VoiceCodingTarget("server", ServerConnection("https://fixture.invalid", null),
        ServerConnectionSnapshot(true, true, 1, 1), "ses_original",
        VoiceCodingIdentity("/repo", "project", 1, "build", null))
    private fun parse(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun reason(text: String) = parse(text)["reason"]!!.jsonPrimitive.content
    private fun sendArguments() = buildJsonObject {
        put("server_id", "server"); put("session_id", "ses_original")
        put("text", "inspect"); put("delivery", "steer")
    }
    private class Repo : VoiceDelegationRepository {
        var beforePreflight: suspend () -> Unit = {}
        var beforePending: suspend () -> Unit = {}
        var beforeAck: suspend () -> Unit = {}
        var complete = false
        var attempts = 0
        override fun isCurrent(target: VoiceCodingTarget) = true
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) { beforePreflight() }
        override suspend fun pending(target: VoiceCodingTarget): VoicePendingRequests {
            beforePending()
            return VoicePendingRequests()
        }
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            attempts++
            beforeAck()
            return VoicePromptAdmission(target.sessionId, promptId)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String) =
            if (complete) VoiceCodingReply.Final("Exact admitted task finished") else VoiceCodingReply.Waiting
    }

    @Test fun coordinatorGateTracksSpeechTypedCorrectionAndCloseButReadOnlyAnswerStillDelivers() {
        val inputs = linkedMapOf<String, VoiceReasoningInput>()
        val coordinator = VoiceLiveClientCoordinator(call, { error("No coding") }, { true }, { 0 },
            reason = { id, input -> inputs[id] = input })
        try {
            assertTrue(coordinator.typed("old", "Inspect the session"))
            val old = inputs.getValue("old")
            assertTrue(old.admissionCurrent())
            assertFalse(VoiceAssistantProtocol.input(old).toString().contains("admissionCurrent"))
            coordinator.receive(buildJsonObject {
                put("type", "session.output_transcript.delta"); put("event_id", "voice-reply")
                put("delta", "I will look"); put("start_ms", 10); put("end_ms", 20)
            })
            assertTrue(old.admissionCurrent()) // Assistant speech is not a user correction.
            coordinator.receive(buildJsonObject {
                put("type", "session.input_transcript.delta"); put("event_id", "user-correction")
                put("delta", "Only explain it"); put("start_ms", 30); put("end_ms", 50)
            })
            assertFalse(old.admissionCurrent())
            coordinator.reasoned("old", VoiceReasoningDecision.Answer("Read-only answer remains valid"))
            val delivered = mutableListOf<JsonObject>()
            coordinator.flush { delivered += it; true }
            assertTrue(delivered.any { it.toString().contains("Read-only answer remains valid") })
            assertTrue(coordinator.typed("next", "A new explicit task"))
            val next = inputs.getValue("next")
            assertTrue(next.admissionCurrent())
            assertFalse(old.admissionCurrent())
            coordinator.close()
            assertFalse(next.admissionCurrent())
        } finally { coordinator.close() }
    }

    @Test fun slowAssistantCannotSubmitOriginalOrExplicitTaskAfterNewInputButCanFinishReading() = runBlocking {
        val allowed = AtomicBoolean(true)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val admissions = AtomicInteger()
        val worker = VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            started.complete(Unit)
            release.await()
            assertTrue(execute("read_session", buildJsonObject {}).contains("verified history"))
            assertEquals("new_input_before_admission", reason(execute("delegate", buildJsonObject { put("text", "inspect") })))
            assertEquals("new_input_before_admission", reason(execute("send_message", sendArguments())))
            "Read-only answer survived newer input"
        }, { _, _ -> reads.incrementAndGet(); """{"status":"ok","text":"verified history"}""" },
            { true }, { admissions.incrementAndGet(); """{"status":"queued"}""" })
        try {
            val answer = async { worker.agent.decide(VoiceReasoningInput("Inspect this", emptyList(),
                admissionCurrent = allowed::get)) }
            withTimeout(5000) { started.await() }
            allowed.set(false)
            release.complete(Unit)
            assertTrue((withTimeout(5000) { answer.await() } as VoiceReasoningDecision.Answer).text.contains("survived"))
            assertEquals(1, reads.get())
            assertEquals(0, admissions.get())
        } finally { worker.close() }
    }

    @Test fun reverseMcpCallbackCarriesRequestGateAcrossIndependentCoroutineScopeAndAsyncHandler() = runBlocking {
        val allowed = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val external = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var writes = 0
        val worker = VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            external.async {
                assertNull(currentCoroutineContext()[VoiceAdmissionContext])
                execute("send_message", sendArguments())
            }.await()
        }, { _, _ ->
            assertNotNull(currentCoroutineContext()[VoiceAdmissionContext])
            assertTrue(voiceAdmissionCurrent().invoke())
            entered.complete(Unit)
            release.await()
            voiceRequireCurrentAdmission()
            writes++
            """{"status":"queued"}"""
        }, { true })
        try {
            val answer = async { worker.agent.decide(VoiceReasoningInput("Inspect", emptyList(),
                admissionCurrent = allowed::get)) }
            withTimeout(5000) { entered.await() }
            allowed.set(false)
            release.complete(Unit)
            val text = (withTimeout(5000) { answer.await() } as VoiceReasoningDecision.Answer).text
            assertEquals("new_input_before_admission", reason(text))
            assertEquals(0, writes)
        } finally { worker.close(); external.cancel() }
    }

    @Test fun concurrentMcpCodingCallbacksAdmitOnlyOneTaskInTheSameRequest() = runBlocking {
        val external = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val admissions = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val worker = VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val first = external.async { execute("delegate", buildJsonObject { put("text", "first") }) }
            entered.await()
            val second = external.async { execute("send_message", sendArguments()) }
            release.complete(Unit)
            val results = listOf(first.await(), second.await())
            assertEquals(1, results.count { it.contains("one_coding_task_per_request") })
            "One task submitted"
        }, { _, _ -> admissions.incrementAndGet(); """{"status":"queued"}""" },
            { true }, {
                admissions.incrementAndGet(); entered.complete(Unit); release.await()
                """{"status":"queued"}"""
            })
        try {
            assertEquals("One task submitted", (withTimeout(5000) {
                worker.agent.decide(VoiceReasoningInput("First task", emptyList()))
            } as VoiceReasoningDecision.Answer).text)
            assertEquals(1, admissions.get())
        } finally { worker.close(); external.cancel() }
    }

    @Test fun newerInputDuringTargetResolutionCannotCreateAQueuedTaskOrPost() = runTest {
        val allowed = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repo = Repo()
        val tasks = VoiceScopedTasks(this, call, repo, { _, _ ->
            entered.complete(Unit); release.await(); target()
        }, { true })
        try {
            val result = async(VoiceAdmissionContext(allowed::get)) { tasks.send("server", "ses_original", "inspect") }
            runCurrent()
            assertTrue(entered.isCompleted)
            allowed.set(false); release.complete(Unit); runCurrent()
            assertEquals("new_input_before_admission", reason(result.await()))
            assertEquals(0, repo.attempts)
        } finally { tasks.close() }
    }

    @Test fun correctionDuringFinalPreflightOrPermissionReadRefusesBeforePostWithoutQuarantiningFreshTask() = runTest {
        for (blockPermissions in listOf(false, true)) {
            val allowed = AtomicBoolean(true)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val repo = Repo()
            var reads = 0
            val block: suspend () -> Unit = {
                if (++reads == 2) { entered.complete(Unit); release.await() }
            }
            if (blockPermissions) repo.beforePending = block else repo.beforePreflight = block
            val tasks = VoiceScopedTasks(this, call, repo, { _, _ -> target() }, { true })
            try {
                val receipt = parse(withContext(VoiceAdmissionContext(allowed::get)) {
                    tasks.send("server", "ses_original", "old request")
                })
                runCurrent(); assertTrue(entered.isCompleted)
                allowed.set(false); release.complete(Unit); runCurrent()
                val refused = parse(tasks.waitFor(receipt["task_id"]!!.jsonPrimitive.content, "server", "ses_original", 0))
                assertEquals(JsonPrimitive("failed"), refused["status"])
                assertEquals(JsonPrimitive("new_input_before_admission"), refused["reason"])
                assertEquals(JsonPrimitive(false), refused["admission_attempted"])
                assertEquals(JsonPrimitive(false), refused["admission_confirmed"])
                assertEquals(0, repo.attempts)
                repo.complete = true
                val fresh = parse(tasks.send("server", "ses_original", "new explicit request"))
                runCurrent()
                assertEquals(1, repo.attempts)
                assertEquals(JsonPrimitive(true), parse(tasks.waitForAdmission(
                    fresh["task_id"]!!.jsonPrimitive.content, "server", "ses_original", 0))["admission_confirmed"])
            } finally { tasks.close() }
        }
    }

    @Test fun correctionAfterPostAttemptCannotCancelOrReplayItAndBoundedAdmissionReadNeverInventsAck() = runTest {
        val allowed = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val acknowledge = CompletableDeferred<Unit>()
        val repo = Repo().apply {
            beforeAck = { entered.complete(Unit); acknowledge.await() }
            complete = true
        }
        val tasks = VoiceScopedTasks(this, call, repo, { _, _ -> target() }, { true })
        try {
            val receipt = parse(withContext(VoiceAdmissionContext(allowed::get)) {
                tasks.send("server", "ses_original", "already submitted")
            })
            val id = receipt["task_id"]!!.jsonPrimitive.content
            runCurrent(); assertTrue(entered.isCompleted)
            allowed.set(false)
            val waiting = async { tasks.waitForAdmission(id, "server", "ses_original") }
            advanceTimeBy(1501); runCurrent()
            val unconfirmed = parse(waiting.await())
            assertEquals(JsonPrimitive(false), unconfirmed["admission_confirmed"])
            assertEquals(JsonPrimitive(true), unconfirmed["admission_attempted"])
            assertEquals(1, repo.attempts)
            acknowledge.complete(Unit); runCurrent()
            val completed = parse(tasks.waitForAdmission(id, "server", "ses_original", 0))
            assertEquals(JsonPrimitive(true), completed["admission_confirmed"])
            assertEquals(JsonPrimitive("completed"), completed["status"])
            assertEquals(1, repo.attempts)
        } finally { tasks.close() }
    }
}

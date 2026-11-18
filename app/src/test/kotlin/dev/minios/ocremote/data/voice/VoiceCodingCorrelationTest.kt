package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceCodingCorrelationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun values(vararg raw: String) = raw.map { json.parseToJsonElement(it).jsonObject }
    private val prompt = """{"id":"msg_voice","type":"user","text":"inspect"}"""
    private val step = """{"id":"msg_a","type":"assistant","time":{"completed":10},"content":[{"type":"reasoning","text":"do not speak"},{"type":"text","text":"The exact coding answer"},{"type":"tool","state":{"content":[{"type":"text","text":"not the answer"}]}}]}"""
    private val idle = """{"id":"msg_idle","type":"idle","outcome":"succeeded"}"""

    @Test fun stepCompletionIsNotTurnCompletionAndOlderRepliesAreNotOurs() {
        val old = """{"id":"msg_old","type":"assistant","time":{"completed":2},"content":[{"type":"text","text":"wrong answer"}]}"""
        assertSame(VoiceCodingReply.Waiting, correlateVoiceCodingReply(values(old, prompt, step), "msg_voice"))
        val reply = correlateVoiceCodingReply(values(old, prompt, step, idle), "msg_voice") as VoiceCodingReply.Final
        assertEquals("The exact coding answer", reply.text)
    }

    @Test fun laterTurnDoesNotReplaceOurReplyAndOnlyLastAssistantStepIsSpoken() {
        val earlier = step.replace("msg_a", "msg_earlier").replace("The exact coding answer", "intermediate text")
        val later = """{"id":"msg_other","type":"user","text":"unrelated later turn"}"""
        val result = correlateVoiceCodingReply(values(prompt, earlier, step, idle, later), "msg_voice") as VoiceCodingReply.Final
        assertEquals("The exact coding answer", result.text)
    }

    @Test fun interleavedInputsAndModelLocationAgentChangesFailClosed() {
        for (type in listOf("user", "synthetic", "system", "skill", "shell", "compaction",
            "location-switched", "model-switched", "agent-switched", "new-unknown-type")) {
            failure(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY) {
                correlateVoiceCodingReply(values(prompt, """{"id":"msg_interleaved","type":"$type"}""", step, idle), "msg_voice")
            }
        }
        failure(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY) { correlateVoiceCodingReply(values(step, idle), "msg_voice") }
    }

    @Test fun failedInterruptedEmptyOrUnsettledTurnsAreNotSuccessfulReplies() {
        for (outcome in listOf("failed", "interrupted", "unknown")) {
            failure(VoiceDelegationFailure.Reason.RUN_FAILED) {
                correlateVoiceCodingReply(values(prompt, step, idle.replace("succeeded", outcome)), "msg_voice")
            }
        }
        failure(VoiceDelegationFailure.Reason.NO_FINAL_REPLY) {
            correlateVoiceCodingReply(values(prompt, idle), "msg_voice")
        }
        failure(VoiceDelegationFailure.Reason.RUN_FAILED) {
            correlateVoiceCodingReply(values(prompt, step.replace("\"time\":", "\"error\":{},\"time\":"), idle), "msg_voice")
        }
        assertSame(VoiceCodingReply.Waiting,
            correlateVoiceCodingReply(values(prompt, step.replace("\"completed\":10", "\"created\":9"), idle), "msg_voice"))
    }

    @Test fun runningAssistantCompletingAfterSteerIsNeverTheSteeredReply() {
        val old = step.replace("msg_a", "msg_running").replace("The exact coding answer", "PREVIOUS task answer")
            .replace("\"completed\":10", "\"completed\":999")
        assertSame(VoiceCodingReply.Waiting, correlateVoiceCodingReply(values(old, prompt), "msg_voice"))
        failure(VoiceDelegationFailure.Reason.NO_FINAL_REPLY) {
            correlateVoiceCodingReply(values(old, prompt, idle), "msg_voice")
        }
        val result = correlateVoiceCodingReply(values(old, prompt, step, idle), "msg_voice") as VoiceCodingReply.Final
        assertEquals("The exact coding answer", result.text)
    }

    @Test fun coPromotedInputsAndDuplicatePromptIdsCannotProduceAnExclusiveReply() {
        val other = """{"id":"msg_other","type":"user","text":"unrelated same-step prompt"}"""
        for (timeline in listOf(values(other, prompt, step, idle), values(prompt, other, step, idle),
            values(prompt, prompt, step, idle))) {
            failure(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY) {
                correlateVoiceCodingReply(timeline, "msg_voice")
            }
        }
    }

    private fun failure(reason: VoiceDelegationFailure.Reason, block: () -> Unit) {
        try { block(); fail("Expected correlation failure") }
        catch (e: VoiceDelegationFailure) { assertEquals(reason, e.reason) }
    }
}

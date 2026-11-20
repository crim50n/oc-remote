package dev.minios.ocremote.data.voice

import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.TimeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSessionObservationTest {
    private fun reply(text: String = "Existing work is finished", session: String = "ses_external") =
        MessageWithParts(
            Message.Assistant("msg_existing", session, time = TimeInfo(1, 2), parentId = "msg_manual"),
            listOf(Part.Text("prt_reply", session, "msg_existing", text)),
        )
    private fun field(result: JsonObject, name: String) = result.getValue(name).jsonPrimitive.content

    @Test fun observesWorkStartedOutsideTheCallWithoutInventingOwnedTaskCompletion() = runTest {
        var reads = 0
        val result = voiceObserveSession("other_server", "ses_external", 10_000,
            read = {
                reads++
                if (reads < 3) VoiceSessionWaitSnapshot(SessionStatus.Busy)
                else VoiceSessionWaitSnapshot(SessionStatus.Idle, latestReply = reply())
            }, current = { true })
        assertEquals(3, reads)
        assertEquals("observed", field(result, "status"))
        assertEquals("session", field(result, "observation"))
        assertEquals("idle", field(result, "session_status"))
        assertEquals("other_server", field(result, "server_id"))
        assertEquals("ses_external", field(result, "session_id"))
        assertFalse(result["task_correlated"]!!.jsonPrimitive.boolean)
        assertFalse(result["timed_out"]!!.jsonPrimitive.boolean)
        assertNull(result["task_id"])
        assertNull(result["prompt_id"])
        assertEquals("Existing work is finished",
            result["latest_reply"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertTrue(testScheduler.currentTime >= 1500)
    }

    @Test fun timeoutLeavesRunningWorkRunningAndMayBeObservedAgain() = runTest {
        var busy = true
        val read = suspend {
            VoiceSessionWaitSnapshot(if (busy) SessionStatus.Busy else SessionStatus.Idle,
                latestReply = if (busy) null else reply())
        }
        val first = voiceObserveSession("s", "ses_external", 1000, read, { true })
        assertEquals("observed", field(first, "status"))
        assertEquals("running", field(first, "session_status"))
        assertTrue(first["timed_out"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, first["latest_reply"])
        busy = false
        val second = voiceObserveSession("s", "ses_external", 1000, read, { true })
        assertEquals("idle", field(second, "session_status"))
        assertFalse(second["timed_out"]!!.jsonPrimitive.boolean)
    }

    @Test fun pendingPermissionOrQuestionIsNotPresentedAsFinished() = runTest {
        for (pending in listOf(1 to 0, 0 to 2)) {
            var reads = 0
            val result = voiceObserveSession("s", "ses_external", 1000,
                read = {
                    reads++
                    VoiceSessionWaitSnapshot(SessionStatus.Idle, pending.first, pending.second, reply("OLD"))
                }, current = { true })
            assertEquals(1, reads)
            assertEquals("needs_input", field(result, "session_status"))
            assertEquals(JsonNull, result["latest_reply"])
            assertEquals(pending.first, result["pending_permissions"]!!.jsonPrimitive.int)
            assertEquals(pending.second, result["pending_questions"]!!.jsonPrimitive.int)
            assertFalse(result["timed_out"]!!.jsonPrimitive.boolean)
            assertFalse(result.toString().contains("OLD"))
        }
    }

    @Test fun retryRemainsRunningAndFirstReadTimeoutNeverInventsIdle() = runTest {
        val retry = voiceObserveSession("s", "ses_external", 1000,
            read = { VoiceSessionWaitSnapshot(SessionStatus.Retry(1, "private reason", 99)) },
            current = { true })
        assertEquals("running", field(retry, "session_status"))
        assertFalse(retry.toString().contains("private reason"))
        val unavailable = voiceObserveSession("s", "ses_external", 1000,
            read = { delay(5000); VoiceSessionWaitSnapshot(SessionStatus.Idle) }, current = { true })
        assertEquals("unknown", field(unavailable, "session_status"))
        assertTrue(unavailable["timed_out"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, unavailable["latest_reply"])
    }

    @Test fun retirementBeforeOrDuringReadSuppressesOldSessionData() = runTest {
        var reads = 0
        val retired = voiceObserveSession("s", "ses_external", 1000,
            read = { reads++; VoiceSessionWaitSnapshot(SessionStatus.Idle, latestReply = reply("SECRET")) },
            current = { false })
        assertEquals(0, reads)
        assertEquals("session_scope_changed", field(retired, "reason"))
        var current = true
        val changed = voiceObserveSession("s", "ses_external", 1000,
            read = {
                current = false
                VoiceSessionWaitSnapshot(SessionStatus.Idle, latestReply = reply("SECRET"))
            }, current = { current })
        assertEquals("session_scope_changed", field(changed, "reason"))
        assertFalse(changed.toString().contains("SECRET"))
    }

    @Test fun badResponseAndApiErrorsNeverExposePayloadOrFakeCompletion() = runTest {
        val foreign = voiceObserveSession("s", "ses_external", 1000,
            read = { VoiceSessionWaitSnapshot(SessionStatus.Idle, latestReply = reply("FOREIGN", "ses_other")) },
            current = { true })
        assertEquals("read_unavailable", field(foreign, "reason"))
        assertFalse(foreign.toString().contains("FOREIGN"))
        val failed = voiceObserveSession("s", "ses_external", 1000,
            read = { throw IOException("Authorization Bearer SECRET") }, current = { true })
        assertEquals("read_unavailable", field(failed, "reason"))
        assertFalse(failed.toString().contains("SECRET"))
    }

    @Test fun outerCancellationStopsObservationWithoutReturningAResult() = runTest {
        var cancelled = false
        try {
            voiceObserveSession("s", "ses_external", 1000,
                read = { throw CancellationException("user started another turn") }, current = { true })
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test fun longObservedReplyCarriesItsMessageContinuation() = runTest {
        val result = voiceObserveSession("s", "ses_external", 1000,
            read = { VoiceSessionWaitSnapshot(SessionStatus.Idle, latestReply = reply("x".repeat(20_000))) },
            current = { true })
        val message = result["latest_reply"]!!.jsonObject
        assertEquals(6000, message["text"]!!.jsonPrimitive.content.length)
        assertEquals(6000, message["next_offset"]!!.jsonPrimitive.int)
        assertEquals(20_000, message["total_characters"]!!.jsonPrimitive.int)
        assertEquals("msg_existing", message["message_id"]!!.jsonPrimitive.content)
    }

    @Test fun zeroWaitReadsOnceWithoutPollingOrInventingCompletion() = runTest {
        var reads = 0
        val result = voiceObserveSession("s", "ses_external", 0,
            read = { reads++; VoiceSessionWaitSnapshot(SessionStatus.Busy) }, current = { true })
        assertEquals(1, reads)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals("running", field(result, "session_status"))
        assertFalse(result["timed_out"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, result["latest_reply"])
        assertFalse(result["task_correlated"]!!.jsonPrimitive.boolean)
    }

    @Test fun zeroWaitStillBoundsASlowReadAndSuppressesRetiredData() = runTest {
        val timedOut = voiceObserveSession("s", "ses_external", 0,
            read = { delay(20_000); VoiceSessionWaitSnapshot(SessionStatus.Idle, latestReply = reply("SECRET")) },
            current = { true })
        assertEquals(10_000L, testScheduler.currentTime)
        assertEquals("unknown", field(timedOut, "session_status"))
        assertTrue(timedOut["timed_out"]!!.jsonPrimitive.boolean)
        assertFalse(timedOut.toString().contains("SECRET"))
        var active = true
        val retired = voiceObserveSession("s", "ses_external", 0,
            read = { active = false; VoiceSessionWaitSnapshot(SessionStatus.Idle, latestReply = reply("SECRET")) },
            current = { active })
        assertEquals("session_scope_changed", field(retired, "reason"))
        assertFalse(retired.toString().contains("SECRET"))
    }
}

package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.parseV2SseEvent
import dev.minios.ocremote.data.repository.AssistantReply
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.domain.model.TimeInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionReplyStreamTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val started = Message.Assistant("msg_reply", "ses_one", time = TimeInfo(NOW), parentId = "msg_user")
    private val complete = started.copy(time = started.time.copy(completed = NOW + 2), finish = "stop")
    private val text = Part.Text("txt", "ses_one", "msg_reply", "Answer")

    @Test fun v1HistoryIdleAndUserChangesDoNotCreateUnreadButALiveCompletedAnswerDoes() {
        val fixture = Fixture(false)
        fixture.reducer.mergeMessages("ses_one", listOf(MessageWithParts(complete, listOf(text))), serverId = "server")
        assertNull(fixture.event(SseEvent.SessionIdle("ses_one")))
        assertNull(fixture.event(SseEvent.MessageUpdated(complete)))
        assertNull(fixture.event(SseEvent.SessionRenamed("ses_one", "new title", NOW)))
        assertNull(fixture.event(SseEvent.MessageUpdated(Message.User("msg_user", "ses_one", time = TimeInfo(NOW)))))

        val live = Fixture(false)
        assertNull(live.event(SseEvent.MessageUpdated(started)))
        assertNull(live.event(SseEvent.MessagePartUpdated(text)))
        assertEquals(AssistantReply("ses_one", NOW + 2, "msg_reply"), live.event(SseEvent.MessageUpdated(complete)))
        assertNull(live.event(SseEvent.SessionIdle("ses_one")))
        assertNull(live.event(SseEvent.MessageUpdated(complete)))
    }

    @Test fun v1IgnoresSyntheticToolOnlyFailedAndOldOutput() {
        val fixture = Fixture(false)
        assertNull(fixture.event(SseEvent.MessageUpdated(started)))
        assertNull(fixture.event(SseEvent.MessagePartUpdated(text.copy(synthetic = true))))
        assertNull(fixture.event(SseEvent.MessageUpdated(complete)))
        assertNull(fixture.event(SseEvent.MessageUpdated(complete.copy(finish = "tool-calls"))))
        assertNull(fixture.event(SseEvent.MessagePartUpdated(text)))
        assertNull(fixture.event(SseEvent.MessageUpdated(complete.copy(error = Message.Assistant.ErrorInfo("aborted")))))
        val old = complete.copy(time = TimeInfo(NOW - 1_000_000, NOW - 999_999))
        assertNull(fixture.event(SseEvent.MessageUpdated(old)))
    }

    @Test fun v2RequiresSuccessfulExecutionAndFinalAssistantText() {
        val fixture = Fixture(true)
        assertNull(fixture.v2("session.execution.started", 0))
        val stepStarted = ""","assistantMessageID":"msg_reply","model":{"id":"fixture"}"""
        val stepEnded = ""","assistantMessageID":"msg_reply","finish":"stop","tokens":{}"""
        val textEnded = ",\"assistantMessageID\":\"msg_reply\",\"ordinal\":0,\"text\":\"Answer\""
        assertNull(fixture.v2("session.step.started", 1, stepStarted))
        assertNull(fixture.v2("session.step.ended", 3, stepEnded))
        assertNull(fixture.v2("session.execution.succeeded", 4))
        assertEquals(
            AssistantReply("ses_one", NOW + 4, "msg_reply"),
            fixture.v2("session.text.ended", 2, textEnded),
        )
        assertNull(fixture.v2("session.execution.succeeded", 4))
        val interrupted = Fixture(true)
        assertNull(interrupted.v2("session.step.started", 1, stepStarted))
        assertNull(interrupted.v2("session.text.ended", 2, textEnded))
        assertNull(interrupted.v2("session.step.ended", 3, stepEnded))
        assertNull(interrupted.v2("session.execution.interrupted", 4))
    }

    @Test fun pushRequiresAnAuthenticatedTypedSuccessWithAnswerEvidenceAndASession() {
        fun parse(details: String, kind: String = "turn") = PushAlertsMessage.parse(json.parseToJsonElement("""
            {"v":1,"type":"$kind","time":$NOW,"id":"ses_one","sessionID":"ses_one","body":"Finished","data":$details}
        """).jsonObject) as PushAlertsMessage.Show
        assertEquals(AssistantReply("ses_one", NOW, "msg_reply"),
            parse("""{"outcome":"succeeded","messageID":"msg_reply"}""").assistantReply())
        assertEquals(AssistantReply("ses_one", NOW, null),
            parse("""{"outcome":"succeeded","text":"Answer"}""").assistantReply())
        assertNull(parse("""{"outcome":"failed","text":"Answer"}""").assistantReply())
        assertNull(parse("""{"outcome":"succeeded","idleMessageID":"msg_idle"}""").assistantReply())
        assertNull(parse("""{"outcome":"succeeded","text":"Answer"}""", "form").assistantReply())
    }

    @Test fun v2NewerCompletedStepSupersedesEarlierCandidateWhenStartWasMissed() {
        val fixture = Fixture(true)
        assertNull(fixture.v2("session.execution.started", 0))
        assertNull(fixture.v2("session.step.started", 1, ""","assistantMessageID":"msg_earlier","model":{"id":"fixture"}"""))
        assertNull(fixture.v2("session.text.ended", 2, ",\"assistantMessageID\":\"msg_earlier\",\"text\":\"Earlier\""))
        assertNull(fixture.v2("session.step.ended", 3, ""","assistantMessageID":"msg_earlier","finish":"stop","tokens":{}"""))
        assertNull(fixture.v2("session.text.ended", 4, ",\"assistantMessageID\":\"msg_final\",\"text\":\"Final answer\""))
        assertNull(fixture.v2("session.step.ended", 5, ""","assistantMessageID":"msg_final","finish":"stop","tokens":{}"""))
        assertNull(fixture.v2("session.step.ended", 3, ""","assistantMessageID":"msg_earlier","finish":"stop","tokens":{}"""))
        assertEquals(AssistantReply("ses_one", NOW + 6, "msg_final"), fixture.v2("session.execution.succeeded", 6))
    }

    @Test fun reconnectHistoryMustMatchTheSuccessfulExecutionWindowAndFinalVisibleOutput() {
        val session = Session("ses_one", time = Session.Time(NOW - 100, NOW + 100, busy = NOW, idle = NOW + 3),
            outcome = "succeeded")
        assertEquals(AssistantReply(session.id, NOW + 2, "msg_reply"),
            session.recoveredAssistantReply(listOf(MessageWithParts(complete, listOf(text)))))
        assertNull(session.recoveredAssistantReply(listOf(
            MessageWithParts(complete.copy(time = TimeInfo(NOW - 2, NOW - 1)), listOf(text)),
        )))
        assertNull(session.recoveredAssistantReply(listOf(
            MessageWithParts(complete.copy(time = TimeInfo(NOW + 1, NOW + 4)), listOf(text)),
        )))
    }

    private inner class Fixture(private val modern: Boolean) {
        val reducer = EventReducer().also {
            it.upsertSession("server", Session("ses_one", time = Session.Time(NOW - 100, NOW - 100)))
        }
        private val stream = SessionReplyStream(NOW) { NOW + 100 }

        fun event(event: SseEvent): AssistantReply? {
            reducer.processEvent(event, "server")
            return stream.receive(
                event, modern, { id -> reducer.sessions.value.firstOrNull { it.id == id } },
                { reducer.messages.value[it].orEmpty() }, { reducer.parts.value[it].orEmpty() },
            )
        }

        fun v2(type: String, offset: Long, extra: String = "") = event(checkNotNull(parseV2SseEvent(
            json.parseToJsonElement("""
                {"type":"$type","created":${NOW + offset},"data":{"sessionID":"ses_one"$extra}}
            """).jsonObject, json,
        )))
    }

    private companion object {
        const val NOW = 1_795_644_290_000L
    }
}

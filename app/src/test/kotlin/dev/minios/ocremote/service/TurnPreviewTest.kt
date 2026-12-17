package dev.minios.ocremote.service

import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.domain.model.TimeInfo
import org.junit.Assert.*
import org.junit.Test

class TurnPreviewTest {
    private val session = Session("s", time = Session.Time(1, 50, busy = 20, idle = 50), outcome = "succeeded")
    private val answer = Message.Assistant("reply", "s", time = TimeInfo(22, 49), parentId = "question")
    private val text = Part.Text("visible", "s", "reply", "## Done\n- **Fixed** [issue](https://example.org)\n`42` passed")
    private val success = SseEvent.SessionIdle("s", "succeeded", 50)

    private fun result(
        event: SseEvent.SessionIdle = success,
        target: Session? = session,
        messages: List<Message> = listOf(answer),
        status: SessionStatus = SessionStatus.Idle,
        parts: List<Part> = listOf(text),
    ) = completedTurn(event, target, status, messages, mapOf("reply" to parts))

    @Test fun previewShowsConclusionAndOnlyVisibleAssistantText() {
        val parts = listOf(Part.Reasoning("reasoning", "s", "reply", "secret"), text,
            text.copy(synthetic = true), text.copy(ignored = true), text.copy(sessionId = "foreign"))
        assertEquals(TurnPreview("42 passed", "Done\n• Fixed issue\n42 passed"), result(parts = parts)?.preview)
        assertEquals("42 passed", result(event = SseEvent.SessionIdle("s"))?.preview?.text)
    }

    @Test fun longAnswersKeepTheEndWithinTheExpandedBudget() {
        val preview = turnPreview((1..12).joinToString("\n") { "Line $it" })!!
        assertEquals("Line 12", preview.text)
        assertEquals("Line 6", preview.expanded.lines().first())
        val long = turnPreview("🎉".repeat(300) + " Done")!!
        assertTrue(long.expanded.endsWith("Done"))
        assertTrue(long.expanded.length <= 267)
        assertFalse(long.expanded[1].isLowSurrogate())
    }

    @Test fun onlyAuthoritativeSuccessAllowsANonTextResult() {
        val parts = listOf(Part.Reasoning("reasoning", "s", "reply", "private"))
        assertNull(result(SseEvent.SessionIdle("s"), parts = parts))
        assertNotNull(result(parts = parts))
        assertNull(result(parts = parts)?.preview)
        assertNull(result(messages = listOf(answer.copy(time = TimeInfo(10))))?.preview)
        assertNull(result(SseEvent.SessionIdle("s"), messages = listOf(answer, Message.User("new", "s", time = TimeInfo(60)))))
    }

    @Test fun interruptedStaleFailedOrChildTurnsDoNotClaimSuccess() {
        assertNull(result(success.copy(outcome = "interrupted")))
        assertNull(result(success.copy(timestamp = 40)))
        assertNull(result(target = session.copy(parentId = "parent")))
        assertNull(result(target = null))
        assertNull(result(target = session.copy(time = session.time.copy(viewed = 51))))
        assertNull(result(status = SessionStatus.Busy))
        assertNull(result(messages = listOf(answer.copy(error = Message.Assistant.ErrorInfo("failure")))))
    }

    @Test fun genericIdleAndExplicitCompletionIdentifyTheSameAnswer() {
        assertEquals(result(SseEvent.SessionIdle("s"))!!.identity, result()!!.identity)
    }

    @Test fun delayedAlertsCannotOutliveANewerTurnOrDuplicateTerminalEvents() {
        val alerts = TurnAlerts()
        val queued = alerts.reserve("s", false)!!
        alerts.reset("s")
        assertFalse(alerts.claim("s", queued, "old"))
        val success = alerts.reserve("s", true)!!
        assertNull(alerts.reserve("s", false))
        assertTrue(alerts.claim("s", success, "turn:50"))
        assertFalse(alerts.claim("s", alerts.reserve("s", true)!!, "turn:50"))
        val pending = alerts.reserve("s", true)!!
        alerts.reserve("s", true) // interrupted
        assertFalse(alerts.claim("s", pending, "turn:60"))
        assertNull(alerts.reserve("s", false))
        assertTrue(alerts.claim("other", alerts.reserve("other", false)!!, "turn:50"))
    }

    @Test fun projectGroupingDoesNotMergeClonedServersOrExposePaths() {
        assertNotEquals(turnGroup("one", "/private"), turnGroup("two", "/private"))
        assertNotEquals(turnGroup("one", "/a"), turnGroup("one", "/b"))
        assertFalse(turnGroup("one", "/private").contains("private"))
    }
}

package dev.minios.ocremote.service

import dev.minios.ocremote.domain.model.Session
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushAlertsTest {
    @Test fun v2ServerUsesOpaqueKeysWhileRequestsOpenTheRootSession() {
        val permission = assertShow("""
            {"v":1,"type":"permission","time":$NOW,"id":"permission:wire id","sessionID":"ses_parent",
             "directory":"/project","title":"Private chat","body":"Needs permission: shell",
             "data":{"requestID":"different-request","replySessionID":"ses_child","resources":["sample command",null],
                     "decisions":["once","always"]}}
        """)
        val form = assertShow("""
            {"v":1,"type":"form","time":$NOW,"id":"frm_1","sessionID":"ses_parent","body":"Fallback question",
             "data":{"replySessionID":"ses_child","inlineReply":true,
                     "fields":[{"type":"string","description":"Which database?"}]}}
        """)
        assertEquals("permission:wire id", permission.id)
        assertEquals("ses_parent", permission.sessionId)
        assertEquals(PushAlertsMessage.Content.Permission(listOf("sample command")), permission.content)
        assertEquals("ses_parent", form.sessionId)
        assertEquals(PushAlertsMessage.Content.Form("Which database?"), form.content)
    }

    @Test fun unsupportedTypesAndVersionsAreTextOnlyAndInvalidTargetsAreNotRouted() {
        val version = assertShow("""
            {"v":2,"type":"turn","time":$NOW,"id":"opaque","sessionID":"../failed","body":"Some text",
             "data":{"outcome":"succeeded","text":"Never used for a typed reply"}}
        """)
        assertEquals(PushAlertsMessage.Content.Other, version.content)
        assertNull(version.sessionId)
        assertEquals(PushAlertsMessage.Content.Other, assertShow("""
            {"v":1,"type":"plugin","time":$NOW,"id":"opaque","body":"A plugin alert with no session"}
        """).content)
        assertNull(parse("""{"v":1,"type":"plugin","id":"opaque","time":"$NOW","body":"bad time"}"""))
        assertNull(parse("""{"v":1,"type":"turn","id":"opaque","time":$NOW,"body":"Stopped","data":{"outcome":"interrupted"}}"""))
        assertNull(parse("""{"v":2,"type":"clear","time":$NOW,"ids":["opaque"]}"""))
    }

    @Test fun clearUsesIdsOnlyAndRejectsUnreadableEntries() {
        assertEquals(PushAlertsMessage.Clear(NOW, setOf("per_1", "per_2")), parse("""
            {"v":1,"type":"clear","time":$NOW,"ids":["per_1",{},false,"","per_1","per_2"],"title":"ignored"}
        """))
        assertNull(parse("""{"v":1,"type":"clear","time":$NOW,"ids":{"not":"an array"}}"""))
    }

    @Test fun completionKeepsAnswerOrFailureDetailsSeparate() {
        assertEquals(PushAlertsMessage.Content.Turn("succeeded", "**Done**"), assertShow("""
            {"v":1,"type":"turn","id":"ses_1","time":$NOW,"sessionID":"ses_1","body":"Finished",
             "data":{"outcome":"succeeded","text":"**Done**"}}
        """).content)
        assertEquals(PushAlertsMessage.Content.Turn("failed", "Provider unavailable"), assertShow("""
            {"v":1,"type":"turn","id":"ses_1","time":$NOW,"sessionID":"ses_1","body":"Failed",
             "data":{"outcome":"failed","text":"Old progress","error":{"message":"Provider unavailable"}}}
        """).content)
    }

    @Test fun orderingSurvivesPersistenceIncludingClearBeforeShowAndSameTimeClear() {
        val key = pushAlertKey("server", "revision", "event")
        val clearFirst = PushAlertsLedger().remember(key, NOW, clear = true)
        assertFalse(clearFirst.accepts(key, NOW - 1, NOW))
        assertFalse(clearFirst.accepts(key, NOW, NOW))
        assertTrue(clearFirst.accepts(key, NOW + 1, NOW))

        val shown = clearFirst.remember(key, NOW + 1)
        assertTrue(shown.stillShown(key, NOW + 1))
        assertFalse(shown.accepts(key, NOW + 1, NOW))
        assertEquals(shown, shown.remember(key, NOW, clear = true))
        val recreated = Json.decodeFromString<PushAlertsLedger>(Json.encodeToString(shown.remember(key, NOW + 1, clear = true)))
        assertFalse(recreated.stillShown(key, NOW + 1))
        assertFalse(recreated.accepts(key, NOW + 1, NOW))
        assertTrue(recreated.accepts(key, NOW + 2, NOW))
    }

    @Test fun ledgerScopesOpaqueIdsAndBoundsLateReplaysAndFutureTimestamps() {
        val key = pushAlertKey("server-a", "one", "request")
        val ledger = PushAlertsLedger().remember(key, NOW, clear = true)
        assertNotEquals(key, pushAlertKey("server-a", "one:request", ""))
        assertTrue(ledger.accepts(pushAlertKey("server-a", "two", "request"), NOW, NOW))
        assertTrue(ledger.accepts(pushAlertKey("server-b", "one", "request"), NOW, NOW))
        val later = NOW + PUSH_REPLAY_WINDOW_MS + 1
        val pruned = ledger.prune(later)
        assertTrue(pruned.events.isEmpty())
        assertFalse(pruned.accepts(key, NOW, later))
        assertFalse(pruned.accepts(key, Long.MAX_VALUE, NOW))
    }

    @Test fun ledgerDoesNotEvictATombstoneAndStillHandlesClearsWhenFull() {
        val entries = (1..4096).associate { it.toString() to PushAlertSeen(NOW, clear = true) }
        val full = PushAlertsLedger(entries)
        assertFalse(full.accepts("new", NOW + 1, NOW))
        val clear = full.remember("untracked", NOW + 50, clear = true)
        assertEquals(entries, clear.events)
        val next = NOW + PUSH_REPLAY_WINDOW_MS + 1
        val afterPrune = clear.prune(next)
        assertFalse(afterPrune.accepts("untracked", NOW + 50, next))
        assertTrue(afterPrune.accepts("untracked", NOW + 51, next))
    }

    @Test fun sseAndFcmShareATurnButLaterTimestampsAndRevisionsRemainIndependent() {
        val session = "ses_turn"
        val key = pushAlertKey("server", "revision", session)
        val sse = SharedAlertKey(key)
        val push = assertShow("""
            {"v":1,"type":"turn","id":"ses_turn","sessionID":"ses_turn","time":$NOW,"body":"Finished",
             "data":{"outcome":"succeeded"}}
        """).sharedKey("server", "revision", Json.parseToJsonElement("{}").jsonObject)
        for ((first, duplicate) in listOf(sse to push, push to sse)) {
            val claimed = PushAlertsLedger().claim(first, NOW, NOW)
            assertTrue(claimed.post)
            assertFalse(claimed.ledger.claim(duplicate, NOW, NOW).post)
            val (clear, keys) = claimed.ledger.clear(setOf(key), NOW, forceAttention = false)
            assertEquals(setOf(key), keys)
            assertFalse(clear.claim(duplicate, NOW, NOW).post)
            assertTrue(clear.claim(duplicate, NOW + 1, NOW).post)
            assertTrue(clear.claim(SharedAlertKey(pushAlertKey("server", "new", session)), NOW, NOW).post)
        }
    }

    @Test fun attentionUsesRequestIdentityAndAnOlderClockCannotUndoItsClear() {
        val raw = """
            {"v":1,"type":"permission","time":$NOW,"id":"opaque","body":"A permission",
             "data":{"requestID":"per_1","replySessionID":"ses_child"}}
        """
        val push = assertShow(raw).sharedKey("server", "revision", Json.parseToJsonElement(raw).jsonObject)
        val sse = SharedAlertKey(pushAlertKey("server", "revision", "per_1"), attention = true)
        assertEquals(sse.key, push.key)
        assertNotEquals(push.key, push.wireKey)
        val sseClaim = PushAlertsLedger().claim(sse, NOW + 500, NOW + 500)
        assertTrue(sseClaim.post)
        val duplicate = sseClaim.ledger.claim(push, NOW, NOW + 500)
        assertFalse(duplicate.post)
        val (cleared, cancelled) = duplicate.ledger.clear(setOf(push.wireKey), NOW + 1, forceAttention = false)
        assertEquals(setOf(push.key, push.wireKey), cancelled)
        assertFalse(cleared.claim(sse, NOW + 600, NOW + 600).post)
        assertFalse(cleared.claim(push, NOW + 600, NOW + 600).post)

        val (clearFirst, _) = PushAlertsLedger().clear(setOf(push.wireKey), NOW + 1, forceAttention = false)
        val learned = clearFirst.claim(push, NOW, NOW + 500)
        assertFalse(learned.post)
        assertFalse(learned.ledger.claim(sse, NOW + 500, NOW + 500).post)
    }

    @Test fun pushedReplyRequiresTheSameCurrentTerminalEvent() {
        val capability = PushedTurnReply("revision", "opaque-key", NOW, "succeeded")
        val timing = Session.Time(created = NOW - 200, updated = NOW, busy = NOW - 100, idle = NOW)
        val session = Session("ses_parent", directory = "/project", outcome = "succeeded", time = timing)
        assertTrue(capability.matches(session, NOW + 1))
        assertFalse(capability.matches(session.copy(outcome = "failed"), NOW + 1))
        assertFalse(capability.matches(session.copy(time = timing.copy(idle = NOW - 1)), NOW + 1))
        assertFalse(capability.matches(session.copy(time = timing.copy(busy = NOW + 1)), NOW + 1))
        assertFalse(capability.matches(session.copy(time = timing.copy(updated = NOW + 1)), NOW + 1))
        assertFalse(capability.matches(session, NOW + PUSH_REPLAY_WINDOW_MS + 1))
    }

    @Test fun displayTextIsBoundedAndStripsBidiOverrideButKeepsRightToLeftText() {
        assertEquals("مرحبًا", pushDisplayText("\u202Eمرحبًا\u202C\u0000"))
        assertEquals("x".repeat(1499), pushDisplayText("x".repeat(1499) + "💬"))
    }

    private fun assertShow(text: String): PushAlertsMessage.Show = parse(text) as PushAlertsMessage.Show

    private fun parse(text: String): PushAlertsMessage? = PushAlertsMessage.parse(Json.parseToJsonElement(text).jsonObject)

    private companion object {
        const val NOW = 1_795_644_290_720L
    }
}

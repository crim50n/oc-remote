package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class VoiceAppLocationHubTest {
    private val a = VoiceViewedSession("s1", "ses_a", "/project", "A")
    private val b = VoiceViewedSession("s1", "ses_b", "/project", "B")

    @Test fun switchingChatsChangesViewWithoutCreatingACall() {
        val hub = VoiceAppLocationHub()
        hub.publish(VoiceAppPage.CHAT, a)
        val first = hub.state.value
        hub.publish(VoiceAppPage.CHAT, b)
        val next = hub.state.value
        assertEquals(b, next.visibleSession)
        assertEquals(b, next.lastViewedSession)
        assertTrue(next.revision > first.revision)
        hub.publish(VoiceAppPage.CHAT, b)
        assertEquals(next, hub.state.value)
    }

    @Test fun otherScreensKeepLastChatOnlyAsHistory() {
        val hub = VoiceAppLocationHub()
        hub.publish(VoiceAppPage.CHAT, a)
        hub.publish(VoiceAppPage.OTHER)
        assertEquals(null, hub.state.value.visibleSession)
        assertEquals(a, hub.state.value.lastViewedSession)
        hub.publish(VoiceAppPage.VOICE)
        assertEquals(null, hub.state.value.visibleSession)
        assertEquals(a, hub.state.value.lastViewedSession)
    }

    @Test fun aNewChatSupersedesLastViewed() {
        val hub = VoiceAppLocationHub()
        hub.publish(VoiceAppPage.CHAT, a)
        hub.publish(VoiceAppPage.HOME)
        hub.publish(VoiceAppPage.CHAT, b)
        assertEquals(b, hub.state.value.lastViewedSession)
    }

    @Test fun malformedIdsAndTitlesAreNotPublished() {
        assertThrows(IllegalArgumentException::class.java) {
            VoiceViewedSession("", "ses_a", "/project")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VoiceViewedSession("s1", "ses_a", "/project", "line\ncontrol")
        }
    }

    @Test fun modelViewContainsOnlyScreenFactsNotExecutableTargets() {
        val hub = VoiceAppLocationHub()
        hub.publish(VoiceAppPage.CHAT, a)
        val facts = voiceAppLocationContext(hub.state.value)
        assertEquals("chat", facts["screen"]!!.jsonPrimitive.content)
        assertEquals("ses_a", facts["onScreenSession"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        assertEquals("A", facts["lastViewedSession"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        assertFalse(facts.toString().contains("password", ignoreCase = true))
        hub.publish(VoiceAppPage.VOICE)
        val changed = voiceAppLocationContext(hub.state.value)
        assertEquals(null, changed["onScreenSession"])
        assertEquals("ses_a", changed["lastViewedSession"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
    }

    @Test fun independentReasoningRequestIncludesLatestViewAsUntrustedData() {
        val hub = VoiceAppLocationHub()
        hub.publish(VoiceAppPage.CHAT, b)
        val input = VoiceReasoningInput("Describe this session", emptyList(), appLocation = hub.state.value)
        val envelope = VoiceAssistantProtocol.input(input)
        assertEquals("ses_b", envelope["applicationView"]!!.jsonObject["onScreenSession"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        assertEquals("ses_b", VoiceReasoningProtocol(kotlinx.serialization.json.Json).context(input)
            .let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject["applicationView"]!! }
            .jsonObject["onScreenSession"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
    }

    @Test fun liveProviderReceivesBoundedPassiveViewContextWithoutCodingInstructions() {
        val hub = VoiceAppLocationHub()
        hub.publish(VoiceAppPage.CHAT, VoiceViewedSession("server1", "ses_b", "/private/hidden",
            "Session B"))
        val proto = VoiceLiveClientProtocol()
        val frame = proto.viewedSessionChanged(hub.state.value)
        assertEquals("session.thinking.append", frame["type"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, frame["delegation_id"])
        val content = frame["content"]!!.jsonPrimitive.content
        assertTrue(content.contains("ses_b"))
        assertTrue(content.contains("context only"))
        assertFalse(content.contains("/private/hidden"))
        assertFalse(content.contains("PASSWORD"))
        assertFalse(content.contains("session.instructions.append"))
        assertTrue(content.toByteArray(Charsets.UTF_8).size <= 480)
        assertNotEquals(frame["event_id"], proto.viewedSessionChanged(hub.state.value)["event_id"])
    }

    @Test fun impossibleChatPageWithoutSessionIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAppLocationHub().publish(VoiceAppPage.CHAT)
        }
    }
}

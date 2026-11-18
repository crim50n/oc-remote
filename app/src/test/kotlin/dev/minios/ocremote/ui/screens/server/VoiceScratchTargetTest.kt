package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.parseV2SseEvent
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.voiceCodingNavigation
import dev.minios.ocremote.ui.screens.chat.SessionMenuTarget
import dev.minios.ocremote.ui.screens.chat.voiceSessionLaunch
import dev.minios.ocremote.ui.screens.chat.sessionMenuOriginalSnapshot
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceScratchTargetTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val server = "server"

    private fun created(id: String, title: String, at: Long, marked: Boolean = false) = parseV2SseEvent(
        json.parseToJsonElement("""{"id":"evt_$id","type":"session.created","created":$at,"data":{
            "sessionID":"$id","projectID":"project","title":"$title","location":{"directory":"/repo"},
            "model":{"id":"model","providerID":"provider"},
            "metadata":{"ocRemoteVoiceReasoning":$marked}}}""").jsonObject, json,
    )!!

    private fun Session.menu() = SessionMenuTarget(
        ServerConnection("https://fixture.invalid", null), 1, 1, id, directory, workspaceId, 0, 0, null, true,
        sessionCreatedAt = time.created, sessionProjectId = projectId, isVoiceReasoning = isVoiceReasoning,
    )

    @Test fun launchProducerRejectsMarkedSessionButNotIdenticalUserTitle() {
        val reducer = EventReducer()
        reducer.processEvent(created("ses_scratch", "Voice reasoning", 10, marked = true), server)
        reducer.processEvent(created("ses_user", "Voice reasoning", 11), server)
        val marked = reducer.sessions.value.single { it.id == "ses_scratch" }
        val user = reducer.sessions.value.single { it.id == "ses_user" }
        assertNull(marked.menu().voiceSessionLaunch(server, marked.id))
        assertNotNull(user.menu().voiceSessionLaunch(server, user.id))
    }

    @Test fun alreadyOpenDirectRouteGuardRejectsMarkedSessionWithOtherwiseMatchingIdentity() {
        val reducer = EventReducer()
        reducer.processEvent(created("ses_scratch", "Voice reasoning", 10, marked = true), server)
        val marked = reducer.sessions.value.single().copy(serverId = server)
        // An existing/deep route carries no trusted "internal" flag. Inspect the actual stored session.
        val direct = VoiceSessionLaunch(server, marked.id, marked.directory, marked.workspaceId, 1, 0,
            sessionCreatedAt = marked.time.created, sessionProjectId = marked.projectId)
        assertTrue(Screen.Voice.createRoute(direct).contains("ses_scratch"))
        assertEquals(VoiceCodingProblem.UNSUPPORTED, VoiceSessionGuard(direct).check(listOf(marked), 1, 0))
        assertNull(voiceCodingNavigation(direct,
            dev.minios.ocremote.domain.model.ServerConfig(id = server, url = "https://fixture.invalid"),
            listOf(marked), previousMatches = true, targetCurrent = true))
        assertNull(VoiceSessionGuard(direct).check(listOf(marked.copy(
            metadata = dev.minios.ocremote.domain.model.SessionMetadata())), 1, 0))
    }

    @Test fun scratchSseLifecycleAndRestMergePreserveOriginalIdentityTitleLocationRevisionsAndLaunch() {
        val reducer = EventReducer()
        reducer.processEvent(created("ses_original", "ARC", 10), server)
        val original = reducer.sessions.value.single()
        val launch = requireNotNull(original.menu().voiceSessionLaunch(server, original.id))
        val guard = VoiceSessionGuard(launch)
        val beforeLocations = reducer.sessionLocationRevisions.value[original.id] ?: 0L
        fun assertOriginal() {
            val current = reducer.sessions.value.single { it.id == original.id }
            assertEquals(original, current)
            assertEquals(beforeLocations, reducer.sessionLocationRevisions.value[original.id] ?: 0L)
            assertEquals(launch, current.menu().voiceSessionLaunch(server, current.id))
            assertNull(guard.check(reducer.sessions.value.map { it.copy(serverId = server) }, 1, beforeLocations))
        }
        reducer.processEvent(created("ses_scratch", "Voice reasoning", 20, marked = true), server)
        assertOriginal()
        val scratch = reducer.sessions.value.single { it.id == "ses_scratch" }
        assertTrue(scratch.isVoiceReasoning)
        // Full REST refresh and subsequent partial selection events use production reducer writers.
        reducer.setSessions(server, listOf(scratch))
        reducer.processEvent(parseV2SseEvent(json.parseToJsonElement(
            """{"id":"evt_rename","type":"session.renamed","created":21,
                "data":{"sessionID":"ses_scratch","title":"Internal renamed"}}""",
        ).jsonObject, json)!!, server)
        assertTrue(reducer.sessions.value.single { it.id == scratch.id }.isVoiceReasoning)
        assertOriginal()
        reducer.processEvent(parseV2SseEvent(json.parseToJsonElement(
            """{"id":"ses_original","type":"session.deleted","created":30,
                "data":{"sessionID":"ses_scratch"}}""",
        ).jsonObject, json)!!, server)
        assertFalse(reducer.sessions.value.any { it.id == scratch.id })
        assertOriginal() // Deletion uses data.sessionID, never the envelope event ID.
    }

    @Test fun metadataUpdateSseReachesExistingRouteAndMenuWithoutChangingOtherSessionOrLocationIdentity() {
        val reducer = EventReducer()
        reducer.processEvent(created("ses_original", "ARC", 10), server)
        reducer.processEvent(created("ses_user", "Voice reasoning", 11), server)
        val original = reducer.sessions.value.single { it.id == "ses_original" }
        val user = reducer.sessions.value.single { it.id == "ses_user" }
        val existingLaunch = requireNotNull(user.menu().voiceSessionLaunch(server, user.id))
        val locations = reducer.sessionLocationRevisions.value
        fun update(metadata: String, at: Long) = parseV2SseEvent(json.parseToJsonElement(
            """{"type":"session.metadata.updated","created":$at,
                "metadata":{"ocRemoteVoiceReasoning":true},
                "data":{"sessionID":"ses_user","metadata":$metadata}}""",
        ).jsonObject, json)
        reducer.processEvent(requireNotNull(update("""{"ocRemoteVoiceReasoning":true}""", 20)), server)
        val marked = reducer.sessions.value.single { it.id == user.id }
        assertTrue(marked.isVoiceReasoning)
        assertEquals(user.copy(metadata = marked.metadata, time = user.time.copy(updated = 20)), marked)
        assertEquals(original, reducer.sessions.value.single { it.id == original.id })
        assertEquals(locations, reducer.sessionLocationRevisions.value)
        assertEquals(VoiceCodingProblem.UNSUPPORTED, VoiceSessionGuard(existingLaunch).check(
            reducer.sessions.value.map { it.copy(serverId = server) }, 1, 0))
        val menuSnapshot = requireNotNull(sessionMenuOriginalSnapshot(server, user.id, reducer.subagentEvidence.value[server]))
        assertTrue(menuSnapshot.isVoiceReasoning)
        assertNull(menuSnapshot.menu().voiceSessionLaunch(server, user.id))
        // Invalid schema must not erase a known marker, and a stale update cannot unmark it.
        assertNull(update("true", 30))
        reducer.processEvent(requireNotNull(update("""{"ocRemoteVoiceReasoning":false}""", 12)), server)
        assertTrue(reducer.sessions.value.single { it.id == user.id }.isVoiceReasoning)
        reducer.processEvent(requireNotNull(update("""{"ocRemoteVoiceReasoning":false}""", 31)), server)
        assertFalse(reducer.sessions.value.single { it.id == user.id }.isVoiceReasoning)
        assertNull(VoiceSessionGuard(existingLaunch).check(
            reducer.sessions.value.map { it.copy(serverId = server) }, 1, 0))
    }
}

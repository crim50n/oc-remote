package dev.minios.ocremote.data.voice

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionReadMarker
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceSessionDiscoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun session(id: String, title: String, updated: Long = 2, server: String = "one") =
        Session(id, title = title, directory = "/project", serverId = server, time = Session.Time(1, updated))

    private fun search(
        sessions: List<Session>, query: String? = null, filter: String? = null,
        pinned: List<String> = emptyList(), unread: Map<String, Boolean?> = emptyMap(),
    ) = voiceAppSessionSearch(sessions, "one", query, filter, emptyMap(), emptySet(), pinned, unread)

    @Test fun pinnedListingPreservesDrawerOrderRatherThanUpdateOrder() {
        val sessions = listOf(session("ses_a", "Alpha", 90), session("ses_b", "Beta", 5),
            session("ses_c", "Unpinned", 100))
        assertEquals(listOf("ses_b", "ses_a"), search(sessions, filter = "pinned",
            pinned = listOf("ses_missing", "ses_b", "ses_a", "ses_b")).map(Session::id))
    }

    @Test fun unreadFilterDistinguishesUnknownFromObservedReadAndUnread() {
        val sessions = listOf(session("ses_unread", "Unread"), session("ses_read", "Read"),
            session("ses_unknown", "Unknown"), session("ses_unread", "Other server", server = "two"))
        val unread = mapOf("one:ses_unread" to true, "one:ses_read" to false,
            "one:ses_unknown" to null, "two:ses_unread" to true)
        assertEquals(listOf("ses_unread"), search(sessions, filter = "unread", unread = unread).map(Session::id))
        assertTrue(search(sessions, filter = "unread").isEmpty())
    }

    @Test fun unknownAndReplacementWatermarksDoNotFabricateUnreadState() {
        val value = session("ses_a", "Alpha", 20)
        assertNull(voiceSessionUnread(value, null))
        assertNull(voiceSessionUnread(value, SessionReadMarker(2, 20)))
        assertNull(voiceSessionUnread(value, SessionReadMarker(1, 30)))
        assertEquals(false, voiceSessionUnread(value, SessionReadMarker(1, 20)))
        assertEquals(true, voiceSessionUnread(value, SessionReadMarker(1, 10)))
        assertNull(voiceSessionUnread(value, SessionReadMarker(1, 0)))
    }

    @Test fun exactMatchesRankAheadOfNewerTypingErrors() {
        val sessions = listOf(session("ses_typo", "Buidl OpenCode", 100),
            session("ses_exact", "Build OpenCode", 2),
            session("ses_prefix", "Build OpenCode for Android", 30),
            session("ses_unrelated", "Change settings", 1000))
        assertEquals(listOf("ses_exact", "ses_prefix", "ses_typo"),
            search(sessions, "build opencode").map(Session::id))
    }

    @Test fun spokenSeparatorsAndRussianLetterVariantsCanFindCandidate() {
        val sessions = listOf(session("ses_words", "Open Code", 20),
            session("ses_compact", "OpenCode", 2), session("ses_russian", "Отчёт о сборке ядра", 30))
        assertEquals(listOf("ses_compact", "ses_words"), search(sessions, "opencode").map(Session::id))
        assertEquals(listOf("ses_russian"), search(sessions, "отчет сборка ядра").map(Session::id))
    }

    @Test fun fuzzyMatchingDoesNotGuessShortWordsOrSessionIdentifiers() {
        val sessions = listOf(session("ses_build", "APK", 3), session("ses_other", "Unrelated", 4))
        assertTrue(search(sessions, "api").isEmpty())
        assertTrue(search(sessions, "ses_buidl").isEmpty())
        assertEquals(listOf("ses_build"), search(sessions, "ses_build").map(Session::id))
    }

    @Test fun queryRankingPrecedesPinnedOrderAndNeverEscapesSuppliedPage() {
        val source = listOf(session("ses_typo", "Buidl", 100), session("ses_exact", "Build", 2))
        assertEquals(listOf("ses_exact", "ses_typo"), search(source, "build", "pinned",
            pinned = listOf("ses_typo", "ses_exact")).map(Session::id))
        assertEquals(listOf("ses_typo"), search(source.take(1), "build").map(Session::id))
        assertTrue(search(emptyList(), "build").isEmpty())
    }

    @Test fun fuzzyCandidatesStillRespectServerRootAndArchiveBoundaries() {
        val matching = session("ses_a", "Buidl")
        val source = listOf(matching, matching.copy(id = "ses_wrong", serverId = "two"),
            matching.copy(id = "ses_child", parentId = "ses_a"),
            matching.copy(id = "ses_archived", time = matching.time.copy(archived = 20)))
        assertEquals(listOf("ses_a"), search(source, "build").map(Session::id))
    }

    @Test fun readMarkersPersistAreServerScopedAndNeverRegressWithinSameSession(): Unit = runBlocking {
        val file = temporary.root.resolve("session-read.preferences_pb")
        val context = object : ContextWrapper(null) {}
        var owner = SupervisorJob()
        var store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
        var settings = SettingsRepository(store, Json, context)
        try {
            assertTrue(settings.sessionReadMarkers("one").first().isEmpty())
            settings.markSessionRead("one", "ses_same", 1, 20)
            settings.markSessionRead("one", "ses_same", 1, 10)
            settings.markSessionRead("two", "ses_same", 1, 5)
            assertEquals(SessionReadMarker(1, 20), settings.sessionReadMarkers("one").first()["ses_same"])
            assertEquals(SessionReadMarker(1, 5), settings.sessionReadMarkers("two").first()["ses_same"])
            owner.cancelAndJoin()
            owner = SupervisorJob()
            store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
            settings = SettingsRepository(store, Json, context)
            assertEquals(SessionReadMarker(1, 20), settings.sessionReadMarkers("one").first()["ses_same"])
            // A different creation identity is a replacement, not continuation of the old watermark.
            settings.markSessionRead("one", "ses_same", 30, 31)
            assertEquals(SessionReadMarker(30, 31), settings.sessionReadMarkers("one").first()["ses_same"])
            settings.markSessionRead("one", "ses_invalid", 50, 3)
            assertFalse("ses_invalid" in settings.sessionReadMarkers("one").first())
        } finally { owner.cancelAndJoin() }
    }
}

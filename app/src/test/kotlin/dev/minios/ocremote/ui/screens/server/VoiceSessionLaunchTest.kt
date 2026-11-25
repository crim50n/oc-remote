package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceCodingIdentity
import dev.minios.ocremote.data.voice.VoiceCodingTarget
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.voiceRouteForRequest
import dev.minios.ocremote.ui.screens.chat.SessionMenuTarget
import dev.minios.ocremote.ui.screens.chat.voiceSessionLaunch
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import dev.minios.ocremote.data.voice.VoiceAudioLevels

class VoiceSessionLaunchTest {
    private val launch = VoiceSessionLaunch("server-a", "ses_same", "/repo/100% + ?&/日本語", "workspace-a", 7, 3,
        sessionCreatedAt = 10, sessionProjectId = "project-a")
    private val session = Session(launch.sessionId, projectId = "project-a", directory = launch.directory,
        workspaceId = launch.workspaceId, title = "Display only", time = Session.Time(10, 20), serverId = launch.serverId)

    @Test fun routeRoundTripContainsExactScopeAndEpochsButNoConnectionOrDisplayFields() {
        val route = Screen.Voice.createRoute(launch)
        val args = route.substringAfter('?').split('&').associate {
            val pair = it.split('=', limit = 2)
            pair[0] to URLDecoder.decode(pair[1], "UTF-8")
        }
        assertEquals(mapOf("serverId" to launch.serverId, "sessionId" to launch.sessionId,
            "directory" to launch.directory, "workspaceId" to launch.workspaceId,
            "configurationRevision" to "7", "locationRevision" to "3",
            "launchProcess" to launch.processIdentity, "sessionCreatedAt" to "10",
            "sessionProjectId" to "project-a"), args)
        assertFalse(route.contains("Display"))
        assertFalse(route.contains("username"))
        assertFalse(route.contains("password"))
        assertFalse(route.contains("serverUrl"))
        assertEquals("voice", Screen.Voice.createRoute())
        assertEquals("voice?settingsOnly=true", Screen.Voice.createSettingsRoute())
        assertEquals(route + "&settingsOnly=true", Screen.Voice.createSettingsRoute(launch))
        assertFalse(Screen.Voice.createRoute(launch).contains("settingsOnly"))
    }

    @Test fun sameImportedSessionIdOnAnotherServerCannotSupplyTheTargetOrItsTitle() {
        val other = session.copy(serverId = "server-b", title = "Wrong title", directory = "/wrong")
        assertSame(session, selectedVoiceSession(launch.serverId, launch.sessionId, listOf(other, session)))
        assertEquals(VoiceCodingProblem.DELETED,
            voiceLaunchProblem(launch, listOf(other), 7, 3))
        assertNull(voiceLaunchProblem(launch, listOf(other, session), 7, 3))
    }

    @Test fun setupHandoffRetainsExactLaunchAndReturnsToReadyWithoutAudioOrAnotherOptIn() {
        val setup = VoiceSetupState(launch = launch, editing = true, preferencesLoaded = true, preferredModel = "gpt-live")
        val state = VoiceUiState(loaded = true, credentialReady = true, selected = "gpt-live", executionRequested = true,
            models = listOf(VoiceModel("gpt-live", "fixture", listOf("webrtc"), true)))
        assertTrue(voiceShowsSetup(setup, state, attempted = false))
        val resumed = setup.copy(editing = false)
        assertFalse(voiceShowsSetup(resumed, state, attempted = false))
        assertSame(launch, resumed.launch)
        assertEquals(10L, resumed.launch?.sessionCreatedAt)
        assertEquals("project-a", resumed.launch?.sessionProjectId)
        assertTrue(state.executionRequested)
        assertFalse(state.visible)
        assertEquals(VoicePhase.IDLE, state.phase) // Setup/resume alone never starts a call.
        assertFalse(voiceShowsSetup(resumed.copy(launch = null), state, attempted = true))
    }

    @Test fun configuredGlobalAssistantOpensCallPanelButIncompleteSetupStillOpensSettings() {
        val setup = VoiceSetupState(preferencesLoaded = true, preferredModel = "gpt-live")
        val state = VoiceUiState(loaded = true, credentialReady = true, selected = "gpt-live",
            models = listOf(VoiceModel("gpt-live", "fixture", listOf("webrtc"), true)))
        assertFalse(voiceShowsSetup(setup, state, attempted = false))
        assertTrue(voiceShowsSetup(setup.copy(preferredModel = null), state, attempted = false))
        assertTrue(voiceShowsSetup(setup, state.copy(credentialReady = false), attempted = false))
    }

    @Test fun shortcutReopensTheRetainedAssistantInsteadOfChangingItsTarget() {
        val presentation = VoiceInAppPresentation(
            MutableStateFlow(VoiceUiState()),
            MutableStateFlow(VoiceAudioLevels()),
            VoiceOrbPlacement(),
        )
        val retained = VoiceIdleInAppPresentation("retained", launch, presentation)
        assertEquals(Screen.Voice.createRoute(launch), voiceRouteForRequest(null, idle = retained))
        assertEquals(Screen.Voice.createSettingsRoute(launch),
            voiceRouteForRequest(null, launch.copy(sessionId = "different"), settingsOnly = true, idle = retained))
        assertEquals(Screen.Voice.createRoute(), voiceRouteForRequest(null, launch, idle = retained.copy(launch = null)))
    }

    @Test fun missingArchivedMovedAndConfigurationAbaRetireTargetWithoutAutomaticRecovery() {
        for (changed in listOf(
            emptyList(),
            listOf(session.copy(time = session.time.copy(archived = 30))),
            listOf(session.copy(directory = "/moved")),
            listOf(session.copy(workspaceId = "other-workspace")),
        )) {
            val guard = VoiceSessionGuard(launch)
            assertNull(guard.check(listOf(session), 7, 3))
            assertNotNull(guard.check(changed, 7, 3))
            assertNotNull(guard.check(listOf(session), 7, 3)) // No silent return/retarget.
        }
        for ((configuration, location) in listOf(9L to 3L, 7L to 5L)) {
            val guard = VoiceSessionGuard(launch)
            assertEquals(VoiceCodingProblem.CHANGED, guard.check(listOf(session), configuration, location))
            assertEquals(VoiceCodingProblem.CHANGED, guard.check(listOf(session), 7, 3))
        }
        assertEquals(VoiceCodingProblem.CHANGED,
            voiceLaunchProblem(launch.copy(processIdentity = "previous-process"), listOf(session), 7, 3))
    }

    @Test fun replacementIdentityIsNotTheSameSessionEvenWithSameIdAndDirectory() {
        val guard = VoiceSessionGuard(launch)
        assertNull(guard.check(listOf(session), 7, 3))
        assertEquals(VoiceCodingProblem.CHANGED,
            guard.check(listOf(session.copy(time = Session.Time(100, 101))), 7, 3))
    }

    @Test fun replacementBeforeFirstObservationCannotBecomeTheOriginalIdentity() {
        for (replacement in listOf(
            session.copy(time = Session.Time(100, 101)),
            session.copy(projectId = "replacement-project"),
            session.copy(projectId = "replacement-project", time = Session.Time(100, 101)),
        )) {
            val guard = VoiceSessionGuard(launch)
            assertEquals(VoiceCodingProblem.CHANGED, guard.check(listOf(replacement), 7, 3))
            assertEquals(VoiceCodingProblem.CHANGED, guard.check(listOf(session), 7, 3))
        }
    }

    @Test fun staleCachedOriginalCannotAuthorizeAnAuthoritativeReplacementWithSameIdAndDirectory() {
        for (replacement in listOf(
            selected(created = 100),
            selected(projectId = "replacement-project"),
            selected(created = 100, projectId = "replacement-project"),
        )) {
            val guard = VoiceSessionGuard(launch)
            assertNull(guard.check(listOf(session), 7, 3))
            assertEquals(VoiceCodingProblem.CHANGED, guard.checkSelected(replacement))
            assertEquals(VoiceCodingProblem.CHANGED, guard.checkSelected(selected()))
            assertEquals(VoiceCodingProblem.CHANGED, guard.check(listOf(session), 7, 3))
        }
    }

    @Test fun titleAndUpdateTimeAreDisplayOnlyAndDoNotChangeOriginalIdentity() {
        val guard = VoiceSessionGuard(launch)
        assertNull(guard.check(listOf(session.copy(title = "Renamed", time = session.time.copy(updated = 500))), 7, 3))
        assertNull(guard.checkSelected(selected()))
        assertNull(guard.check(listOf(session.copy(title = "Renamed again")), 7, 3))
    }

    @Test fun missingOriginalIdentityCannotBeAdoptedFromCacheOrAuthoritativeSelection() {
        for (incomplete in listOf(
            launch.copy(sessionCreatedAt = null),
            launch.copy(sessionCreatedAt = -1),
            launch.copy(sessionProjectId = null),
            launch.copy(sessionProjectId = ""),
        )) {
            val guard = VoiceSessionGuard(incomplete)
            assertEquals(VoiceCodingProblem.CHANGED, guard.check(listOf(session), 7, 3))
            assertEquals(VoiceCodingProblem.CHANGED, guard.checkSelected(selected()))
        }
    }

    @Test fun menuCaptureAndSetupRetainCreationProjectIdentityWithoutAdoptingLaterValues() {
        val menu = SessionMenuTarget(ServerConnection("https://scope.invalid", null), 7, 1,
            launch.sessionId, launch.directory, launch.workspaceId, 3, 0, null, true,
            sessionCreatedAt = 10, sessionProjectId = "project-a")
        val captured = menu.voiceSessionLaunch(launch.serverId, launch.sessionId)
        val setup = VoiceSetupState(launch = captured, editing = true).copy(editing = false)
        assertEquals(launch, setup.launch)
        val laterMenu = menu.copy(sessionCreatedAt = 100, sessionProjectId = "replacement-project")
        assertNotEquals(laterMenu.voiceSessionLaunch(launch.serverId, launch.sessionId), setup.launch)
        assertNull(VoiceSessionGuard(requireNotNull(setup.launch)).checkSelected(selected()))

        val missing = menu.copy(sessionCreatedAt = null, sessionProjectId = null)
            .voiceSessionLaunch(launch.serverId, launch.sessionId)
        assertEquals(VoiceCodingProblem.CHANGED, VoiceSessionGuard(requireNotNull(missing)).checkSelected(selected()))
    }

    private fun selected(created: Long = 10, projectId: String = "project-a") = VoiceCodingTarget(
        launch.serverId, ServerConnection("https://scope.invalid", null),
        ServerConnectionSnapshot(true, true, launch.configurationRevision, 1), launch.sessionId,
        VoiceCodingIdentity(launch.directory, projectId, created, null, null),
    )

}

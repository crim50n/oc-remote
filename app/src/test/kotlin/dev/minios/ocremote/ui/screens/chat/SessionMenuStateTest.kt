package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.ApiFeature
import dev.minios.ocremote.domain.model.FeatureAvailability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SessionMenuStateTest {
    private fun target(protocol: ServerProtocol? = ServerProtocol.V2, connected: Boolean = true) = SessionMenuTarget(
        ServerConnection("https://menu.example", "Bearer fixture"), 1, 1, "session", "/repo", null, 0, 0, protocol, connected)

    private suspend fun SessionMenuState.idle() = withTimeout(5000) { state.first { !it.refreshing } }

    @Test fun v1IsUnsupportedWithoutProbingAndV2DoesNotImplyAvailability() = runBlocking {
        var current = target(ServerProtocol.V1)
        var calls = 0
        val menu = SessionMenuState(this, { current }, { true }) { _, _ -> calls++; FeatureAvailability.AVAILABLE }
        assertEquals(FeatureAvailability.UNSUPPORTED, menu.state.value.schedules)
        menu.refresh()
        assertEquals(0, calls)
        current = current.copy(protocol = ServerProtocol.V2, connectionRevision = 2)
        menu.contextChanged()
        assertEquals(FeatureAvailability.UNKNOWN, menu.state.value.schedules)
        assertFalse(menu.canOpen(ApiFeature.SCHEDULES))
        repeat(20) { menu.contextChanged() }
        assertEquals(0, calls)
        menu.refresh()
        menu.idle()
        assertEquals(2, calls)
        assertTrue(menu.canOpen(ApiFeature.SCHEDULES))
        repeat(20) { menu.contextChanged() }
        assertEquals(2, calls) // Menu reopen/observation does not refresh even after the API TTL.
    }

    @Test fun offlineRefreshDoesNotProbeOrTurnOutageIntoDisabled() = runBlocking {
        var current = target(connected = false)
        var calls = 0
        val menu = SessionMenuState(this, { current }, { true }) { _, _ -> calls++; FeatureAvailability.AVAILABLE }
        menu.refresh()
        assertEquals(0, calls)
        assertEquals(FeatureAvailability.NETWORK_UNAVAILABLE, menu.state.value.artifacts)
        current = current.copy(connected = true, connectionRevision = 2)
        menu.contextChanged()
        assertEquals(FeatureAvailability.UNKNOWN, menu.state.value.artifacts)
        menu.refresh(); menu.idle()
        current = current.copy(connected = false, connectionRevision = 3)
        assertFalse(menu.canOpen(ApiFeature.ARTIFACTS)) // Guards stale rendered callbacks synchronously.
        assertEquals(FeatureAvailability.NETWORK_UNAVAILABLE, menu.state.value.artifacts)
    }

    @Test fun disabledUnknownAndFailuresRemainDistinctAndNeverOpenUnavailableTools() = runBlocking {
        var value = FeatureAvailability.DISABLED
        val menu = SessionMenuState(this, { target() }, { true }) { _, _ -> value }
        for (availability in FeatureAvailability.entries) {
            value = availability
            menu.refresh(); menu.idle()
            assertEquals(availability, menu.state.value.schedules)
            assertEquals(availability == FeatureAvailability.AVAILABLE, menu.canOpen(ApiFeature.SCHEDULES))
            val actions = sessionMenuActions(SessionMenuSection.ACTIVITY, true, false, true, false, menu.state.value, true)
            assertEquals(availability == FeatureAvailability.AVAILABLE, SessionMenuAction.SCHEDULES in actions)
            assertEquals(availability == FeatureAvailability.AVAILABLE, SessionMenuAction.ARTIFACTS in actions)
            assertTrue(SessionMenuAction.CAPABILITIES in actions)
        }
    }

    @Test fun featuresAreIndependentAndConfirmedAvailabilityInvalidatesOnSessionMove() = runBlocking {
        var current = target()
        var calls = 0
        val menu = SessionMenuState(this, { current }, { true }) { captured, feature ->
            assertEquals(current.directory, captured.directory)
            calls++
            if (feature == ApiFeature.SCHEDULES) FeatureAvailability.DISABLED else FeatureAvailability.AVAILABLE
        }
        menu.refresh(); menu.idle()
        assertFalse(menu.canOpen(ApiFeature.SCHEDULES))
        assertTrue(menu.canOpen(ApiFeature.ARTIFACTS))
        current = current.copy(directory = "/moved", locationRevision = 1)
        assertFalse(menu.canOpen(ApiFeature.ARTIFACTS))
        assertEquals(FeatureAvailability.UNKNOWN, menu.state.value.artifacts)
        assertEquals(2, calls) // Invalidation itself is local.
        menu.refresh(); menu.idle()
        assertTrue(menu.canOpen(ApiFeature.ARTIFACTS))
        current = current.copy(configurationRevision = current.configurationRevision + 2)
        assertFalse(menu.canOpen(ApiFeature.ARTIFACTS))
        assertEquals(FeatureAvailability.UNKNOWN, menu.state.value.artifacts)
        assertEquals(4, calls)
    }

    @Test fun authPolicyNetworkAndUnclassifiedReadErrorsDoNotBecomeUnsupported() = runBlocking {
        var failure: Exception = OpenCodeHttpException(401)
        val menu = SessionMenuState(this, { target() }, { true }) { _, _ -> throw failure }
        for ((error, expected) in listOf(
            OpenCodeHttpException(401) to FeatureAvailability.AUTHENTICATION_REQUIRED,
            OpenCodeHttpException(403) to FeatureAvailability.RESTRICTED,
            java.net.UnknownHostException() to FeatureAvailability.NETWORK_UNAVAILABLE,
            OpenCodeHttpException(503) to FeatureAvailability.SERVICE_UNAVAILABLE,
            IllegalStateException("Invalid document") to FeatureAvailability.UNKNOWN,
            OpenCodeHttpException(404) to FeatureAvailability.UNSUPPORTED,
        )) {
            failure = error
            menu.refresh(); menu.idle()
            assertEquals(expected, menu.state.value.schedules)
        }
    }

    @Test fun oneExplicitRefreshIsCoalescedAndCloseRejectsLateCompletion() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val owner = Job(coroutineContext[Job])
        val menu = SessionMenuState(CoroutineScope(coroutineContext + owner), { target() }, { true }) { _, _ ->
            calls++
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            FeatureAvailability.AVAILABLE
        }
        try {
            repeat(20) { menu.refresh() }
            withTimeout(5000) { entered.await() }
            val old = owner.children.single()
            menu.cancelRefresh()
            release.complete(Unit)
            withTimeout(5000) { old.join() }
            assertEquals(2, calls)
            assertFalse(menu.state.value.refreshing)
            assertEquals(FeatureAvailability.UNKNOWN, menu.state.value.schedules)
        } finally { release.complete(Unit); owner.cancel() }
    }

    @Test fun configABAAndLocationABARejectOldProbeEvenWithoutIntermediateCollection() = runBlocking {
        for (change in listOf<(SessionMenuTarget) -> SessionMenuTarget>(
            { it.copy(configurationRevision = it.configurationRevision + 2) },
            { it.copy(locationRevision = it.locationRevision + 2) },
            { it.copy(directory = "/moved") },
            { it.copy(workspaceId = "workspace") },
            { it.copy(connection = ServerConnection("https://other.example", null)) },
            { it.copy(connection = it.connection.copy(authHeader = "Bearer replacement")) },
            { it.copy(catalogRevision = it.catalogRevision + 1) },
            { it.copy(connectionRevision = it.connectionRevision + 2) },
        )) {
            var current = target()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val owner = Job(coroutineContext[Job])
            val menu = SessionMenuState(CoroutineScope(coroutineContext + owner), { current }, { true }) { _, _ ->
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                FeatureAvailability.AVAILABLE
            }
            try {
                menu.refresh()
                withTimeout(5000) { entered.await() }
                val old = owner.children.single()
                current = change(current)
                // No contextChanged: the publication check must independently reject the stale scope.
                release.complete(Unit)
                withTimeout(5000) { old.join() }
                assertEquals(current, menu.state.value.target)
                assertEquals(FeatureAvailability.UNKNOWN, menu.state.value.schedules)
                assertFalse(menu.canOpen(ApiFeature.SCHEDULES))
            } finally { release.complete(Unit); owner.cancel() }
        }
    }

    @Test fun oldProbeCannotOverwriteFreshDisabledResultOrClearNewProgress() = runBlocking {
        var current = target()
        val entered = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val enteredNew = CompletableDeferred<Unit>()
        val releaseNew = CompletableDeferred<Unit>()
        val owner = Job(coroutineContext[Job])
        val menu = SessionMenuState(CoroutineScope(coroutineContext + owner), { current }, { true }) { captured, _ ->
            if (captured.locationRevision == 0L) {
                entered.complete(Unit)
                withContext(NonCancellable) { releaseOld.await() }
                FeatureAvailability.AVAILABLE
            } else {
                enteredNew.complete(Unit)
                releaseNew.await()
                FeatureAvailability.DISABLED
            }
        }
        try {
            menu.refresh()
            withTimeout(5000) { entered.await() }
            val old = owner.children.single()
            current = current.copy(directory = "/moved", locationRevision = 1)
            menu.contextChanged(); menu.refresh()
            withTimeout(5000) { enteredNew.await() }
            releaseOld.complete(Unit)
            withTimeout(5000) { old.join() }
            assertTrue(menu.state.value.refreshing)
            releaseNew.complete(Unit)
            assertEquals(FeatureAvailability.DISABLED, menu.idle().schedules)
        } finally { releaseOld.complete(Unit); releaseNew.complete(Unit); owner.cancel() }
    }

    @Test fun unknownProtocolCannotProbeAndConfirmedProtocolCanPublishButInvalidConfigurationCannot() = runBlocking {
        var current: SessionMenuTarget? = target(protocol = null)
        var calls = 0
        val menu = SessionMenuState(this, { current }, { true }) { _, _ ->
            calls++
            FeatureAvailability.AVAILABLE
        }
        menu.refresh(); menu.idle()
        assertEquals(0, calls)
        current = current?.copy(protocol = ServerProtocol.V2)
        menu.refresh(); menu.idle()
        assertTrue(menu.canOpen(ApiFeature.ARTIFACTS))
        current = null
        menu.contextChanged()
        assertFalse(menu.canOpen(ApiFeature.ARTIFACTS))
        assertEquals(FeatureAvailability.UNKNOWN, menu.state.value.artifacts)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun deadlineTerminatesHungReadsWithoutRetrying() = runTest {
        var calls = 0
        val menu = SessionMenuState(this, { target() }, { true }) { _, _ ->
            calls++
            CompletableDeferred<Unit>().await()
            FeatureAvailability.AVAILABLE
        }
        menu.refresh()
        advanceUntilIdle()
        assertEquals(2, calls)
        assertFalse(menu.state.value.refreshing)
        assertEquals(FeatureAvailability.NETWORK_UNAVAILABLE, menu.state.value.schedules)
        assertEquals(FeatureAvailability.NETWORK_UNAVAILABLE, menu.state.value.artifacts)
    }

    @Test fun categorizedDropdownKeepsAllActionsDirectAndInOrderOnMobileAndDesktop() {
        assertEquals(listOf("MESSAGE", "WORKSPACE", "ACTIVITY", "SESSION", "DATA", "EXPERIMENTAL", "APP"),
            SessionMenuSection.entries.map { it.name })
        for (v2 in listOf(false, true)) {
            for (desktop in listOf(false, true)) {
                fun actions(section: SessionMenuSection) = sessionMenuActions(section, true, desktop, v2, v2,
                    SessionMenuCapabilities(schedules = FeatureAvailability.AVAILABLE, artifacts = FeatureAvailability.AVAILABLE), true)
                assertEquals(listOf(SessionMenuAction.COMPRESS_IMAGES) +
                    if (v2) listOf(SessionMenuAction.GENERATE_CONTEXT) else emptyList(), actions(SessionMenuSection.MESSAGE))
                assertEquals(listOf(SessionMenuAction.FILES, SessionMenuAction.TERMINAL, SessionMenuAction.MCP, SessionMenuAction.EXTENSIONS),
                    actions(SessionMenuSection.WORKSPACE))
                assertEquals((if (v2) listOf(SessionMenuAction.SCHEDULES, SessionMenuAction.ARTIFACTS) else emptyList()) +
                    (if (v2) listOf(SessionMenuAction.SESSION_DETAILS) else emptyList()) +
                    listOf(SessionMenuAction.BACKGROUND_WORK) +
                    listOf(SessionMenuAction.BACKGROUND, SessionMenuAction.CAPABILITIES), actions(SessionMenuSection.ACTIVITY))
                assertEquals(listOf(SessionMenuAction.NEW, SessionMenuAction.RENAME, SessionMenuAction.FORK,
                    SessionMenuAction.RELOAD, SessionMenuAction.COMPACT, SessionMenuAction.REVIEW,
                    SessionMenuAction.DELETE), actions(SessionMenuSection.SESSION))
                assertEquals(listOf(SessionMenuAction.COPY_ID,
                    SessionMenuAction.EXPORT, SessionMenuAction.WEB), actions(SessionMenuSection.DATA))
                assertEquals(listOf(SessionMenuAction.GUI_PROTOTYPE), actions(SessionMenuSection.EXPERIMENTAL))
                assertEquals(if (desktop) listOf(SessionMenuAction.FULL_WIDTH, SessionMenuAction.SERVERS,
                    SessionMenuAction.ADD_SERVER, SessionMenuAction.SETTINGS, SessionMenuAction.ABOUT) else emptyList(), actions(SessionMenuSection.APP))
                val all = SessionMenuSection.entries.flatMap(::actions)
                assertEquals(all.size, all.distinct().size)
                if (v2 && desktop) assertEquals(SessionMenuAction.entries.toSet(), all.toSet())
            }
        }
    }

    @Test fun mcpIsDirectOnPhoneAndDesktopForLoadedRootAndChildChatsWithoutAdditionalFeatures() {
        for (desktop in listOf(false, true)) for (root in listOf(false, true)) for (v2 in listOf(false, true)) {
            val actions = sessionMenuActions(
                SessionMenuSection.WORKSPACE, root, desktop, v2, v2,
                SessionMenuCapabilities(), additionalFeatures = false, mcpVisible = true,
            )
            assertTrue(SessionMenuAction.MCP in actions)
            if (!root) assertEquals(listOf(SessionMenuAction.MCP), actions)
        }
    }

    @Test fun childChatHasDeleteWithoutParentActionsAndUnloadedChatCannotDelete() {
        for (desktop in listOf(false, true)) {
            for (v2 in listOf(false, true)) {
                fun actions(loaded: Boolean) = sessionMenuActions(
                    SessionMenuSection.SESSION, false, desktop, v2, v2, SessionMenuCapabilities(),
                    deleteVisible = loaded,
                )
                assertEquals(listOf(SessionMenuAction.DELETE), actions(true))
                assertTrue(actions(false).isEmpty())
            }
        }
    }

    @Test fun unloadedSessionHasCopyAndDesktopAppActionsAndLoadedSessionHasOnlyDataActions() {
        for (desktop in listOf(false, true)) {
            val sections = SessionMenuSection.entries.associateWith {
                sessionMenuActions(it, false, desktop, true, true, SessionMenuCapabilities())
            }.filterValues { it.isNotEmpty() }
            assertEquals(if (desktop) setOf(SessionMenuSection.DATA, SessionMenuSection.APP)
                else setOf(SessionMenuSection.DATA), sections.keys)
        }
        assertEquals(listOf(SessionMenuAction.COPY_ID,
            SessionMenuAction.EXPORT, SessionMenuAction.WEB),
            sessionMenuActions(SessionMenuSection.DATA, true, false, true, true, SessionMenuCapabilities()))
    }

    @Test fun offlineGatesPreserveLocalNavigationAndPreferences() {
        val local = setOf(SessionMenuAction.COMPRESS_IMAGES, SessionMenuAction.TERMINAL,
            SessionMenuAction.FILES, SessionMenuAction.WEB, SessionMenuAction.FULL_WIDTH, SessionMenuAction.SETTINGS,
            SessionMenuAction.SERVERS, SessionMenuAction.ABOUT, SessionMenuAction.ADD_SERVER,
            SessionMenuAction.GUI_PROTOTYPE, SessionMenuAction.CAPABILITIES, SessionMenuAction.COPY_ID,
            SessionMenuAction.BACKGROUND_WORK)
        SessionMenuAction.entries.forEach { action ->
            assertEquals("Offline: $action", action in local, sessionMenuActionEnabled(action, false))
            assertTrue("Connected: $action", sessionMenuActionEnabled(action, true))
        }
    }
}

package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.testPhoneVoiceModels
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.PhoneVoiceKey
import dev.minios.ocremote.data.voice.PhoneVoiceKeyRead
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSetupSelectionTest {
    @Test fun disconnectedPhonePathUsesImplementedCatalogWebrtcAndNoBrokerCatalogOrCall() = runTest {
        var source = VoiceCredentialSource.SERVER_BROKER
        var revision = 1L
        var brokerReads = 0
        var calls = 0
        lateinit var oldReady: () -> Unit
        val controller = VoiceController(this, {
            if (source == VoiceCredentialSource.SERVER_BROKER) { brokerReads++; error("Disconnected broker") }
            phoneModels()
        }, { model, transport, _, _, _, ready, _ ->
            assertTrue(model.model in testPhoneVoiceModels)
            assertEquals("webrtc", transport)
            calls++; oldReady = ready; ready(); awaitCancellation()
        }, { source == VoiceCredentialSource.PHONE_OPENAI_KEY }, { revision })
        controller.open(); runCurrent()
        assertEquals(0, brokerReads)
        assertFalse(controller.state.value.canStart)
        source = VoiceCredentialSource.PHONE_OPENAI_KEY
        revision++
        controller.credentialSource(source)
        controller.environmentChanged(); controller.refresh(); runCurrent()
        assertEquals(testPhoneVoiceModels, controller.state.value.models.map { it.model }.toSet())
        assertFalse(controller.state.value.canStart) // Explicit key selection still required.
        controller.credentialReady(true)
        assertEquals(listOf("webrtc"), controller.state.value.transports)
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
        controller.mute()
        assertTrue(controller.state.value.muted)
        assertTrue(controller.microphoneMuted.value)
        source = VoiceCredentialSource.SERVER_BROKER
        revision++
        controller.credentialSource(source)
        controller.environmentChanged(); runCurrent()
        oldReady()
        assertEquals(1, calls)
        assertEquals(0, brokerReads)
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.muted)
        controller.close()
    }

    @Test fun choosingCodingModeWithNoExactTargetCannotStartOrFallBackToConversation() = runTest {
        var sends = 0
        val controller = VoiceController(this, { phoneModels() }, { _, _, _, _, _, _, _ -> sends++ }, { true }, { 1 })
        controller.open(); runCurrent()
        controller.executionMode(true)
        assertTrue(controller.state.value.executionRequested)
        assertFalse(controller.state.value.canStart)
        assertNull(controller.permissionRequest())
        assertEquals(0, sends)
        controller.executionMode(false)
        controller.credentialReady(true)
        assertTrue(controller.state.value.canStart)
        controller.close()
    }

    @Test fun replacingKeyInvalidatesTheOldPermissionGenerationBeforeAnyCall() = runTest {
        var revision = 1L
        var calls = 0
        val controller = VoiceController(this, { phoneModels() }, { _, _, _, _, _, ready, _ ->
            calls++; ready(); awaitCancellation()
        }, { true }, { revision })
        controller.credentialSource(VoiceCredentialSource.PHONE_OPENAI_KEY)
        controller.credentialReady(true)
        controller.open(); runCurrent()
        val oldPermission = controller.permissionRequest()!!
        // The key-owner invokes this same stop/revision boundary on Replace/Delete.
        controller.stop(); revision++
        controller.environmentChanged()
        controller.refresh(); runCurrent()
        controller.credentialReady(true)
        controller.permissionResult(oldPermission, true); runCurrent()
        assertEquals(0, calls)
        controller.permissionResult(controller.permissionRequest()!!, true); runCurrent()
        assertEquals(1, calls)
        controller.close(); runCurrent()
    }

    @Test fun sessionSelectionIsExactServerScopedAndNeverSubstitutesAnArchivedMissingOrDuplicateId() {
        fun session(server: String, directory: String, archived: Long? = null) =
            Session("ses_same", directory = directory, time = Session.Time(1, 2, archived = archived), serverId = server)
        val left = session("a", "/a")
        val right = session("b", "/b")
        assertSame(right, selectedVoiceSession("b", "ses_same", listOf(left, right)))
        assertNull(selectedVoiceSession("missing", "ses_same", listOf(left, right)))
        assertNull(selectedVoiceSession("b", "other", listOf(left, right)))
        assertNull(selectedVoiceSession("b", "ses_same", listOf(session("b", "/b", 3))))
        assertNull(selectedVoiceSession("b", "ses_same", listOf(right, right.copy(directory = "/other"))))
    }

    @Test fun restoredPhoneSourceAutoReadyEnablesDoneButNeverStartsOrChangesTarget() = runTest {
        val launch = VoiceSessionLaunch("server", "ses_session", "/repo", null, 1, 1,
            sessionCreatedAt = 1, sessionProjectId = "project")
        val setup = VoiceSetupState(launch = launch, preferencesLoaded = true, preferredModel = "gpt-live-1")
        var calls = 0
        val controller = VoiceController(this, { phoneModels() },
            { _, _, _, _, _, _, _ -> calls++ }, { true }, { 1 })
        controller.credentialSource(VoiceCredentialSource.PHONE_OPENAI_KEY, setup.preferredModel)
        val phone = VoicePhoneAccess(this, {
            PhoneVoiceKeyRead.Available(PhoneVoiceKey.fromUserInput("fixture-saved".toCharArray()))
        }, { fail("No implicit save") }, { fail("No implicit delete") }, {})
        val observing = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            phone.state.collect { controller.credentialReady(it.ready) }
        }
        controller.open()
        phone.inspect(useSaved = true)
        assertFalse(voiceCanFinishSetup(setup, controller.state.value, phone.state.value))
        runCurrent()
        assertTrue(voiceCanFinishSetup(setup, controller.state.value, phone.state.value))
        assertFalse(voiceShowsSetup(setup, controller.state.value, false))
        assertEquals("gpt-live-1", controller.state.value.selected)
        assertEquals("server", setup.launch?.serverId)
        assertEquals("ses_session", setup.launch?.sessionId)
        assertEquals(0, calls)
        phone.close(); controller.close(); observing.cancel()
    }

    @Test fun doneRequiresLoadedMatchingModelAndReadableKeyWithoutFallback() {
        val model = phoneModels().models.first { it.model == "gpt-live-1" }
        val setup = VoiceSetupState(launch = VoiceSessionLaunch("server", "ses_session", "/repo", null, 1, 1),
            preferencesLoaded = true, preferredModel = model.model)
        val state = VoiceUiState(loaded = true, selected = model.model, models = listOf(model),
            transport = "webrtc", credentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY,
            credentialReady = true)
        val ready = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)
        assertTrue(voiceCanFinishSetup(setup, state, ready))
        assertFalse(voiceCanFinishSetup(setup, state, ready.copy(busy = true)))
        assertFalse(voiceCanFinishSetup(setup, state, ready.copy(useSaved = false)))
        assertFalse(voiceCanFinishSetup(setup, state, ready.copy(saved = VoiceSavedKeyStatus.CORRUPT)))
        assertFalse(voiceCanFinishSetup(setup, state.copy(loaded = false), ready))
        assertFalse(voiceCanFinishSetup(setup, state.copy(selected = "gpt-realtime-2.1"), ready))
        assertFalse(voiceCanFinishSetup(setup, state.copy(credentialReady = false), ready))
        assertFalse(voiceCanFinishSetup(setup, state.copy(credentialSource = VoiceCredentialSource.SERVER_BROKER), ready))
        assertFalse(voiceCanFinishSetup(VoiceSetupState(preferencesLoaded = true), VoiceUiState(), VoicePhoneAccessState()))
    }
}

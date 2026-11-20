package dev.minios.ocremote.voice

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.screens.server.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Production controls with local state only. No account, provider, server, microphone or transport calls. */
@RunWith(AndroidJUnit4::class)
class VoiceScopeSetupUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val launch = VoiceSessionLaunch("original", "ses_original", "/original", null, 1, 1,
        sessionCreatedAt = 1, sessionProjectId = "project")
    private val model = VoiceModel("gpt-live", "fixture", listOf("webrtc"), true)
    private val voice = VoiceUiState(loaded = true, selected = model.model, models = listOf(model), transport = "webrtc")
    private val saved = listOf(VoiceScopeServer("original", "Original server", true),
        VoiceScopeServer("other", "Other server", true))
    private fun label(id: Int) = compose.activity.getString(id)
    private fun field(text: String) = compose.onNode(hasText(text) and hasClickAction())
    private fun choice(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag("voiceSettingsDialog")))

    private fun show(setup: MutableState<VoiceSetupState>, chosen: MutableList<VoiceAssistantScope> = mutableListOf()) {
        compose.setContent { MaterialTheme {
            VoiceSetupSurface(voice, setup.value, VoicePhoneAccessState(), true,
                onClose = {}, onSource = {}, onModel = {}, onRefresh = {},
                onKey = { it.fill('\u0000') }, onDeleteKey = {}, onDone = {},
                onScope = { value ->
                    chosen += value
                    setup.value = setup.value.copy(scope = value,
                        scopeServerId = if (value == VoiceAssistantScope.SESSION) launch.serverId else setup.value.scopeServerId,
                        scopeDirectory = if (value == VoiceAssistantScope.SESSION) launch.directory else setup.value.scopeDirectory)
                },
                onScopeServer = { id -> setup.value = setup.value.copy(scopeServerId = id, scopeDirectory = null,
                    mediaServerName = saved.single { it.id == id }.name,
                    availableProjects = listOf(VoiceScopeProject("/chosen-project", "Chosen project"))) },
                onScopeDirectory = { setup.value = setup.value.copy(scopeDirectory = it) },
                onReasoning = { setup.value = setup.value.copy(reasoning = it) })
        } }
    }

    @Test fun sessionEntryExposesAllThreeScopesAndReturningToSessionKeepsItsOriginalIdentity() {
        val originalChoice = VoiceReasoningSelection(source = VoiceReasoningSource.PHONE_RESPONSES,
            phoneModel = "remembered-text-model")
        val setup = mutableStateOf(VoiceSetupState(launch = launch, preferencesLoaded = true,
            availableServers = saved, reasoning = originalChoice, mediaServerName = "Original server"))
        val chosen = mutableListOf<VoiceAssistantScope>()
        show(setup, chosen)
        field(label(R.string.voice_scope_session)).performScrollTo().performClick()
        choice(label(R.string.voice_scope_session)).assertIsSelected()
        choice(label(R.string.voice_scope_application)).performClick()
        field(label(R.string.voice_scope_application)).performScrollTo().performClick()
        choice(label(R.string.voice_scope_server)).performClick()
        field("Original server").performScrollTo().performClick()
        choice("Other server").performClick()
        compose.runOnIdle {
            assertEquals("other", setup.value.scopeServerId)
            assertEquals(originalChoice, setup.value.reasoning)
            assertEquals(launch, setup.value.launch)
        }
        field(label(R.string.voice_scope_server)).performScrollTo().performClick()
        choice(label(R.string.voice_scope_session)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(VoiceAssistantScope.APPLICATION, VoiceAssistantScope.SERVER, VoiceAssistantScope.SESSION), chosen)
            assertEquals("original", setup.value.scopeServerId)
            assertEquals("/original", setup.value.scopeDirectory)
            assertEquals(originalChoice, setup.value.reasoning)
        }
    }

    @Test fun globalEntryCannotBorrowSessionAndServerProjectRequireExplicitChoices() {
        val originalChoice = VoiceReasoningSelection(source = VoiceReasoningSource.SERVER_MODEL,
            serverProvider = "remembered-provider", serverModel = "remembered-model")
        val setup = mutableStateOf(VoiceSetupState(preferencesLoaded = true, availableServers = saved,
            reasoning = originalChoice))
        show(setup)
        compose.onNodeWithText(label(R.string.voice_setup_done)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.voice_scope_phone_required)).performScrollTo().assertIsDisplayed()
        field(label(R.string.voice_reasoning_choose_source)).performScrollTo().performClick()
        choice(label(R.string.voice_reasoning_server)).assertDoesNotExist()
        choice(label(R.string.close)).performClick()
        compose.runOnIdle { assertEquals(originalChoice, setup.value.reasoning); assertNull(setup.value.launch) }
        field(label(R.string.voice_scope_application)).performScrollTo().performClick()
        choice(label(R.string.voice_scope_session)).assertDoesNotExist()
        choice(label(R.string.voice_scope_server)).performClick()
        field(label(R.string.voice_scope_server_select)).performScrollTo().performClick()
        choice("Other server").performClick()
        compose.runOnIdle {
            assertEquals("other", setup.value.scopeServerId)
            assertNull(setup.value.scopeDirectory)
            assertEquals(originalChoice, setup.value.reasoning)
        }
        field(label(R.string.voice_scope_project_select)).performScrollTo().performClick()
        choice("Chosen project").performClick()
        compose.runOnIdle {
            assertEquals("/chosen-project", setup.value.scopeDirectory)
            assertNull(setup.value.launch)
            assertEquals(VoiceAssistantScope.SERVER, setup.value.scope)
        }
    }

    @Test fun globalUnselectedReasonerStaysUnselectedUntilItsOwnSourceIsChosen() {
        val setup = mutableStateOf(VoiceSetupState(preferencesLoaded = true, availableServers = saved))
        show(setup)
        compose.onNodeWithText(label(R.string.voice_setup_done)).assertIsNotEnabled()
        field(label(R.string.voice_reasoning_choose_source)).performScrollTo().performClick()
        choice(label(R.string.voice_reasoning_server)).assertDoesNotExist()
        choice(label(R.string.voice_reasoning_phone)).performClick()
        compose.runOnIdle {
            assertEquals(VoiceReasoningSource.PHONE_RESPONSES, setup.value.reasoning.source)
            assertEquals("", setup.value.reasoning.phoneModel)
            assertEquals(VoiceAssistantScope.APPLICATION, setup.value.scope)
            assertNull(setup.value.launch)
            assertNull(setup.value.scopeServerId)
        }
        compose.onNodeWithText(label(R.string.voice_setup_done)).assertIsNotEnabled()
    }
}

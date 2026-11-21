package dev.minios.ocremote.voice

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.screens.server.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Production setup; no account, server, microphone or transport calls. */
@RunWith(AndroidJUnit4::class)
class VoiceScopeSetupUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val launch = VoiceSessionLaunch("original", "ses_original", "/original", null, 1, 1,
        sessionCreatedAt = 1, sessionProjectId = "project")
    private val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
    private val voice = VoiceUiState(loaded = true, selected = model.model, models = listOf(model),
        credentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY, credentialReady = true)
    private val ready = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)
    private fun label(id: Int) = compose.activity.getString(id)

    private fun show(setup: VoiceSetupState, phone: VoicePhoneAccessState = ready, done: () -> Unit = {}) {
        compose.setContent { MaterialTheme {
            VoiceSetupSurface(voice, setup, phone,
                onClose = {}, onModel = {}, onRefresh = {},
                onKey = { it.fill('\u0000') }, onDeleteKey = {}, onDone = done,
                modifier = Modifier.width(360.dp).height(560.dp))
        } }
    }

    private fun assertNoScopeOrServerSource() {
        for (id in listOf(R.string.voice_scope_label, R.string.voice_scope_application,
            R.string.voice_scope_server, R.string.voice_scope_session, R.string.voice_scope_server_select,
            R.string.voice_source_server, R.string.voice_reasoning_choose_source)) {
            compose.onNodeWithText(label(id)).assertDoesNotExist()
        }
    }

    @Test fun sessionEntryPreservesContextWithoutScopeOrCredentialSourceMenus() {
        val setup = VoiceSetupState(launch = launch, sessionTitle = "Original conversation",
            preferencesLoaded = true, preferredModel = model.model)
        var done = 0
        show(setup, done = { done++ })
        compose.onNodeWithText("Original conversation").assertIsDisplayed()
        assertNoScopeOrServerSource()
        compose.onNodeWithText(label(R.string.voice_setup_done)).assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, done)
            assertSame(launch, setup.launch)
            assertTrue(voiceSetupGrant().allowsSession("other", "ses_other"))
        }
    }

    @Test fun globalSetupFinishesWithOneApiKeyAndNoServerOrTextAccount() {
        val setup = VoiceSetupState(preferencesLoaded = true, preferredModel = model.model,
            subscription = PhoneSubscriptionState(busy = true, loadingModels = true))
        var done = 0
        show(setup, done = { done++ })
        assertNoScopeOrServerSource()
        compose.onNodeWithText(label(R.string.voice_setup_done)).assertIsEnabled().performClick()
        compose.onNodeWithText(label(R.string.voice_saved_selected)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.voice_subscription_continue)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.settings_show_voice_backend_answers)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, done); assertNull(setup.launch) }
    }

    @Test fun setupCannotUseServerCredentialsInPlaceOfTheApiKey() {
        show(VoiceSetupState(launch = launch, preferencesLoaded = true, preferredModel = model.model),
            phone = VoicePhoneAccessState())
        assertNoScopeOrServerSource()
        compose.onNodeWithText(label(R.string.voice_setup_done)).assertIsNotEnabled()
    }
}

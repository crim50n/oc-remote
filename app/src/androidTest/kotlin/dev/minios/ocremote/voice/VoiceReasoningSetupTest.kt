package dev.minios.ocremote.voice

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
import dev.minios.ocremote.data.voice.VoiceReasoningSource
import dev.minios.ocremote.ui.screens.server.VoicePhoneAccessState
import dev.minios.ocremote.ui.screens.server.VoiceReasoningModel
import dev.minios.ocremote.ui.screens.server.VoiceReasoningModels
import dev.minios.ocremote.ui.screens.server.VoiceReasoningSetup
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real setup/picker UI with a fixed catalog. No server, credential, audio or provider call. */
@RunWith(AndroidJUnit4::class)
class VoiceReasoningSetupTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val provider = ProviderInfo("source/account", "Personal provider", models = mapOf(
        "route-alias" to ProviderModel("route-alias", "source/account", "Friendly Luna"),
        "other-model" to ProviderModel("other-model", "source/account", "Other model"),
    ))
    private val models = VoiceReasoningModels(listOf(provider),
        VoiceReasoningModel("source/account", "route-alias", "Personal provider", "Friendly Luna", "high"), loaded = true)
    private fun label(id: Int) = compose.activity.getString(id)

    @Test fun serverPickerSearchesDisplayNamesAndPreservesExactIdsWithoutManualFields() {
        val selection = mutableStateOf(VoiceReasoningSelection(VoiceReasoningSource.SERVER_MODEL))
        compose.setContent { MaterialTheme {
            VoiceReasoningSetup(selection.value, VoicePhoneAccessState(), models, true,
                { selection.value = it }, { input -> input.fill('\u0000') }, {}, {})
        } }
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText(label(R.string.voice_reasoning_choose_model)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Friendly")
        compose.onNodeWithText("Friendly Luna").performClick()
        compose.runOnIdle {
            assertEquals("source/account", selection.value.serverProvider)
            assertEquals("route-alias", selection.value.serverModel)
        }
        compose.onNodeWithText("Friendly Luna").assertIsDisplayed()
        compose.onNodeWithText("Personal provider").assertIsDisplayed() // IDs stay in picker, not duplicated below it.
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test fun missingChoiceNeverInheritsTheSessionModel() {
        compose.setContent { MaterialTheme {
            VoiceReasoningSetup(VoiceReasoningSelection(), VoicePhoneAccessState(), models, true,
                {}, { input -> input.fill('\u0000') }, {}, {})
        } }
        compose.onNodeWithText("Friendly Luna").assertDoesNotExist()
        compose.onNodeWithText("Personal provider · high").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.voice_reasoning_choose_source)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.voice_reasoning_choose_model)).assertDoesNotExist()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test fun missingKeyNeverShowsOrEnablesOldPhoneModelChoices() {
        val selection = VoiceReasoningSelection(VoiceReasoningSource.PHONE_RESPONSES,
            phoneModel = "route-alias")
        // Simulate a stale server catalog still present while changing to phone credentials.
        compose.setContent { MaterialTheme {
            VoiceReasoningSetup(selection,
                VoicePhoneAccessState(saved = dev.minios.ocremote.ui.screens.server.VoiceSavedKeyStatus.MISSING),
                models, true, {}, { input -> input.fill('\u0000') }, {}, {})
        } }
        compose.onNodeWithText(label(R.string.voice_reasoning_choose_model)).assertIsNotEnabled()
        compose.onNodeWithText("Friendly Luna").assertDoesNotExist()
        compose.onNodeWithText("Other model").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.voice_saved_missing)).assertIsDisplayed()
    }

    @Test fun phoneModelPickerRetainsSeparateServerChoiceAndLabelsAccessUnverified() {
        val selection = mutableStateOf(VoiceReasoningSelection(VoiceReasoningSource.PHONE_RESPONSES,
            serverProvider = "source/account", serverModel = "route-alias"))
        compose.setContent { MaterialTheme {
            VoiceReasoningSetup(selection.value, VoicePhoneAccessState(
                saved = dev.minios.ocremote.ui.screens.server.VoiceSavedKeyStatus.AVAILABLE, useSaved = true),
                VoiceReasoningModels(dev.minios.ocremote.ui.screens.server.phoneReasoningProviders(
                    listOf(dev.minios.ocremote.data.voice.PhoneDiscoveredModel("model-available", "Available model", "chat")),
                    "https://api.openai.com/v1"), loaded = true),
                true, { selection.value = it }, { input -> input.fill('\u0000') }, {}, {})
        } }
        compose.onNodeWithText(label(R.string.voice_reasoning_choose_model)).performClick()
        compose.onNodeWithText("Available model").performClick()
        compose.runOnIdle {
            assertEquals("model-available", selection.value.phoneModel)
            assertEquals("source/account", selection.value.serverProvider)
            assertEquals("route-alias", selection.value.serverModel)
        }
        compose.onNodeWithText(label(R.string.voice_saved_selected)).assertIsDisplayed()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test fun directSubscriptionSignInIsExplicitAndCannotSwitchExistingSourceModelOrAccount() {
        val original = VoiceReasoningSelection(VoiceReasoningSource.PHONE_SUBSCRIPTION,
            serverProvider = "source/account", serverModel = "route-alias", phoneModel = "gpt-4.1")
        val selection = mutableStateOf(original)
        var signIns = 0
        compose.setContent { MaterialTheme {
            VoiceReasoningSetup(selection.value, VoicePhoneAccessState(), models, true,
                { selection.value = it }, { input -> input.fill('\u0000') }, {}, {},
                onSignIn = { signIns++ })
        } }
        compose.onNodeWithText(label(R.string.voice_subscription_continue)).performClick()
        compose.runOnIdle { assertEquals(1, signIns); assertEquals(original, selection.value) }
        compose.onNodeWithText(label(R.string.voice_subscription_hint)).assertIsDisplayed()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test fun directSubscriptionModelPickerUsesAccountDisplayNameAndKeepsExactSlugAndOtherChoices() {
        val selection = mutableStateOf(VoiceReasoningSelection(VoiceReasoningSource.PHONE_SUBSCRIPTION,
            serverProvider = "source/account", serverModel = "route-alias", phoneModel = "gpt-4.1",
            subscriptionAccount = "chosen"))
        val subscription = dev.minios.ocremote.data.voice.PhoneSubscriptionState(
            accounts = listOf(dev.minios.ocremote.data.voice.PhoneSubscriptionAccountLabel("chosen", "Account · one", true, true)),
            catalogAccount = "chosen", models = listOf(
                dev.minios.ocremote.data.voice.PhoneSubscriptionModel("account-slug", "Entitled model")))
        compose.setContent { MaterialTheme {
            VoiceReasoningSetup(selection.value, VoicePhoneAccessState(), models, true,
                { selection.value = it }, { input -> input.fill('\u0000') }, {}, {}, subscription = subscription)
        } }
        compose.onNodeWithText(label(R.string.voice_reasoning_choose_model)).performClick()
        compose.onNodeWithText("Entitled model").performClick()
        compose.runOnIdle {
            assertEquals("account-slug", selection.value.subscriptionModel)
            assertEquals("chosen", selection.value.subscriptionAccount)
            assertEquals("route-alias", selection.value.serverModel)
            assertEquals("gpt-4.1", selection.value.phoneModel)
        }
    }

}

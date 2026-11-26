package dev.minios.ocremote.voice

import android.graphics.Bitmap
import java.io.File
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import android.content.res.Configuration
import java.util.Locale
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.screens.server.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class VoiceSettingsRevisionTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = context.getString(id)
    private fun capture(name: String) {
        val roots = compose.onAllNodes(isRoot())
        val image = roots[roots.fetchSemanticsNodes().lastIndex].captureToImage().asAndroidBitmap()
        val folder = File(context.cacheDir, "voice-settings-verification").also { it.mkdirs() }
        File(folder, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun account(id: String) = PhoneSubscriptionAccountLabel(id, "Account $id", true, true)
    private val first = VoiceReasoningSelection(source = VoiceReasoningSource.PHONE_SUBSCRIPTION,
        subscriptionAccount = "a", subscriptionModels = mapOf("a" to "model-a", "b" to "model-b"))
    private fun subscription() = PhoneSubscriptionState(accounts = listOf(account("a"), account("b")),
        catalogAccount = "a", models = listOf(PhoneSubscriptionModel("model-a", "Model A")))

    @Test fun connectedAccountHasOneModelPickerAndNoRedundantLoginButton() {
        var signIns = 0
        compose.setContent { MaterialTheme { Column {
            VoiceSubscriptionSetup(first, subscription(), true, {}, { signIns++ }, {}, {}, {}, {})
        } } }
        compose.onNodeWithText("Account a").assertIsDisplayed()
        compose.onNodeWithText("Model A").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_subscription_continue)).assertDoesNotExist()
        compose.onAllNodesWithText(text(R.string.voice_subscription_using_plan)).assertCountEquals(1)
        compose.runOnIdle { assertEquals(0, signIns) }
    }
    @Test fun staleAccountCatalogIsNotDisplayedAndOpenPickerCannotSelectAnotherAccountsModel() {
        val selection = mutableStateOf(first)
        val status = mutableStateOf(subscription())
        var selections = 0
        compose.setContent { MaterialTheme { Column {
            VoiceSubscriptionSetup(selection.value, status.value, true, { selection.value = it; selections++ }, {}, {}, {}, {}, {})
        } } }
        compose.onNodeWithText("Model A").performClick()
        compose.onNodeWithText(text(R.string.voice_reasoning_choose_model)).assertIsDisplayed()
        compose.runOnIdle { selection.value = first.copy(subscriptionAccount = "b") }
        compose.onNodeWithText(text(R.string.close)).assertDoesNotExist()
        compose.onNodeWithText("Model A").assertDoesNotExist()
        compose.onNodeWithText("model-b").assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.voice_reasoning_model_unavailable)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
    }
    @Test fun deletedKeyDialogCannotFollowTheUserToAnotherEndpoint() {
        val selection = mutableStateOf(VoiceReasoningSelection(source = VoiceReasoningSource.PHONE_RESPONSES, phoneModel = "gpt-6-luna"))
        var deletes = 0
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            VoiceReasoningSetup(selection.value, VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true),
                VoiceReasoningModels(), true, { selection.value = it }, { input -> input.fill('\u0000') }, { deletes++ }, {})
        } } }
        compose.onNodeWithText(text(R.string.voice_delete_key)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.voice_reasoning_delete_key)).assertIsDisplayed()
        compose.runOnIdle { selection.value = selection.value.copy(phoneEndpoint = "https://other.example/v1") }
        compose.onNodeWithText(text(R.string.voice_reasoning_delete_key)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.delete)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, deletes) }
    }
    @Test fun proxyEditorValidatesBeforeSaveAndStoresOnlyExplicitSubmission() {
        var saved: VoiceProxyConfiguration? = null
        compose.setContent { MaterialTheme { Column {
            VoiceProxySettings(VoiceProxyStatus(loaded = true), true,
                { VoiceProxyConfiguration(true, "http://proxy.example:3128") }, { saved = it; true })
        } } }
        compose.onNodeWithText(text(R.string.voice_proxy_system)).performClick()
        compose.waitUntil { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
        val url = compose.onAllNodes(hasSetTextAction())[0]
        url.performTextReplacement("https://unsupported.example")
        compose.onNodeWithText(text(R.string.server_save)).assertIsNotEnabled()
        compose.runOnIdle { assertNull(saved) }
        url.performTextReplacement("http://proxy.example:3128")
        compose.onNodeWithText(text(R.string.server_save)).assertIsEnabled().performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("http://proxy.example:3128", saved?.url); assertTrue(saved?.enabled == true) }
    }
    @Test fun voiceKeyAndAnswerDisplaySettingsNeedNoIndependentTextBackend() {
        val launch = VoiceSessionLaunch("server", "ses_session", "/repo", null, 1, 1)
        val state = VoiceUiState(loaded = true, selected = "gpt-live-1", credentialReady = true,
            models = listOf(VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)),
            credentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY)
        val setup = VoiceSetupState(launch = launch, sessionTitle = "OC Remote", preferredModel = "gpt-live-1",
            preferencesLoaded = true, reasoningLoaded = true, reasoning = first, subscription = subscription(), proxy = VoiceProxyStatus(loaded = true))
        compose.setContent { MaterialTheme(colorScheme = darkColorScheme()) {
            VoiceSetupSurface(state, setup, VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true),
                onClose = {}, onModel = {}, onRefresh = {}, onKey = { input -> input.fill('\u0000') },
                onDeleteKey = {}, onDone = {})
        } }
        compose.onNodeWithText(text(R.string.voice_setup_title)).assertIsDisplayed()
        capture("settings-voice.png")
        compose.onNodeWithText("Model A").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.voice_reasoning_choose_source)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.voice_subscription_continue)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.settings_show_voice_backend_answers)).performScrollTo().assertIsDisplayed()
        capture("settings-assistant.png")
        compose.onNodeWithText(text(R.string.voice_proxy_title)).performScrollTo().assertIsDisplayed()
        capture("settings-network.png")
        compose.onNodeWithText(text(R.string.voice_setup_done)).assertIsDisplayed().assertIsEnabled()
    }
    @Test fun signedOutAccountIsHiddenUntilExplicitReauthorizationAndDoesNotBecomeSelected() {
        var signedIn: String? = null
        var choices = 0
        val state = PhoneSubscriptionState(accounts = listOf(account("a").copy(signedIn = false, planEnabled = false)))
        compose.setContent { MaterialTheme { Column {
            VoiceSubscriptionSetup(first, state, true, { choices++ }, { signedIn = it }, {}, {}, {}, {})
        } } }
        compose.onNodeWithText("Account a").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.voice_account_label)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.voice_subscription_continue)).performClick()
        compose.onNodeWithText("Account a").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("a", signedIn); assertEquals(0, choices) }
    }
    @Test fun activeAccountPickerDoesNotOfferSignedOutRegistrations() {
        val state = subscription().copy(accounts = listOf(account("a"), account("b").copy(signedIn = false, planEnabled = false)))
        compose.setContent { MaterialTheme { Column {
            VoiceSubscriptionSetup(first, state, true, {}, {}, {}, {}, {}, {})
        } } }
        compose.onNodeWithText("Account a").performClick()
        compose.onNodeWithText("Account b").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.voice_subscription_add_account)).assertIsDisplayed()
    }

    @Test fun russianAccountActionsKeepReadableWidthAtLargeFont() {
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
        val localized = context.createConfigurationContext(config)
        compose.setContent { CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides config,
            LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
            MaterialTheme(colorScheme = darkColorScheme()) { Surface(color = MaterialTheme.colorScheme.background) {
                Column(Modifier.width(320.dp).padding(16.dp).verticalScroll(rememberScrollState())) {
                    VoiceSubscriptionSetup(first, subscription(), true, {}, {}, {}, {}, {}, {})
                }
            } }
        } }
        val logout = compose.onNodeWithText(localized.getString(R.string.voice_subscription_sign_out))
        logout.performScrollTo().assertIsDisplayed()
        val bounds = logout.getUnclippedBoundsInRoot()
        assertTrue("Account action must not collapse into a narrow column", bounds.right - bounds.left >= 230.dp)
        assertTrue("Russian logout label must not wrap into many lines", bounds.bottom - bounds.top <= 80.dp)
        capture("settings-account-russian.png")
    }
    @Test fun modelDialogShowsWrappedDescriptionsInFullHeightRows() {
        val candidate = "gpt-realtime-2.1"
        val state = VoiceUiState(loaded = true, selected = "gpt-live-1", models = listOf(
            VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true),
            VoiceModel(candidate, "openai", listOf("webrtc"), true)),
            modelCallStatus = mapOf(candidate to VoiceModelCallStatus.FAILED))
        var chosen: String? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    VoiceModelPicker(state, { chosen = it })
                }
            }
        }
        compose.onNodeWithText("gpt-live-1").performClick()
        val choices = compose.onNodeWithTag("voiceSettingsChoices")
        val other = text(R.string.voice_model_other_candidates)
        choices.performScrollToNode(hasText(other))
        compose.onNodeWithText(other).performClick()
        choices.performScrollToNode(hasText(candidate))
        val row = compose.onNodeWithText(candidate).assertIsDisplayed().assertIsEnabled()
        val description = compose.onNodeWithText(text(R.string.voice_model_attempt_failed), useUnmergedTree = true)
            .assertIsDisplayed()
        val layout = mutableListOf<TextLayoutResult>()
        description.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layout)) }
        assertTrue("Model status should wrap at large font scale", layout.single().lineCount > 1)
        assertFalse("Wrapped model status must not be clipped", layout.single().hasVisualOverflow)
        assertTrue(description.getUnclippedBoundsInRoot().bottom < row.getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText(text(R.string.close)).assertIsDisplayed()
        capture("settings-model-dialog.png")
        row.performClick()
        compose.runOnIdle { assertEquals(candidate, chosen) }
    }

    @Test fun unconfirmedRemoteLogoutKeepsUsageManagementWithoutOfferingSignedOutAccount() {
        val state = PhoneSubscriptionState(accounts = listOf(account("a").copy(signedIn = false,
            planEnabled = false, revocationUnconfirmed = true)), remoteRevocationUnconfirmed = true)
        compose.setContent { MaterialTheme { Column {
            VoiceSubscriptionSetup(first, state, true, {}, {}, {}, {}, {}, {})
        } } }
        compose.onNodeWithText("Account a").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.voice_subscription_revocation_unconfirmed)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_subscription_manage_usage)).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(text(R.string.voice_subscription_sign_out)).assertDoesNotExist()
    }

    @Test fun authenticatedProxyAcceptsRuntimeCidrListAndShowsErrorsOnTheRightField() {
        var saved: VoiceProxyConfiguration? = null
        compose.setContent { MaterialTheme { Surface {
            VoiceProxySettings(VoiceProxyStatus(loaded = true), true,
                { VoiceProxyConfiguration(true, "http://fixture:secret@proxy.invalid:3128") },
                { saved = it.validated(); true })
        } } }
        compose.onNodeWithText(text(R.string.voice_proxy_system)).performClick()
        compose.waitUntil { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
        val fields = compose.onAllNodes(hasSetTextAction())
        val exact = "localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16"
        fields[1].performTextReplacement("10.0.0.0/99")
        compose.onNodeWithText(text(R.string.voice_proxy_exclusions_invalid)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_proxy_url_invalid)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.server_save)).assertIsNotEnabled()
        fields[1].performTextReplacement(exact)
        compose.onNodeWithText(text(R.string.voice_proxy_exclusions_invalid)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.server_save)).assertIsEnabled()
        capture("proxy-cidr-valid.png")
        compose.onNodeWithText(text(R.string.server_save)).performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(exact, saved?.noProxy); assertTrue(saved?.enabled == true) }
    }

}

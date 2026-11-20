package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.PhoneSubscriptionAccountLabel
import dev.minios.ocremote.data.voice.PhoneSubscriptionModel
import dev.minios.ocremote.data.voice.PhoneSubscriptionState
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
import dev.minios.ocremote.data.voice.VoiceReasoningSource
import org.junit.Assert.*
import org.junit.Test

class VoiceSubscriptionReadinessTest {
    @Test fun accountModelAndGrantMustAllMatchWithoutServerCatalogOrAudioKeyFallback() {
        val choice = VoiceReasoningSelection(VoiceReasoningSource.PHONE_SUBSCRIPTION,
            serverProvider = "server-provider", serverModel = "server-model", phoneModel = "gpt-4.1",
            subscriptionAccount = "one", subscriptionModels = mapOf("one" to "slug-one", "two" to "slug-two"))
        val state = PhoneSubscriptionState(accounts = listOf(
            PhoneSubscriptionAccountLabel("one", "Same email · one", true, true),
            PhoneSubscriptionAccountLabel("two", "Same email · two", true, true)),
            catalogAccount = "one", models = listOf(PhoneSubscriptionModel("slug-one", "Model one")))
        fun ready(selected: VoiceReasoningSelection = choice, status: PhoneSubscriptionState = state) =
            voiceReasoningSelectionReady(selected, VoiceReasoningModels(), VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true), status)
        assertTrue(ready())
        assertFalse(ready(choice.copy(subscriptionAccount = "two")))
        assertFalse(ready(status = state.copy(catalogAccount = "two")))
        assertFalse(ready(status = state.copy(models = emptyList())))
        assertFalse(ready(status = state.copy(accounts = listOf(state.accounts.first().copy(planEnabled = false)))))
        assertFalse(ready(status = state.copy(accounts = listOf(state.accounts.first().copy(signedIn = false)))))
        assertFalse(ready(status = state.copy(loadingModels = true)))
        assertFalse(ready(status = state.copy(busy = true)))
        assertEquals("server-model", choice.serverModel)
        assertEquals("gpt-4.1", choice.phoneModel)
    }
}

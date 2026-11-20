package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
import dev.minios.ocremote.data.voice.VoiceReasoningSource
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceReasoningModelsTest {
    private val providers = listOf(
        ProviderInfo("account/route-a", "Friendly provider", models = mapOf(
            "model-alias" to ProviderModel("model-alias", "account/route-a", "Friendly model"))),
        ProviderInfo("account/route-b", "Other provider", models = mapOf(
            "model-alias" to ProviderModel("model-alias", "account/route-b", "Same model, other route"))),
    )

    @Test fun displayNamesRetainExactProviderAndModelAliasesNotUnderlyingOrGlobalIds() {
        val model = requireNotNull(reasoningModel(providers, "account/route-a", "model-alias"))
        assertEquals("Friendly provider", model.providerName)
        assertEquals("Friendly model", model.modelName)
        assertEquals("account/route-a", model.providerId)
        assertEquals("model-alias", model.modelId)
        assertEquals("Other provider", reasoningModel(providers, "account/route-b", "model-alias")!!.providerName)
        assertNull(reasoningModel(providers, "global-default", "model-alias"))
        assertNull(reasoningModel(providers, "account/route-a", "native-id"))
    }

    @Test fun currentSessionModelResolvesReadOnlyIncludingVariantWithoutDefaultFallback() {
        val model = sessionReasoningModel(providers, buildJsonObject {
            put("providerID", "account/route-a"); put("id", "model-alias"); put("variant", "high")
        })!!
        assertEquals("Friendly model", model.modelName)
        assertEquals("high", model.variant)
        assertNull(sessionReasoningModel(providers, null))
        assertNull(sessionReasoningModel(providers, buildJsonObject { put("providerID", 7); put("id", "model-alias") }))
        val missing = sessionReasoningModel(providers, buildJsonObject {
            put("providerID", "unknown-route"); put("id", "unknown-model")
        })!!
        assertEquals("unknown-model", missing.modelId)
        assertEquals("unknown-route", missing.providerId)
    }

    @Test fun serverChoiceMustExistExactlyAndNeverSilentlyChangesSourceOrModel() {
        val selection = VoiceReasoningSelection(VoiceReasoningSource.SERVER_MODEL,
            serverProvider = "account/route-a", serverModel = "model-alias")
        val loaded = VoiceReasoningModels(providers, loaded = true)
        assertTrue(voiceReasoningSelectionReady(selection, loaded, VoicePhoneAccessState()))
        assertFalse(voiceReasoningSelectionReady(selection, loaded.copy(loading = true), VoicePhoneAccessState()))
        assertFalse(voiceReasoningSelectionReady(selection.copy(serverProvider = "unknown"),
            loaded, VoicePhoneAccessState()))
        assertFalse(voiceReasoningSelectionReady(selection, VoiceReasoningModels(), VoicePhoneAccessState()))
        assertEquals("account/route-a", selection.serverProvider)
        assertEquals(VoiceReasoningSource.SERVER_MODEL, selection.source)
    }

    @Test fun phoneChoicesRequireSavedKeyAndModelActuallyReturnedByItsEndpoint() {
        val discovered = phoneReasoningProviders(listOf(
            dev.minios.ocremote.data.voice.PhoneDiscoveredModel("fixture-chat-a", "Test A", null),
            dev.minios.ocremote.data.voice.PhoneDiscoveredModel("fixture-chat-b", "Test B", "chat"),
            dev.minios.ocremote.data.voice.PhoneDiscoveredModel("fixture-embed", "Embedding", "embedding"),
        ), "https://api.openai.com/v1")
        assertEquals(setOf("fixture-chat-a", "fixture-chat-b"), discovered.single().models.keys)
        val choice = VoiceReasoningSelection(VoiceReasoningSource.PHONE_RESPONSES, phoneModel = "fixture-chat-b")
        val phone = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)
        assertFalse(voiceReasoningSelectionReady(choice, VoiceReasoningModels(), phone))
        assertFalse(voiceReasoningSelectionReady(choice, VoiceReasoningModels(discovered), phone))
        val loaded = VoiceReasoningModels(discovered, loaded = true)
        assertFalse(voiceReasoningSelectionReady(choice, loaded, VoicePhoneAccessState()))
        assertTrue(voiceReasoningSelectionReady(choice, loaded, phone))
        assertFalse(voiceReasoningSelectionReady(choice.copy(phoneModel = "fixture-not-listed"), loaded, phone))
        assertFalse(voiceReasoningSelectionReady(choice.copy(phoneModel = "fixture-embed"), loaded, phone))
        assertFalse(voiceReasoningSelectionReady(choice, loaded.copy(failed = true, loaded = false), phone))
        val alternate = phoneReasoningProviders(
            listOf(dev.minios.ocremote.data.voice.PhoneDiscoveredModel("endpoint-only", "Endpoint", "chat")),
            "https://provider.example/v1")
        assertEquals("API endpoint", alternate.single().name)
        assertFalse(voiceReasoningSelectionReady(choice, VoiceReasoningModels(alternate, loaded = true), phone))
        assertTrue(alternate.all { it.key == null && it.options.isEmpty() })
    }

    @Test fun canceledOrChangedCatalogCannotInstallLateModelsOrASelection() = runTest {
        val release = CompletableDeferred<Unit>()
        var current = true
        val controller = VoiceReasoningModelsController(this, {
            withContext(NonCancellable) { release.await() }
            VoiceReasoningModels(providers)
        }, { current })
        controller.refresh(); runCurrent()
        assertTrue(controller.state.value.loading)
        current = false
        controller.cancel()
        release.complete(Unit); runCurrent()
        assertFalse(controller.state.value.loaded)
        assertTrue(controller.state.value.providers.isEmpty())
    }

    @Test fun refreshReplacesCatalogAndCurrentSessionWithoutPreservingStaleModel() = runTest {
        var ref = "model-alias"
        val controller = VoiceReasoningModelsController(this, {
            VoiceReasoningModels(providers, sessionReasoningModel(providers, buildJsonObject {
                put("providerID", "account/route-a"); put("id", ref)
            }))
        }, { true })
        controller.refresh(); runCurrent()
        assertEquals("Friendly model", controller.state.value.sessionModel!!.modelName)
        ref = "new-model"
        controller.refresh()
        assertNull(controller.state.value.sessionModel)
        runCurrent()
        assertEquals("new-model", controller.state.value.sessionModel!!.modelId)
        assertTrue(controller.state.value.loaded)
        controller.cancel()
    }
}

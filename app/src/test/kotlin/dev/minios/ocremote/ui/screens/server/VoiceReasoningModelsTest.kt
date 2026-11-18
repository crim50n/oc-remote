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

    @Test fun documentedPhoneChoicesRequireSeparateReadyKeyWithoutEntitlementClaims() {
        val selection = VoiceReasoningSelection(VoiceReasoningSource.PHONE_RESPONSES, phoneModel = "gpt-6-luna")
        assertEquals(setOf("gpt-6-luna", "gpt-5.6-terra", "gpt-6.1-sol", "gpt-5-mini", "gpt-4.1"),
            phoneReasoningProviders.single().models.keys)
        assertFalse(voiceReasoningSelectionReady(selection, VoiceReasoningModels(), VoicePhoneAccessState()))
        val phone = VoicePhoneAccessState(oneCallReady = true)
        assertTrue(voiceReasoningSelectionReady(selection, VoiceReasoningModels(), phone))
        assertFalse(voiceReasoningSelectionReady(selection.copy(phoneModel = "gpt-live"),
            VoiceReasoningModels(), phone))
        assertFalse(voiceReasoningSelectionReady(selection.copy(phoneModel = "invented-default"),
            VoiceReasoningModels(), phone))
        assertTrue(phoneReasoningProviders.all { it.key == null && it.options.isEmpty() })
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

package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
import dev.minios.ocremote.data.voice.VoiceReasoningSource
import kotlinx.serialization.json.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.minios.ocremote.logging.AppLogger as Log

data class VoiceReasoningModel(
    val providerId: String,
    val modelId: String,
    val providerName: String,
    val modelName: String,
    val variant: String? = null,
)

data class VoiceReasoningModels(
    val providers: List<ProviderInfo> = emptyList(),
    val sessionModel: VoiceReasoningModel? = null,
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

/** No built-in models. These entries come only from GET /models using the selected saved key. */
internal fun phoneReasoningProviders(
    entries: List<dev.minios.ocremote.data.voice.PhoneDiscoveredModel>,
    endpoint: String,
): List<ProviderInfo> = listOf(ProviderInfo("openai",
    if (endpoint == dev.minios.ocremote.data.voice.OPENAI_TEXT_ENDPOINT) "OpenAI" else "API endpoint",
    models = entries.asSequence()
        .filter { it.type == null || it.type == "chat" || it.type == "text" }
        .associate { it.id to ProviderModel(it.id, "openai", it.name) },
))

internal fun reasoningModel(providers: List<ProviderInfo>, providerId: String, modelId: String): VoiceReasoningModel? {
    val provider = providers.singleOrNull { it.id == providerId } ?: return null
    val model = provider.models[modelId]?.takeIf { it.id == modelId } ?: return null
    return VoiceReasoningModel(provider.id, model.id, provider.name.ifBlank { provider.id },
        model.name.ifBlank { model.id })
}

internal fun sessionReasoningModel(providers: List<ProviderInfo>, ref: JsonObject?): VoiceReasoningModel? {
    fun string(key: String) = (ref?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?.takeIf { it.isNotBlank() }
    val providerId = string("providerID") ?: return null
    val modelId = string("id") ?: return null
    val resolved = reasoningModel(providers, providerId, modelId)
        ?: VoiceReasoningModel(providerId, modelId,
            providers.singleOrNull { it.id == providerId }?.name ?: providerId, modelId)
    return resolved.copy(variant = string("variant"))
}

internal fun voiceReasoningSelectionReady(
    selection: VoiceReasoningSelection,
    models: VoiceReasoningModels,
    phone: VoicePhoneAccessState,
    subscription: dev.minios.ocremote.data.voice.PhoneSubscriptionState = dev.minios.ocremote.data.voice.PhoneSubscriptionState(),
): Boolean = when (selection.source) {
    VoiceReasoningSource.SESSION_MODEL -> models.loaded && !models.loading && models.sessionModel != null
    VoiceReasoningSource.SERVER_MODEL -> models.loaded && !models.loading &&
        reasoningModel(models.providers, selection.serverProvider, selection.serverModel) != null
    VoiceReasoningSource.PHONE_RESPONSES -> phone.ready && selection.phoneModel.isNotBlank() &&
        selection.phoneModel.length <= 256 && selection.phoneModel.none(Char::isISOControl) &&
        runCatching { dev.minios.ocremote.data.voice.normalizedVoiceTextEndpoint(selection.phoneEndpoint) == selection.phoneEndpoint }.getOrDefault(false) &&
        models.loaded && !models.loading &&
        reasoningModel(models.providers, "openai", selection.phoneModel) != null
    VoiceReasoningSource.PHONE_SUBSCRIPTION -> subscription.ready(selection.subscriptionAccount, selection.subscriptionModel)
}

/** Read-only UI discovery. A canceled/stale catalog cannot install selections or start audio. */
internal class VoiceReasoningModelsController(
    private val scope: CoroutineScope,
    private val load: suspend () -> VoiceReasoningModels,
    private val current: () -> Boolean,
) {
    private val _state = MutableStateFlow(VoiceReasoningModels())
    val state = _state.asStateFlow()
    private var generation = 0L
    private var job: Job? = null

    fun refresh() {
        cancel()
        if (!current()) return
        val token = generation
        _state.value = VoiceReasoningModels(loading = true)
        job = scope.launch {
            try {
                val result = load()
                ensureActive()
                if (token == generation && current()) _state.value = result.copy(loaded = true, loading = false)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                Log.e("Voice", "Unable to load reasoning models")
                if (token == generation && current()) _state.value = VoiceReasoningModels(failed = true)
            } finally { if (token == generation) job = null }
        }
    }

    fun cancel() {
        generation++
        job?.cancel()
        job = null
        _state.value = VoiceReasoningModels()
    }
}

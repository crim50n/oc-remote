package dev.minios.ocremote.ui.screens.guiplugin

import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.ui.screens.chat.ChatUiState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Explicit projection, never serialize ChatUiState, provider DTOs, message parts or connection objects to JS. */
internal fun guiPluginSnapshot(sessionId: String, state: ChatUiState, connected: Boolean): JsonObject {
    val messages = state.messages.asReversed().asSequence().map { it.message }
        .filter { it.sessionId == sessionId }.take(256).toList().asReversed()
    fun String.bounded() = take(256)
    fun Double.nonNegative() = takeIf { it.isFinite() && it >= 0 } ?: 0.0
    return buildJsonObject {
        put("sessionId", sessionId.bounded())
        put("title", state.sessionTitle.bounded())
        put("connected", connected)
        state.revert?.messageId?.let { put("revert", it.bounded()) }
        put("messages", buildJsonArray {
            messages.forEach { message ->
                add(buildJsonObject {
                    put("id", message.id.bounded())
                    put("type", if (message is Message.User) "user" else "assistant")
                    put("time", buildJsonObject { put("created", message.time.created.coerceAtLeast(0)) })
                    if (message is Message.Assistant) {
                        put("cost", (message.cost ?: 0.0).nonNegative())
                        val modelId = message.modelId
                        val providerId = message.providerId
                        if (modelId != null && providerId != null) put("model", buildJsonObject {
                            put("id", modelId.bounded())
                            put("providerID", providerId.bounded())
                        })
                        // Upstream normalized assistant records always have a model when usage is present.
                        // Do not invent one for incomplete native history records.
                        message.tokens?.takeIf { modelId != null && providerId != null }?.let { tokens -> put("tokens", buildJsonObject {
                            put("input", tokens.input.coerceAtLeast(0))
                            put("output", tokens.output.coerceAtLeast(0))
                            put("reasoning", tokens.reasoning.coerceAtLeast(0))
                            put("cache", buildJsonObject {
                                put("read", tokens.cache.read.coerceAtLeast(0))
                                put("write", tokens.cache.write.coerceAtLeast(0))
                            })
                        }) }
                    }
                })
            }
        })
        put("models", buildJsonArray {
            messages.filterIsInstance<Message.Assistant>()
                .mapNotNull { m -> m.providerId?.let { p -> m.modelId?.let { p to it } } }.distinct()
                .forEach { (providerId, modelId) ->
                    val model = state.providers.find { it.id == providerId }?.models?.get(modelId)
                    if (model != null) add(buildJsonObject {
                        put("id", modelId.bounded())
                        put("providerID", providerId.bounded())
                        put("context", (model.limit?.context ?: 0).coerceAtLeast(0))
                        model.cost?.let { cost -> put("cost", buildJsonObject {
                            put("input", cost.input.nonNegative())
                            put("output", cost.output.nonNegative())
                            put("read", (cost.cache?.read ?: 0.0).nonNegative())
                            put("write", (cost.cache?.write ?: 0.0).nonNegative())
                        }) }
                    })
                }
        })
    }
}

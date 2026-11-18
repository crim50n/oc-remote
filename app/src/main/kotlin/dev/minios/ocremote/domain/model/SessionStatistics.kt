package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class SessionStatistics(
    val range: Range,
    val sessions: Long,
    val subagents: Long,
    val prompts: Long,
    val steps: Long,
    val tokens: Tokens,
    val cost: Double,
    val tools: Tools,
    val activeDays: Long,
    val streak: Long,
    val activity: List<Activity>,
    val models: List<ModelUsage>,
) {
    @Serializable data class Range(val from: Long, val to: Long)
    @Serializable data class Tokens(val input: Double, val output: Double, val reasoning: Double, val cache: Cache) {
        @Serializable data class Cache(val read: Double, val write: Double)
        val total: Double get() = input + output + reasoning + cache.read + cache.write
    }
    @Serializable data class Tools(val mode: String, val totals: Totals? = null, val usage: List<ToolUsage> = emptyList())
    @Serializable data class Totals(val calls: Long, val succeeded: Long, val failed: Long, val unfinished: Long)
    @Serializable data class ToolUsage(val name: String, val calls: Long, val succeeded: Long, val failed: Long, val unfinished: Long, val durationP50: Double? = null)
    @Serializable data class Activity(val date: String, val steps: Long)
    @Serializable data class ModelUsage(val model: JsonObject, val steps: Long, val tokens: Tokens, val cost: Double)
}

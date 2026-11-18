package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class UsageLimits(val workspace: Workspace, val go: Go? = null, val budgets: List<Budget>) {
    @Serializable
    data class Workspace(val id: String, val name: String? = null, @SerialName("usageURL") val usageUrl: String)

    @Serializable
    data class Meter(val percent: Double, val limited: Boolean, val resetsAt: Long) {
        init { require(percent.isFinite() && percent in 0.0..100.0) }
    }

    @Serializable
    data class Go(val rolling: Meter, val weekly: Meter, val monthly: Meter)

    @Serializable
    data class BudgetModel(
        @SerialName("providerID") val providerId: String,
        @SerialName("modelID") val modelId: String,
        val name: String,
        val spent: Double? = null,
    )

    @Serializable
    data class Budget(
        val id: String, val limit: Double, val spent: Double,
        val scope: String, val per: String, val coverage: String,
        val models: List<BudgetModel>, val vendors: List<String>,
        val inputPriceAtLeast: Double? = null, val picked: Boolean,
        val shared: Boolean, val resetsAt: Long,
    ) {
        init {
            require(limit.isFinite() && spent.isFinite())
            require(scope in setOf("each", "combined") && per in setOf("set", "model") && coverage in setOf("all", "models"))
        }
        val reached: Boolean get() = spent >= limit
        val fraction: Float get() = if (limit > 0) (spent / limit).toFloat().coerceIn(0f, 1f) else 1f
    }
}

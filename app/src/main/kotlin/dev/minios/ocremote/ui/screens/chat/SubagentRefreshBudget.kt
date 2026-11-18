package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.domain.model.SubagentActivity
import dev.minios.ocremote.domain.model.SubagentLifecycle

/** Unknown cards are bounded; authoritative running background jobs remain independently recoverable. */
internal class SubagentRefreshBudget {
    private val unknownAttempts = mutableMapOf<String, Int>()
    private var invocations = emptyMap<String, List<String>>()
    private var offset = 0

    fun reset() {
        unknownAttempts.clear()
        invocations = emptyMap()
        offset = 0
    }

    fun select(activities: Map<String, SubagentActivity>, keys: Map<String, List<String>>,
        backgroundChildren: List<String> = emptyList()): List<String> {
        keys.forEach { (child, parts) -> if (invocations[child] != parts) unknownAttempts.remove(child) }
        invocations = keys
        unknownAttempts.keys.retainAll(keys.keys)
        val cardChildren = activities.values.filter { activity ->
            activity.target != null && when (activity.lifecycle) {
                SubagentLifecycle.RUNNING, SubagentLifecycle.WAITING -> true
                SubagentLifecycle.UNKNOWN -> (unknownAttempts[activity.target.sessionId] ?: 0) < 4
                else -> false
            }
        }.mapNotNull { it.target?.sessionId }.distinct().take(100)
        // One shared round-robin budget prevents either cards or unloaded/nested background
        // children from starving the other. The API adapter caps its response at 512 jobs.
        val eligible = (cardChildren + backgroundChildren.take(512)).distinct()
        if (eligible.isEmpty()) return emptyList()
        val selected = List(minOf(8, eligible.size)) { eligible[(offset + it) % eligible.size] }
        offset = (offset + selected.size) % eligible.size
        // Count the attempt before any I/O: unavailable/hung optional endpoints must also
        // exhaust the unknown budget. Actual running/waiting children remain SSE-backed.
        selected.filter { it in keys }.forEach { unknownAttempts[it] = (unknownAttempts[it] ?: 0) + 1 }
        return selected
    }
}

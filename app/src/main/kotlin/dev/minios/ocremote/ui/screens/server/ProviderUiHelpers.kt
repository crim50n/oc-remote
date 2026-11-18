package dev.minios.ocremote.ui.screens.server

internal fun providerMatches(query: String, name: String, id: String): Boolean {
    val term = query.trim()
    return term.isEmpty() || name.contains(term, ignoreCase = true) || id.contains(term, ignoreCase = true)
}

internal class ProviderAuthGuard {
    private var generation = 0L
    fun begin(): Long = ++generation
    fun invalidate() { generation++ }
    fun isCurrent(token: Long): Boolean = generation == token
}

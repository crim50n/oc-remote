package dev.minios.ocremote.domain.model

data class SessionLogPage(val entries: List<Entry>, val next: Long?, val hasMore: Boolean) {
    data class Entry(val id: String, val type: String, val sequence: Long, val created: Long,
        val details: String, val truncated: Boolean)
    data class Update(val entry: Entry?, val cursor: Long?, val synced: Boolean)
}

package dev.minios.ocremote.ui.screens.chat

/** Local presentation only. Survives chat ViewModel recreation without retaining connection credentials. */
internal object TerminalFontOverrides {
    data class Key(val serverId: String, val configuration: Long, val sessionId: String, val terminalId: String)
    private val values = LinkedHashMap<Key, Float>(32, 0.75f, true)

    @Synchronized fun get(key: Key): Float? = values[key]

    @Synchronized fun put(key: Key, size: Float) {
        if (!size.isFinite()) return
        values[key] = size.coerceIn(6f, 20f)
        while (values.size > 256) values.remove(values.keys.first())
    }
}

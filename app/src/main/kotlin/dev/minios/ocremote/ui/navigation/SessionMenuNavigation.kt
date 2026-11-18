package dev.minios.ocremote.ui.navigation

/** The active owner's menu belongs to the displayed child, without activating/leaving its tab. */
internal fun displayedSessionMenuKey(
    requestedTabKey: String,
    serverId: String?,
    sessionId: String?,
    ownerTabKey: String?,
): String? {
    if (serverId.isNullOrBlank() || sessionId.isNullOrBlank()) return null
    val displayedKey = "$serverId:$sessionId"
    val ownerKey = ownerTabKey?.takeIf(String::isNotBlank) ?: displayedKey
    return displayedKey.takeIf { requestedTabKey == ownerKey }
}

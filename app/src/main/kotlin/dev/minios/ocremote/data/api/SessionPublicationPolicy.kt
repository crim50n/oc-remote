package dev.minios.ocremote.data.api

/**
 * Product policy: hosted session publication is retired on every protocol/version, including
 * historical V1 servers. This is not a capability inferred from an HTTP error or a stored link.
 * Reserve both old command names so server catalogs and manual/stale dispatch cannot revive them.
 */
internal fun isObsoleteSessionSharingCommand(command: String): Boolean {
    val name = command.trim().removePrefix("/").takeWhile { !it.isWhitespace() }
    return name.equals("share", ignoreCase = true) || name.equals("unshare", ignoreCase = true)
}

internal fun isObsoleteSessionSharingPrompt(text: String): Boolean =
    text.trimStart().startsWith("/") && isObsoleteSessionSharingCommand(text)

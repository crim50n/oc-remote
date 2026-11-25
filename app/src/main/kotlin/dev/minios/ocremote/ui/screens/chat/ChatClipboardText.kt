package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.domain.model.Part

internal fun Part.Text.isVisibleChatText(): Boolean =
    synthetic != true && ignored != true && text.isNotBlank()

internal fun chatClipboardText(parts: Sequence<Part>): String =
    parts.filterIsInstance<Part.Text>()
        .filter { it.isVisibleChatText() }
        .joinToString("\n") { it.text }

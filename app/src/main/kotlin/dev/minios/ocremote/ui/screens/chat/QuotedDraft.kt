package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.Draft

/** Repeated acknowledgments and acknowledgments for an edited draft must not clear newer input. */
internal fun consumeAcceptedQuoteDraft(current: Draft, sent: Draft): Draft {
    val remaining = current.quotes.filterNot { it in sent.quotes }
    if (remaining == current.quotes) return current
    val sameInput = current.text == sent.text &&
        current.imageUris == sent.imageUris &&
        current.imageDetails == sent.imageDetails &&
        current.confirmedFilePaths.toSet() == sent.confirmedFilePaths.toSet() &&
        sent.quotes.all { it in current.quotes }
    return if (sameInput) {
        current.copy(text = "", imageUris = emptyList(), imageDetails = emptyList(), confirmedFilePaths = emptyList(),
            attachmentSources = emptyMap(), quotes = remaining)
    } else current.copy(quotes = remaining)
}

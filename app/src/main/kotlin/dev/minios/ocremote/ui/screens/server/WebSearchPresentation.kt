package dev.minios.ocremote.ui.screens.server

/** Only one bounded plain-text page is composed; do not split a Unicode surrogate pair. */
internal fun webSearchContentPage(content: String, page: Int): String {
    val size = WebSearchController.CONTENT_PAGE_CHARS
    var start = (page.toLong() * size).coerceIn(0L, content.length.toLong()).toInt()
    var end = (start + size).coerceAtMost(content.length)
    if (start in 1 until content.length && content[start].isLowSurrogate() && content[start - 1].isHighSurrogate()) start--
    if (end in 1 until content.length && content[end].isLowSurrogate() && content[end - 1].isHighSurrogate()) end--
    return content.substring(start, end)
}

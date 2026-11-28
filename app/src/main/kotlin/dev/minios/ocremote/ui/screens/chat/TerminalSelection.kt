package dev.minios.ocremote.ui.screens.chat

internal data class TerminalSelectionGlyph(
    val column: Int,
    val columns: Int,
    val textStart: Int,
    val textEnd: Int,
)

internal data class TerminalSelectionRow(
    val text: String,
    val columns: Int = text.length,
    val glyphs: List<TerminalSelectionGlyph> = emptyList(),
) {
    fun isTextAt(column: Int): Boolean {
        if (column !in 0 until columns) return false
        val offset = textOffset(column, end = false)
        return !text[offset].isWhitespace() || glyphs.any { it.textStart == offset && it.textEnd > offset + 1 }
    }

    fun expandBoundary(column: Int, end: Boolean): Int {
        val wide = glyphs.firstOrNull { it.column < column && column < it.column + it.columns } ?: return column
        return wide.column + if (end) wide.columns else 0
    }

    fun textOffset(column: Int, end: Boolean): Int {
        val boundary = column.coerceIn(0, columns)
        var delta = 0
        for (glyph in glyphs) {
            if (boundary <= glyph.column) break
            if (boundary < glyph.column + glyph.columns) return if (end) glyph.textEnd else glyph.textStart
            delta += (glyph.textEnd - glyph.textStart) - glyph.columns
        }
        return boundary + delta
    }
}

internal fun terminalSelectedText(
    rows: List<TerminalSelectionRow>,
    first: TerminalCellPoint?,
    last: TerminalCellPoint?,
): String {
    if (first == null || last == null || first == last || rows.isEmpty()) return ""
    val start = minOf(first, last)
    val end = maxOf(first, last)
    return (start.row.coerceAtLeast(0)..end.row.coerceAtMost(rows.lastIndex)).joinToString("\n") { index ->
        val row = rows[index]
        val from = if (index == start.row) row.textOffset(start.column, end = false) else 0
        val to = if (index == end.row) row.textOffset(end.column, end = true) else row.text.length
        row.text.substring(from, to)
    }
}

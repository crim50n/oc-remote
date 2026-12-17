@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package dev.minios.ocremote.ui.screens.chat

import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.foundation.text.selection.LocalSelectionRegistrar
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionRegistrarImpl
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.res.stringResource
import dev.minios.ocremote.R
import androidx.compose.ui.text.AnnotatedString
import kotlin.math.ceil
import kotlin.math.floor

internal val LocalChatQuoteRequest = compositionLocalOf<((String) -> Unit)?> { null }
internal const val QuoteCodeLanguageAnnotation = "ocremote.quote.code.language"

@Composable
internal fun ChatQuoteSelection(onQuote: ((String) -> Unit)?, content: @Composable () -> Unit) {
    if (onQuote == null) {
        SelectionContainer(content = content)
        return
    }

    val view = LocalView.current
    val focus = LocalFocusManager.current
    val label = stringResource(R.string.chat_quote_action)
    val latestQuote = rememberUpdatedState(onQuote)
    val selection = remember { MarkdownSelection() }
    val toolbar = remember(view, label, focus) {
        ChatQuoteToolbar(view, label) {
            val text = selection.selectedText() ?: return@ChatQuoteToolbar
            focus.clearFocus()
            latestQuote.value(text)
        }
    }
    DisposableEffect(toolbar) { onDispose { toolbar.hide() } }
    CompositionLocalProvider(LocalTextToolbar provides toolbar) {
        SelectionContainer(Modifier.onGloballyPositioned { selection.coordinates = it }) {
            val registrar = LocalSelectionRegistrar.current as? SelectionRegistrarImpl
            SideEffect { selection.registrar = registrar }
            content()
        }
    }
}

/**
 * Compose 1.7's public toolbar exposes a Copy callback, not the selection. Read the backing
 * registrar only on Quote so Copy still goes through Compose and Quote never uses the clipboard.
 * Markdown paragraphs are distinct selectables; keep their block breaks instead of concatenating
 * their inner text as Compose 1.7's Copy callback does.
 */
private class MarkdownSelection {
    var registrar: SelectionRegistrarImpl? = null
    var coordinates: LayoutCoordinates? = null

    fun selectedText(): String? {
        val registrar = registrar ?: return null
        val coordinates = coordinates?.takeIf { it.isAttached } ?: return null
        return registrar.sort(coordinates).mapNotNull { selectable ->
            val range = registrar.subselections[selectable.selectableId] ?: return@mapNotNull null
            selectable.getText().selectedQuoteFragment(range.start.offset, range.end.offset)
        }.joinToString("\n\n").takeIf { it.isNotBlank() }
    }
}

private fun AnnotatedString.selectedQuoteFragment(start: Int, end: Int): String? {
    val fragment = selectedQuoteFragment(text, start, end) ?: return null
    val tag = getStringAnnotations(QuoteCodeLanguageAnnotation, minOf(start, end), maxOf(start, end)).firstOrNull()
    return if (tag != null && fragment.isNotBlank()) fencedQuoteFragment(fragment, tag.item) else fragment
}

internal fun fencedQuoteFragment(fragment: String, language: String): String {
    val maxRun = Regex("`+").findAll(fragment).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(maxOf(3, maxRun + 1))
    val safeLanguage = language.takeIf { it.matches(Regex("[A-Za-z0-9_+#.\\-]+")) }.orEmpty()
    return "$fence$safeLanguage\n$fragment\n$fence"
}

internal fun selectedQuoteFragment(text: String, start: Int, end: Int): String? {
    if (start !in 0..text.length || end !in 0..text.length || start == end) return null
    return text.substring(minOf(start, end), maxOf(start, end))
}

/** Uses Android's floating ActionMode, with Compose's original Copy/Select all actions. */
private class ChatQuoteToolbar(
    private val view: View,
    private val quoteLabel: String,
    private val quote: () -> Unit,
) : TextToolbar {
    private var mode: ActionMode? = null
    private var anchor = Rect.Zero
    private var copy: (() -> Unit)? = null
    private var selectAll: (() -> Unit)? = null

    override val status: TextToolbarStatus
        get() = if (mode != null) TextToolbarStatus.Shown else TextToolbarStatus.Hidden

    private val callback = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            populate(menu)
            return menu.hasVisibleItems()
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = populate(menu)

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: android.graphics.Rect) {
            outRect.set(
                floor(anchor.left).toInt(), floor(anchor.top).toInt(),
                ceil(anchor.right).toInt(), ceil(anchor.bottom).toInt(),
            )
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            when (item.itemId) {
                android.R.id.copy -> copy?.invoke()
                R.id.chat_quote_selection_action -> quote()
                android.R.id.selectAll -> selectAll?.invoke()
                else -> return false
            }
            return true
        }

        override fun onDestroyActionMode(finished: ActionMode) {
            if (mode === finished) mode = null
        }
    }

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) {
        anchor = rect
        copy = onCopyRequested
        selectAll = onSelectAllRequested
        val existing = mode
        if (existing == null) {
            mode = view.startActionMode(callback, ActionMode.TYPE_FLOATING)
        } else {
            existing.invalidate()
            existing.invalidateContentRect()
        }
    }

    override fun hide() {
        mode?.finish()
        mode = null
        copy = null
        selectAll = null
    }

    private fun populate(menu: Menu): Boolean {
        val copyChanged = menu.setAction(android.R.id.copy, 0, view.context.getText(android.R.string.copy), copy != null)
        val quoteChanged = menu.setAction(R.id.chat_quote_selection_action, 1, quoteLabel, copy != null)
        val allChanged = menu.setAction(
            android.R.id.selectAll, 2, view.context.getText(android.R.string.selectAll), selectAll != null,
        )
        return copyChanged || quoteChanged || allChanged
    }

    private fun Menu.setAction(id: Int, order: Int, title: CharSequence, shown: Boolean): Boolean {
        val exists = findItem(id) != null
        if (exists == shown) return false
        if (shown) add(Menu.NONE, id, order, title).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        else removeItem(id)
        return true
    }
}

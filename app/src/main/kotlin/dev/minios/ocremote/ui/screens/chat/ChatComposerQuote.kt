package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.MessageCircle
import com.composables.icons.lucide.X
import dev.minios.ocremote.R

@Composable
internal fun ChatComposerQuote(
    text: String,
    comment: String?,
    modifier: Modifier = Modifier,
    onRemove: (() -> Unit)? = null,
    onComment: ((String?) -> Unit)? = null,
    bubbleInk: Color? = null,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by rememberSaveable(text, comment) { mutableStateOf(false) }
    var clippedQuote by remember(text) { mutableStateOf(false) }
    var clippedComment by remember(comment) { mutableStateOf(false) }
    val expandable = expanded || clippedQuote || clippedComment
    val toggle = if (expandable) Modifier.clickable(
        onClickLabel = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_quote_show_full),
    ) { expanded = !expanded } else Modifier
    var editing by rememberSaveable { mutableStateOf(false) }
    if (bubbleInk != null) {
        Column(
            modifier.fillMaxWidth()
                .then(toggle)
                .padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            QuoteExcerpt(text, ink = bubbleInk, maxLines = if (expanded) Int.MAX_VALUE else 3) {
                if (!expanded) clippedQuote = it
            }
            comment?.let {
                Text(it, color = bubbleInk, style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (!expanded) clippedComment = it.hasVisualOverflow })
            }
            if (expandable) Icon(
                if (expanded) Lucide.ChevronUp else Lucide.ChevronDown, null,
                modifier = Modifier.align(Alignment.End).size(16.dp), tint = bubbleInk,
            )
        }
    } else Surface(
        modifier = modifier.widthIn(max = 216.dp).fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(start = 10.dp, end = 2.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = text,
                    modifier = Modifier.weight(1f)
                        .then(toggle)
                        .then(if (expanded) Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()) else Modifier)
                        .padding(vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    onTextLayout = { if (!expanded) clippedQuote = it.hasVisualOverflow },
                    overflow = TextOverflow.Ellipsis,
                )
                if (onRemove != null) {
                    IconButton(onClick = onRemove, modifier = Modifier.size(40.dp)) {
                        Icon(
                            Lucide.X,
                            contentDescription = stringResource(R.string.chat_quote_remove),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            if (comment != null || onComment != null) {
                Row(
                    modifier = Modifier
                        .then(if (onComment != null) Modifier.clickable(
                            onClickLabel = stringResource(
                                if (comment == null) R.string.chat_quote_add_comment else R.string.chat_quote_edit_comment,
                            ),
                            onClick = { editing = true },
                        ) else Modifier)
                        .heightIn(min = 28.dp)
                        .padding(end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Lucide.MessageCircle, contentDescription = null, modifier = Modifier.size(14.dp),
                        tint = colors.onSurfaceVariant,
                    )
                    Text(
                        text = comment ?: stringResource(R.string.chat_quote_add_comment),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
    if (editing && onComment != null) {
        var editor by rememberSaveable { mutableStateOf(comment.orEmpty()) }
        AlertDialog(
            onDismissRequest = { editing = false },
            text = {
                OutlinedTextField(
                    value = editor,
                    onValueChange = { editor = it },
                    label = { Text(stringResource(R.string.chat_quote_comment_hint)) },
                    modifier = Modifier.fillMaxWidth().testTag("chat-quote-comment-field"),
                    maxLines = 5,
                )
            },
            dismissButton = {
                TextButton(onClick = { editing = false }) { Text(stringResource(android.R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = {
                    onComment(editor.takeIf(String::isNotBlank))
                    editing = false
                }) { Text(stringResource(R.string.server_save)) }
            },
        )
    }
}

@Composable
private fun QuoteExcerpt(text: String, ink: Color, maxLines: Int, onOverflow: (Boolean) -> Unit) {
    Text(
        text = text,
        modifier = Modifier.drawBehind {
            val stroke = 2.dp.toPx()
            val x = if (layoutDirection == LayoutDirection.Ltr) stroke / 2 else size.width - stroke / 2
            drawLine(ink.copy(alpha = 0.6f), Offset(x, 0f), Offset(x, size.height), stroke)
        }.padding(start = 10.dp),
        color = ink,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = maxLines,
        onTextLayout = { onOverflow(it.hasVisualOverflow) },
        overflow = TextOverflow.Ellipsis,
    )
}

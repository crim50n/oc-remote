package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.theme.CustomBubbleColors
import dev.minios.ocremote.ui.theme.customBubbleColors
import dev.minios.ocremote.ui.theme.standardBubbleBackground
import dev.minios.ocremote.ui.theme.standardBubbleForeground

/** Custom foreground roles only inside a conversation bubble, not standalone Markdown surfaces. */
internal val LocalConversationBubbleColors = compositionLocalOf<CustomBubbleColors?> { null }

internal fun conversationBubbleShape(user: Boolean) = if (user)
    RoundedCornerShape(topStart = 12.dp, topEnd = 4.dp, bottomStart = 12.dp, bottomEnd = 12.dp)
else RoundedCornerShape(12.dp)

@Composable
internal fun conversationBubbleColor(user: Boolean): Color = customBubbleColors(user)?.background
    ?: MaterialTheme.colorScheme.standardBubbleBackground(user, isAmoledTheme())

@Composable
internal fun conversationBubbleTextColor(user: Boolean): Color = customBubbleColors(user)?.foreground
    ?: MaterialTheme.colorScheme.standardBubbleForeground(user, isAmoledTheme())

@Composable
internal fun conversationBubbleBorder(user: Boolean): BorderStroke? = if (isAmoledTheme())
    BorderStroke(1.dp, if (user) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)) else null

internal fun conversationBubblePadding(user: Boolean, compact: Boolean) = PaddingValues(
    start = if (user) 8.dp else if (compact) 10.dp else 12.dp,
    end = if (user) 8.dp else if (compact) 10.dp else 12.dp,
    top = if (user) 4.dp else if (compact) 6.dp else 8.dp,
    bottom = if (user || compact) 2.dp else 4.dp)

internal fun conversationBodyMetrics(setting: String) = when (setting) {
    "small" -> 13.sp to 18.sp
    "large" -> 16.sp to 26.sp
    else -> 14.sp to 22.sp
}

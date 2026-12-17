package dev.minios.ocremote.ui.screens.server

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Link
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.nativeFormExternalUrl
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import java.net.URI
import java.net.URLDecoder

// Recognize device codes, not a query parameter, URL slug or the words in a browser instruction.
private val labelledCode = Regex(
    """(?i:\b(?:user |device |verification )?code\s*[:=]\s*|код\s*[:=]\s*)`?([A-Za-z0-9]{3,12}(?:-[A-Za-z0-9]{2,12}){1,2}|[A-Z0-9]{5,12})`?(?![\w-])""",
)
private val groupedCode = Regex("""(?<![\w./=?&-])[A-Z0-9]{3,8}-[A-Z0-9]{3,8}(?![\w./=?&-])""")

internal fun extractOAuthDeviceCode(instructions: String, url: String = ""): String? {
    val userCode = nativeFormExternalUrl(url)?.let { link ->
        URI(link).rawQuery.orEmpty().split('&').singleOrNull { it.startsWith("user_code=") }
            ?.let { URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            ?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{4,24}")) }
    }
    return userCode ?: labelledCode.find(instructions)?.groupValues?.get(1)
        ?: groupedCode.findAll(instructions).singleOrNull()?.value
}

@Composable
internal fun ProviderBrowserStep(
    instructions: String,
    url: String,
    manual: Boolean,
    secondary: Boolean = manual,
    onOpened: () -> Unit = {},
) {
    val code = remember(instructions, url, manual) { if (manual) null else extractOAuthDeviceCode(instructions, url) }
    val link = remember(url) { nativeFormExternalUrl(url) }
    val instructionsText = instructions.lineSequence().map(String::trim).filterNot {
        it.isBlank() || it == link || (code != null && code in it) ||
            (link != null && it.startsWith("Complete authorization in", ignoreCase = true))
    }.joinToString("\n")
    if (instructionsText.isNotBlank()) SelectionContainer {
        Text(instructionsText, style = MaterialTheme.typography.bodyMedium)
    }
    when {
        code != null -> DeviceCode(code)
        instructionsText.isBlank() && (manual || link != null) -> Text(
            stringResource(if (manual) R.string.provider_auth_paste_code else R.string.server_settings_oauth_browser_hint),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (link != null) ProviderBrowserLink(link, secondary, onOpened)
    else if (url.isNotBlank()) Text(stringResource(R.string.websearch_open_error), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun DeviceCode(code: String) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    ServerSettingCard(inDialog = true) {
        ServerSettingNote(
            stringResource(R.string.server_settings_oauth_device_code_hint),
            Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp),
        )
        Row(
            Modifier.fillMaxWidth().clickable(role = androidx.compose.ui.semantics.Role.Button) {
                clipboard.setText(AnnotatedString(code))
                Toast.makeText(context, R.string.server_settings_oauth_code_copied, Toast.LENGTH_SHORT).show()
            }.heightIn(min = 52.dp).padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BoxWithConstraints(Modifier.weight(1f)) {
                val size = with(LocalDensity.current) { (maxWidth / (code.length * 0.7f)).toSp().value.coerceAtMost(24f) }
                Text(
                    code, modifier = Modifier.fillMaxWidth(), color = colors.onSurface,
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
                        fontSize = size.sp, letterSpacing = (size * 0.06f).sp, textDirection = TextDirection.Ltr,
                        lineHeight = (size * 1.3f).sp,
                    ),
                )
            }
            Icon(Lucide.Copy, stringResource(R.string.server_settings_oauth_copy_code), Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ProviderBrowserLink(url: String, secondary: Boolean = true, onOpened: () -> Unit = {}) {
    val uri = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    var failed by remember(url) { mutableStateOf(false) }
    val open = {
        failed = runCatching { uri.openUri(url) }.isFailure
        if (!failed) onOpened()
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val label = stringResource(R.string.server_settings_oauth_open_browser)
        if (secondary) AppSecondaryButton(onClick = open, modifier = Modifier.weight(1f)) {
            Text(label, textAlign = TextAlign.Center)
        } else AppPrimaryButton(onClick = open, modifier = Modifier.weight(1f)) {
            Text(label, textAlign = TextAlign.Center)
        }
        IconButton(onClick = { clipboard.setText(AnnotatedString(url)) }) {
            Icon(Lucide.Link, stringResource(R.string.provider_auth_copy_link), Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (failed) Text(stringResource(R.string.websearch_open_error), color = MaterialTheme.colorScheme.error)
}

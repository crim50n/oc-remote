package dev.minios.ocremote.ui.components

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.res.stringResource
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import dev.minios.ocremote.R

/** Supplied by the navigation window, before any modal constrains its own content. */
internal val LocalSettingsDesktopLayout = staticCompositionLocalOf { false }

/** True only inside page content when the host actually supplies workspace tabs. */
internal val LocalSettingsTabNavigation = staticCompositionLocalOf { false }

@Composable
internal fun SettingsModalClose(onClose: () -> Unit, enabled: Boolean = true) {
    IconButton(onClick = onClose, enabled = enabled) {
        Icon(Lucide.X, contentDescription = stringResource(R.string.close))
    }
}

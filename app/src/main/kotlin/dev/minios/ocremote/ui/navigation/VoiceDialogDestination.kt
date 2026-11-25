package dev.minios.ocremote.ui.navigation

import android.os.Build

import androidx.compose.runtime.Composable
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.dialog
import androidx.navigation.navArgument
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import dev.minios.ocremote.ui.screens.server.VoiceIdleInAppPresentation

/** Existing calls and minimized drafts reopen their captured launch, including a global null launch. */
internal fun voiceRouteForRequest(
    active: VoiceCallSnapshot?,
    requested: VoiceSessionLaunch? = null,
    settingsOnly: Boolean = false,
    idle: VoiceIdleInAppPresentation? = null,
): String {
    val launch = when {
        active != null -> active.launch
        idle != null -> idle.launch
        else -> requested
    }
    return if (settingsOnly) Screen.Voice.createSettingsRoute(launch) else Screen.Voice.createRoute(launch)
}

/** A FloatingWindow keeps the current session/home composed beneath the call controls. */
internal fun NavGraphBuilder.voiceDialogDestination(content: @Composable (NavBackStackEntry) -> Unit) {
    dialog(
        Screen.Voice.routePattern,
        arguments = listOf(
            navArgument("serverId") { type = NavType.StringType; defaultValue = "" },
            navArgument("sessionId") { type = NavType.StringType; defaultValue = "" },
            navArgument("directory") { type = NavType.StringType; defaultValue = "" },
            navArgument("workspaceId") { type = NavType.StringType; defaultValue = "" },
            navArgument("configurationRevision") { type = NavType.LongType; defaultValue = -1L },
            navArgument("locationRevision") { type = NavType.LongType; defaultValue = -1L },
            navArgument("launchProcess") { type = NavType.StringType; defaultValue = "" },
            navArgument("sessionCreatedAt") { type = NavType.LongType; defaultValue = -1L },
            navArgument("sessionProjectId") { type = NavType.StringType; defaultValue = "" },
            navArgument("settingsOnly") { type = NavType.BoolType; defaultValue = false },
        ),
        dialogProperties = DialogProperties(
            usePlatformDefaultWidth = false,
            // Compose 1.7 resets the soft-input mode on every update below API 31.
            // This makes those updates keep RESIZE; VoiceModalFrame sets it explicitly on 31+.
            decorFitsSystemWindows = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
        ),
        content = content,
    )
}

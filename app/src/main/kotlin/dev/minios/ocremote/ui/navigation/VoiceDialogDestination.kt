package dev.minios.ocremote.ui.navigation

import android.os.Build

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.FloatingWindow
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.dialog
import androidx.navigation.navArgument
import dev.minios.ocremote.data.voice.VoiceCallRuntime
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import dev.minios.ocremote.domain.model.VoiceSessionLaunch
import dev.minios.ocremote.ui.screens.server.VoiceIdleInAppPresentation
import dev.minios.ocremote.ui.screens.server.VoiceOrbEntrance
import dev.minios.ocremote.ui.screens.server.VoiceOrbPlacement
import dev.minios.ocremote.ui.screens.server.VoiceOrbReturn

/** Existing calls and minimized drafts reopen their captured launch, including a global null launch. */
internal fun voiceRouteForRequest(
    active: VoiceCallSnapshot?,
    requested: VoiceSessionLaunch? = null,
    idle: VoiceIdleInAppPresentation? = null,
): String {
    val launch = when {
        active != null -> active.launch
        idle != null -> idle.launch
        else -> requested
    }
    return Screen.Voice.createRoute(launch)
}

internal fun voiceRouteForNotification(
    id: String,
    runtime: VoiceCallRuntime?,
    resolveLegacyLaunch: (String) -> VoiceSessionLaunch?,
): String? {
    if (runtime == null) return resolveLegacyLaunch(id)?.let(Screen.Voice::createRoute)
    // A valid application/server call can have no original session. A stale ID has no snapshot.
    val active = runtime.state.value?.takeIf { it.id == id && runtime.isCurrent(id) } ?: return null
    return Screen.Voice.createRoute(active.launch)
}

/** Screen pixels are a one-shot presentation handoff, never a route argument or saved state. */
internal class VoiceDialogOpening {
    private var pending: Pair<NavBackStackEntry, VoiceOrbEntrance>? = null
    private var retained by mutableStateOf<Pair<NavBackStackEntry, VoiceOrbEntrance>?>(null)
    private var returning by mutableStateOf<Pair<String, VoiceOrbReturn>?>(null)
    private var landedForOverlay by mutableStateOf<Pair<String, VoiceOrbReturn>?>(null)
    private var deferredNotification: Pair<String, () -> String?>? = null

    fun openFromNotification(nav: NavController, resolveCurrentRoute: () -> String?) {
        val route = resolveCurrentRoute() ?: return
        val entry = nav.currentBackStackEntry
        if (entry != null && returningToOrb(entry) != null) {
            // One slot per departing window. Repeated taps do not queue extra dialogs,
            // and the exact notification ID must still resolve when the window has popped.
            deferredNotification = entry.id to { resolveCurrentRoute()?.takeIf { it == route } }
        } else navigate(nav, route)
    }

    fun navigate(nav: NavController, route: String, source: VoiceOrbEntrance? = null) {
        val before = nav.currentBackStackEntry
        if (returningToOrb(before) != null) return
        nav.navigate(route) { launchSingleTop = true }
        val opened = nav.currentBackStackEntry
        if (opened?.id == before?.id) return
        val request = if (source != null && opened != null && opened.destination.route == Screen.Voice.routePattern) {
            opened to source
        } else null
        pending = request
        retained = request
    }

    fun retainsSource(entry: NavBackStackEntry?): Boolean =
        retained?.takeIf { it.first.id == entry?.id }?.second?.handoff?.retainingSource == true

    fun returningToOrb(entry: NavBackStackEntry?): VoiceOrbReturn? =
        returning?.takeIf { it.first == entry?.id }?.second

    @Composable
    fun returningToOrbForOverlay(entry: NavBackStackEntry?): VoiceOrbReturn? {
        val landed = landedForOverlay
        if (landed != null && landed.first != entry?.id) {
            // Wait for the same observed entry that enables ordinary orb painting. A pop
            // can dispose the dialog before the activity's Compose entry collector updates.
            SideEffect { if (landedForOverlay === landed) landedForOverlay = null }
        }
        return returningToOrb(entry) ?: landed?.takeIf { it.first == entry?.id }?.second
    }

    fun minimize(nav: NavController, entry: NavBackStackEntry, placement: VoiceOrbPlacement, onLeaving: () -> Unit) {
        if (nav.currentBackStackEntry?.id != entry.id || returningToOrb(entry) != null) return
        val finish: () -> Unit = {
            val notification = takeDeferredNotification(entry.id)
            val currentReturn = returning?.takeIf { it.first == entry.id }
            val landed = currentReturn?.takeIf { it.second.showDestination }
            // Never pop a new destination that interrupted this window.
            val popped = if (nav.currentBackStackEntry?.id == entry.id) {
                landedForOverlay = landed
                onLeaving()
                nav.popBackStack()
            } else false
            // Let the departing dialog keep its final frame until its own disposal.
            if (!popped) {
                if (landedForOverlay === landed) landedForOverlay = null
                if (returning === currentReturn) returning = null
            }
            if (popped && notification != null) openFromNotification(nav, notification)
        }
        val previous = nav.previousBackStackEntry
        if (previous == null || previous.destination is FloatingWindow ||
            previous.destination.route == Screen.VoiceSettings.route
        ) finish()
        else returning = entry.id to VoiceOrbReturn(placement, finish)
    }

    private fun takeDeferredNotification(entryId: String): (() -> String?)? {
        val request = deferredNotification?.takeIf { it.first == entryId } ?: return null
        deferredNotification = null
        return request.second
    }

    @Composable
    fun takeFor(entry: NavBackStackEntry): VoiceOrbEntrance? {
        val source = remember(entry.id) { pending?.takeIf { it.first.id == entry.id }?.second }
        SideEffect { if (pending?.first?.id == entry.id) pending = null }
        DisposableEffect(entry.id, source) {
            onDispose {
                if (source != null && retained?.second === source) retained = null
                // Configuration recreation drops this UI-only request. On an ordinary pop
                // the animation itself has finished, or was interrupted by another route.
                if (returning?.first == entry.id) returning = null
                takeDeferredNotification(entry.id)
            }
        }
        return source
    }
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
            // Do not let Compose 1.7 replace native MATCH_PARENT with an exact measured size.
            // The actual card and outside-dismiss region are laid out inside this modal window.
            usePlatformDefaultWidth = true,
            dismissOnClickOutside = false,
            // On <31 this selects Compose's non-floating window theme and keeps ADJUST_RESIZE
            // on parameter updates. The frame handles its actual safe/IME viewport.
            decorFitsSystemWindows = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
        ),
        content = content,
    )
}

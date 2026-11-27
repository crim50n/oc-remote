package dev.minios.ocremote.ui.navigation

import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.data.repository.savedProfileRevision
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.screens.home.HomeViewModel
import dev.minios.ocremote.ui.screens.home.LOCAL_RUNTIME_RUN_COMMAND_PERMISSION
import dev.minios.ocremote.ui.screens.home.usesManagedLocalConnect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** User-initiated Connect, separately from notification ingress or merely selecting a saved tab. */
@Composable
internal fun savedServerConnect(
    nav: NavHostController,
    home: HomeViewModel,
    commands: ServerConnectionCommands,
    snackbar: SnackbarHostState,
): (NavBackStackEntry, ServerConfig) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingPermission by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val launcher = if (DistributionPolicy.LOCAL_RUNTIME) {
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            pendingPermission?.complete(granted)
            pendingPermission = null
        }
    } else null
    var graphActive by remember { mutableStateOf(true) }
    val navigation = remember(nav) { object { var visit = 0L } }
    DisposableEffect(nav) {
        val listener = NavController.OnDestinationChangedListener { _, _, _ -> navigation.visit++ }
        nav.addOnDestinationChangedListener(listener)
        graphActive = true
        onDispose {
            nav.removeOnDestinationChangedListener(listener)
            graphActive = false
            pendingPermission?.complete(false)
            pendingPermission = null
        }
    }

    suspend fun requestPermission(): Boolean {
        if (ContextCompat.checkSelfPermission(context, LOCAL_RUNTIME_RUN_COMMAND_PERMISSION) == PackageManager.PERMISSION_GRANTED) return true
        if (pendingPermission != null || launcher == null) return false
        val request = CompletableDeferred<Boolean>()
        pendingPermission = request
        try {
            launcher.launch(LOCAL_RUNTIME_RUN_COMMAND_PERMISSION)
        } catch (_: IllegalStateException) {
            pendingPermission = null
            return false
        }
        // Leave the launcher slot occupied until its result arrives; a late result must not
        // satisfy a retry. The user-facing operation itself does not wait indefinitely.
        return withTimeoutOrNull(60_000L) { request.await() } == true
    }

    return connect@{ entry, server ->
        val profile = server.savedProfileRevision() ?: return@connect
        val visit = navigation.visit
        fun stillRequested() = graphActive && navigation.visit == visit && nav.currentBackStackEntry?.id == entry.id
        if (!stillRequested()) return@connect
        if (usesManagedLocalConnect(server, DistributionPolicy.LOCAL_RUNTIME)) {
            home.connectSavedLocalProfile(
                expected = server,
                callerContext = context,
                stillRequested = ::stillRequested,
                requestPermission = ::requestPermission,
                onFailure = { message ->
                    scope.launch {
                        if (!stillRequested()) return@launch
                        val selected = snackbar.showSnackbar(
                            message,
                            actionLabel = context.getString(R.string.sync_conflict_area_servers),
                            withDismissAction = true,
                            duration = SnackbarDuration.Long,
                        )
                        if (selected == SnackbarResult.ActionPerformed && stillRequested()) nav.openServersHome()
                    }
                },
            )
        } else {
            // Nonmanaged local addresses, remote servers, and all Play profiles use normal SSE.
            commands.connectRevision(profile.id, profile.revision) {}
        }
    }
}

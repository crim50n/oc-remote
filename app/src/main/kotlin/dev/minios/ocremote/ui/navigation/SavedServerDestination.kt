package dev.minios.ocremote.ui.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.data.repository.ServerProfileRevision
import dev.minios.ocremote.data.repository.savedProfileRevision
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.hasSameConnectionIdentity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.UUID

private const val NAMESPACE_KEY = "serverBindingNamespace"
private const val PROFILE_REVISION_KEY = "serverBindingProfileRevision"

/** Duplicate endpoints and credentials are not an identity; duplicate IDs fail closed. */
internal fun exactNavigationServer(servers: List<ServerConfig>, serverId: String?): ServerConfig? =
    serverId?.takeIf { it.isNotBlank() }?.let { id -> servers.singleOrNull { it.id == id } }

internal val LocalNavigationServer = staticCompositionLocalOf<ServerConfig?> { null }
internal val LocalServerBindingNamespace = staticCompositionLocalOf<String?> { null }

internal class SavedServerRecovery(
    val retryRead: () -> Unit,
    val authenticationRequired: StateFlow<Set<ServerProfileRevision>>,
    val edit: (ServerConfig) -> Unit,
    val reconnect: (NavBackStackEntry, ServerConfig) -> Unit,
)

@Composable
internal inline fun <reified VM : ViewModel> serverViewModelKey(): String? =
    LocalServerBindingNamespace.current?.let { namespace -> "server-binding:$namespace:${VM::class.java.name}" }

@Composable
internal inline fun <reified VM : ViewModel, reified Factory> serverViewModel(
    crossinline create: (Factory, ServerConfig) -> VM,
): VM {
    val server = checkNotNull(LocalNavigationServer.current) { "No saved server was resolved for this destination" }
    return hiltViewModel<VM, Factory>(key = serverViewModelKey<VM>()) { create(it, server) }
}

private sealed interface ServerDestinationState {
    data object Loading : ServerDestinationState
    data object ReadUnavailable : ServerDestinationState
    data object Missing : ServerDestinationState
    data class Bound(val server: ServerConfig, val namespace: String, val store: ViewModelStore) : ServerDestinationState
}

/** Retained by the entry, so a covered destination also retires obsolete network owners. */
private class SavedServerBinding(
    serverId: String?,
    savedServers: Flow<SavedServerRegistry>,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val _state = MutableStateFlow<ServerDestinationState>(ServerDestinationState.Loading)
    val state = _state.asStateFlow()

    init {
        viewModelScope.launch {
            savedServers.distinctUntilChanged()
                .collect { registry ->
                    val state = _state.value
                    val previous = state as? ServerDestinationState.Bound
                    if (registry !is SavedServerRegistry.Available) {
                        previous?.store?.clear()
                        _state.value = ServerDestinationState.ReadUnavailable
                        return@collect
                    }
                    val server = exactNavigationServer(registry.profiles, serverId)
                    if (server != null && previous != null && previous.server.hasSameConnectionIdentity(server) &&
                        previous.server.localConnectionRevision == server.localConnectionRevision
                    ) {
                        _state.value = previous.copy(server = server)
                    } else {
                        previous?.store?.clear()
                        _state.value = if (server != null) {
                            // Reuse the saved namespace after recreation or retry only for the same profile revision.
                            val revision = server.localConnectionRevision?.takeIf { it.isNotBlank() }
                            val restoring = state == ServerDestinationState.Loading ||
                                state == ServerDestinationState.ReadUnavailable
                            val restored = if (restoring && revision != null &&
                                savedState.get<String>(PROFILE_REVISION_KEY) == revision
                            ) savedState.get<String>(NAMESPACE_KEY) else null
                            val namespace = restored ?: UUID.randomUUID().toString()
                            savedState[NAMESPACE_KEY] = namespace
                            savedState[PROFILE_REVISION_KEY] = revision
                            ServerDestinationState.Bound(server, namespace, ViewModelStore())
                        } else {
                            savedState.remove<String>(NAMESPACE_KEY)
                            savedState.remove<String>(PROFILE_REVISION_KEY)
                            ServerDestinationState.Missing
                        }
                    }
                }
        }
    }

    override fun onCleared() {
        (_state.value as? ServerDestinationState.Bound)?.store?.clear()
    }
}

internal fun NavGraphBuilder.serverDestination(
    screen: Screen.ServerScoped,
    savedServers: Flow<SavedServerRegistry>,
    onBack: () -> Unit,
    recovery: SavedServerRecovery? = null,
    destinationFrame: @Composable (NavBackStackEntry, @Composable () -> Unit) -> Unit = { _, content -> content() },
    content: @Composable (NavBackStackEntry, ServerConfig) -> Unit,
) {
    composable(screen.routePattern, screen.arguments) { entry ->
        destinationFrame(entry) {
            SavedServerDestination(entry, savedServers, onBack, recovery) { content(entry, it) }
        }
    }
}

/** A child page can borrow its caller's binding while keeping its own recovery/navigation actions. */
@Composable
internal fun SavedServerDestination(
    entry: NavBackStackEntry,
    savedServers: Flow<SavedServerRegistry>,
    onBack: () -> Unit,
    recovery: SavedServerRecovery?,
    bindingEntry: NavBackStackEntry = entry,
    content: @Composable (ServerConfig) -> Unit,
) {
    val serverId = bindingEntry.arguments?.getString(ServerRouteArgument.SERVER_ID.key)
    val binding = viewModel(viewModelStoreOwner = bindingEntry) {
        SavedServerBinding(serverId, savedServers, createSavedStateHandle())
    }
    val state by binding.state.collectAsState()
    val authenticationRequired = recovery?.authenticationRequired?.collectAsState()?.value.orEmpty()
    when (val current = state) {
        ServerDestinationState.Loading -> NavigationUnavailable(R.string.loading, onBack)
        ServerDestinationState.ReadUnavailable -> NavigationUnavailable(
            R.string.saved_servers_read_unavailable, onBack, onRetry = recovery?.retryRead,
        )
        ServerDestinationState.Missing -> NavigationUnavailable(R.string.session_tabs_server_removed, onBack)
        is ServerDestinationState.Bound -> key(current.server.id, current.namespace) {
            val rejected = current.server.savedProfileRevision()?.let(authenticationRequired::contains) == true
            if (recovery != null && rejected) {
                NavigationUnavailable(
                    R.string.home_server_auth_failed,
                    onBack,
                    onEdit = { recovery.edit(current.server) },
                    onRetry = { recovery.reconnect(entry, current.server) },
                )
            } else {
                val store = current.store
                val owner = remember(bindingEntry, store) {
                    object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
                        override val viewModelStore = store
                        override val defaultViewModelProviderFactory get() = bindingEntry.defaultViewModelProviderFactory
                        // Keep route defaults and persistence; scoped ViewModel keys isolate each binding's handles.
                        override val defaultViewModelCreationExtras get() = bindingEntry.defaultViewModelCreationExtras
                    }
                }
                CompositionLocalProvider(
                    LocalNavigationServer provides current.server,
                    LocalServerBindingNamespace provides current.namespace,
                    LocalViewModelStoreOwner provides owner,
                ) {
                    content(current.server)
                }
            }
        }
    }
}

@Composable
internal fun NavigationUnavailable(
    message: Int,
    onBack: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(message))
        onEdit?.let { TextButton(onClick = it) { Text(stringResource(R.string.home_edit)) } }
        onRetry?.let { TextButton(onClick = it) { Text(stringResource(R.string.retry)) } }
        onBack?.let { TextButton(onClick = it) { Text(stringResource(R.string.back)) } }
    }
}

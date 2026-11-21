package dev.minios.ocremote.ui.screens.home
import dev.minios.ocremote.ui.components.readableContentWidth
import dev.minios.ocremote.ui.components.AppDropdownMenu as DropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem as DropdownMenuItem

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.forwardChevronIcon
import dev.minios.ocremote.ui.components.mirrorForRtl

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.core.content.ContextCompat
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.data.repository.normalizeServerUrl
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.screens.settings.LocalServerLaunchOptionsDialog
import dev.minios.ocremote.ui.theme.StatusConnected
import dev.minios.ocremote.data.update.UpdateState
import dev.minios.ocremote.data.update.UpdatePolicy
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.appPopupBorder
import dev.minios.ocremote.ui.components.appPopupContainerColor
import dev.minios.ocremote.ui.components.rememberUpdateInstallLauncher
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

internal fun moveServerByKey(
    servers: List<ServerConfig>,
    fromKey: Any?,
    toKey: Any?,
): List<ServerConfig> {
    val from = servers.indexOfFirst { serverReorderKey(it.id) == fromKey }
    val to = servers.indexOfFirst { serverReorderKey(it.id) == toKey }
    if (from !in servers.indices || to !in servers.indices || from == to) return servers
    return servers.toMutableList().apply { add(to, removeAt(from)) }
}

internal fun serverReorderKey(serverId: String): String = "server:$serverId"

/** Pulsing dots loading indicator — 3 dots that scale up/down in sequence. */
@Composable
private fun PulsingDotsIndicator(
    modifier: Modifier = Modifier,
    dotSize: androidx.compose.ui.unit.Dp = 10.dp,
    dotSpacing: androidx.compose.ui.unit.Dp = 8.dp,
    color: Color = MaterialTheme.colorScheme.primary
) {
    Box(modifier.size(dotSize * 3 + dotSpacing * 2, dotSize * 2), contentAlignment = Alignment.Center) {
        dev.minios.ocremote.ui.components.LoadingIndicator(Modifier.size(dotSize * 2), color = color)
    }
}

/**
 * Home Screen - Server list and management
 * 
 * Each server card has Connect/Disconnect/Sessions buttons.
 * Multiple servers can be connected simultaneously.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    desktopMode: Boolean = false,
    onOpenUpdateDetails: () -> Unit = {},
    openTabCount: Int = 0,
    onOpenTabs: () -> Unit = {},
    addServerRequest: Int = 0,
    onAddServerRequestHandled: () -> Unit = {},
    onNavigateToSessions: (serverUrl: String, username: String, password: String, serverName: String, serverId: String) -> Unit = { _, _, _, _, _ -> },
    onNavigateToCrossServerSessions: () -> Unit = {},
    onNavigateToServerSettings: (serverUrl: String, username: String, password: String, serverName: String, serverId: String) -> Unit = { _, _, _, _, _ -> },
    onNavigateToSettings: () -> Unit = {},
    onNavigateToAbout: () -> Unit = {},
    viewModel: HomeViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val serverForm by viewModel.serverFormState.collectAsState()
    val sessionFeatures = dev.minios.ocremote.ui.components.LocalSessionFeatures.current
    val context = LocalContext.current
    val openDownloads = dev.minios.ocremote.ui.components.LocalOpenFileTransfers.current
    val clipboardManager = LocalClipboardManager.current
    val launchInstaller = rememberUpdateInstallLauncher(viewModel::installerLaunched)
    val localServerUrl = remember { normalizeServerUrl(LocalServerManager.LOCAL_SERVER_URL) }
    val localServer = uiState.servers.firstOrNull { normalizeServerUrl(it.url) == localServerUrl }
    val remoteServers = uiState.servers.filterNot {
        dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME && normalizeServerUrl(it.url) == localServerUrl
    }
    val listState = rememberLazyListState()
    val haptic = LocalHapticFeedback.current
    var draggedServers by remember { mutableStateOf<List<ServerConfig>?>(null) }
    var originalDragServerIds by remember { mutableStateOf<List<String>>(emptyList()) }
    val visibleRemoteServers = draggedServers ?: remoteServers
    val reorderableState = rememberReorderableLazyListState(
        lazyListState = listState,
        scrollThreshold = 72.dp,
    ) { from, to ->
        val current = draggedServers ?: return@rememberReorderableLazyListState
        val reordered = moveServerByKey(current, from.key, to.key)
        if (reordered !== current) draggedServers = reordered
    }

    val readyUpdate = uiState.updateState as? UpdateState.ReadyToInstall
    val lifecycleState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(readyUpdate?.apkPath, lifecycleState) {
        if (lifecycleState == androidx.lifecycle.Lifecycle.State.RESUMED) readyUpdate?.let { launchInstaller(it.apkPath) }
    }

    LaunchedEffect(addServerRequest) {
        if (addServerRequest > 0) { viewModel.showAddServerDialog(); onAddServerRequestHandled() }
    }

    // Track battery optimization status, re-check when app resumes
    var isBatteryOptimized by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                isBatteryOptimized = !pm.isIgnoringBatteryOptimizations(context.packageName)
                viewModel.refreshLocalRuntimeState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // We need to track which server requested notification permission so we
    // can resume the connect flow after the permission dialog.
    var pendingConnectServerId by remember { mutableStateOf<String?>(null) }
    var pendingLocalStart by remember { mutableStateOf(false) }
    var showLocalLaunchOptionsDialog by remember { mutableStateOf(false) }
    var showLocalRuntimeDialog by remember { mutableStateOf(false) }
    var showLocalErrorDialog by remember { mutableStateOf(false) }
    var localRuntimeAction by remember { mutableStateOf<dev.minios.ocremote.domain.model.LocalRuntimeMaintenance?>(null) }
    var pendingLocalControl by remember { mutableStateOf<(() -> Unit)?>(null) }
    val localSnackbar = remember { SnackbarHostState() }
    var observedLocalOutcome by remember { mutableStateOf(uiState.localControlOutcomeMessage) }
    val localActionFailed = stringResource(R.string.local_runtime_error_title)
    val localErrorDetails = stringResource(R.string.local_runtime_error_details)
    LaunchedEffect(uiState.localControlOutcomeMessage) {
        val outcome = uiState.localControlOutcomeMessage
        if (outcome == observedLocalOutcome) return@LaunchedEffect
        observedLocalOutcome = outcome
        if (uiState.localControlOutcomeIsError && !showLocalRuntimeDialog) {
            val result = localSnackbar.showSnackbar(localActionFailed, localErrorDetails,
                withDismissAction = true, duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) {
                showLocalErrorDialog = true
            }
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Whether granted or denied, proceed with connection
        pendingConnectServerId?.let { viewModel.connectToServer(it) }
        pendingConnectServerId = null
    }

    val runCommandPermissionLauncher = if (dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && pendingLocalStart) {
            viewModel.startLocalServer(context)
        } else if (granted) {
            pendingLocalControl?.invoke()
        } else if (!granted) {
            Toast.makeText(context, R.string.home_local_permission_required, Toast.LENGTH_LONG).show()
        }
        pendingLocalStart = false
        pendingLocalControl = null
    } else null

    fun requestNotificationPermissionAndConnect(serverId: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pendingConnectServerId = serverId
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.connectToServer(serverId)
        }
    }

    fun requestRunCommandPermissionAndStartLocal() {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        val permissionState = ContextCompat.checkSelfPermission(
            context,
            "com.termux.permission.RUN_COMMAND",
        )
        if (permissionState == PackageManager.PERMISSION_GRANTED) {
            viewModel.startLocalServer(context)
            return
        }

        pendingLocalStart = true
        runCommandPermissionLauncher?.launch("com.termux.permission.RUN_COMMAND")
    }

    fun requestLocalControl(action: () -> Unit) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        if (ContextCompat.checkSelfPermission(context, "com.termux.permission.RUN_COMMAND") == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingLocalControl = action
            runCommandPermissionLauncher?.launch("com.termux.permission.RUN_COMMAND")
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { dev.minios.ocremote.ui.components.AppSnackbarHost(localSnackbar) },
        bottomBar = { dev.minios.ocremote.ui.components.UpdateTransferBar(uiState.updateState,
            onCancel = viewModel::cancelUpdateDownload, onDismiss = viewModel::dismissUpdateError,
            onRetry = { (uiState.updateState as? UpdateState.Error)?.release?.let(viewModel::prepareInstall) },
            onInstall = { (uiState.updateState as? UpdateState.ReadyToInstall)?.let { launchInstaller(it.apkPath) } }) },
        topBar = {
            if (!desktopMode) TopAppBar(
                title = { Text(stringResource(R.string.sync_conflict_area_servers), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = {
                    dev.minios.ocremote.ui.components.SessionTabsButton(openTabCount, onOpenTabs)
                    var expanded by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { expanded = true }) {
                            Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options))
                        }
                        DropdownMenu(expanded, { expanded = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.home_add_server)) },
                                leadingIcon = { Icon(Lucide.Plus, null) }, onClick = { expanded = false; viewModel.showAddServerDialog() })
                            DropdownMenuItem(text = { Text(stringResource(R.string.downloads_title)) },
                                leadingIcon = { Icon(Lucide.FolderDown, null) }, onClick = { expanded = false; openDownloads() })
                            DropdownMenuItem(text = { Text(stringResource(R.string.settings_title)) },
                                leadingIcon = { Icon(Lucide.Settings, null) }, onClick = { expanded = false; onNavigateToSettings() })
                            DropdownMenuItem(text = { Text(stringResource(R.string.about_title)) },
                                leadingIcon = { Icon(Lucide.Info, null) }, onClick = { expanded = false; onNavigateToAbout() })
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .padding(padding)
        ) {
            when {
                uiState.isLoading || uiState.hasFavoriteSessions == null -> {
                    PulsingDotsIndicator(
                        modifier = Modifier.align(Alignment.Center),
                        dotSize = 12.dp,
                        dotSpacing = 8.dp
                    )
                }
                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().readableContentWidth(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // Battery optimization warning banner
                        if (uiState.backgroundWakeLockEnabled && isBatteryOptimized) {
                            item(key = "__battery_banner") {
                                BatteryOptimizationBanner(
                                    onDisable = {
                                        val intent = if (dev.minios.ocremote.BuildConfig.IS_PLAY) {
                                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        } else Intent(
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                        context.startActivity(intent)
                                    }
                                )
                            }
                        }

                        if ((uiState.updateState is UpdateState.Available &&
                                uiState.updateState !is UpdateState.Downloading && uiState.updateState !is UpdateState.ReadyToInstall) ||
                            ((uiState.updateState as? UpdateState.Error)?.let { it.release == null } == true)) {
                            item(key = "__app_update") {
                                UpdateAvailableCard(
                                    onWhatsNew = onOpenUpdateDetails,
                                    updateState = uiState.updateState,
                                    onPrepareInstall = viewModel::prepareInstall,
                                    onOpenInstaller = launchInstaller,
                                    onCheckUpdates = viewModel::checkForUpdates,
                                    onOpenRelease = { releaseUrl ->
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(releaseUrl)),
                                        )
                                    },
                                )
                            }
                        }

                        if (uiState.hasFavoriteSessions == true && sessionFeatures.favorites) {
                            item(key = "__favorite_sessions") {
                                FavoritesCard(onClick = onNavigateToCrossServerSessions)
                            }
                        }

                        if (dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME && uiState.showLocalRuntime) {
                            item(key = "__local_runtime") {
                                LocalRuntimeCard(
                                    control = uiState.localControl,
                                    onRuntime = { localRuntimeAction = null; showLocalRuntimeDialog = true },
                                    onLaunchOptions = { showLocalLaunchOptionsDialog = true },
                                    onMaintenance = { localRuntimeAction = it; showLocalRuntimeDialog = true },
                                    hasIssue = uiState.localControlOutcomeIsError || uiState.localProbeFailure != null ||
                                        (uiState.localControlOutcomeMessage == null && uiState.localControlMessage != null) ||
                                        uiState.localRuntimeStatus == LocalRuntimeStatus.Error,
                                    onCheck = { requestLocalControl(viewModel::checkLocalInstallation) },
                                    checkRequested = uiState.localCheckRequested,
                                    termuxInstalled = uiState.termuxInstalled,
                                    runtimeStatus = uiState.localRuntimeStatus,
                                    localServerConnected = localServer?.id in uiState.connectedServerIds,
                                    localServerConnecting = localServer?.id in uiState.connectingServerIds,
                                    showLocalServerSettings = localServer?.id in uiState.serverSettingsReadyIds,
                                    onStart = { requestRunCommandPermissionAndStartLocal() },
                                    onStop = { requestLocalControl { viewModel.stopLocalServer(context) } },
                                    onOpenLocalSessions = {
                                        if (localServer == null) Toast.makeText(context, R.string.local_runtime_start_first, Toast.LENGTH_LONG).show()
                                        localServer?.let { server ->
                                            onNavigateToSessions(
                                                server.url,
                                                server.username,
                                                server.password ?: "",
                                                server.displayName,
                                                server.id,
                                            )
                                        }
                                    },
                                    onOpenLocalServerSettings = {
                                        if (localServer == null) Toast.makeText(context, R.string.local_runtime_start_first, Toast.LENGTH_LONG).show()
                                        localServer?.let { server ->
                                            onNavigateToServerSettings(
                                                server.url,
                                                server.username,
                                                server.password ?: "",
                                                server.displayName,
                                                server.id,
                                            )
                                        }
                                    },
                                    onInstallTermux = {
                                        val intent = Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse("https://f-droid.org/packages/com.termux/")
                                        )
                                        context.startActivity(intent)
                                    },
                                )
                            }
                        }

                        if (visibleRemoteServers.isEmpty()) {
                            item(key = "__empty_servers") {
                                val hasLocalCard = uiState.showLocalRuntime
                                EmptyServersView(
                                    onAddServer = { viewModel.showAddServerDialog() },
                                    modifier = if (hasLocalCard) {
                                        Modifier.fillParentMaxHeight(0.5f)
                                    } else {
                                        Modifier.fillParentMaxHeight(0.8f)
                                    }
                                )
                            }
                        }

                        itemsIndexed(
                            visibleRemoteServers,
                            key = { _, server -> serverReorderKey(server.id) },
                        ) { _, server ->
                            ReorderableItem(reorderableState, key = serverReorderKey(server.id)) { isDragged ->
                                val interactionSource = remember(server.id) { MutableInteractionSource() }
                                ServerCard(
                                    modifier = Modifier
                                        .longPressDraggableHandle(
                                            interactionSource = interactionSource,
                                            onDragStarted = {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                originalDragServerIds = remoteServers.map(ServerConfig::id)
                                                draggedServers = remoteServers
                                            },
                                            onDragStopped = {
                                                val reorderedIds = draggedServers.orEmpty().map(ServerConfig::id)
                                                if (reorderedIds.isNotEmpty() && reorderedIds != originalDragServerIds) {
                                                    viewModel.setServerOrder(originalDragServerIds, reorderedIds)
                                                }
                                                draggedServers = null
                                                originalDragServerIds = emptyList()
                                            },
                                        )
                                        .graphicsLayer {
                                            if (isDragged) {
                                                scaleX = 1.015f
                                                scaleY = 1.015f
                                                shadowElevation = 8.dp.toPx()
                                            }
                                        },
                                    server = server,
                                    isConnected = server.id in uiState.connectedServerIds,
                                    isConnecting = server.id in uiState.connectingServerIds,
                                    connectionError = uiState.connectionErrors[server.id],
                                    showServerSettings = server.id in uiState.serverSettingsReadyIds,
                                    onConnect = { requestNotificationPermissionAndConnect(server.id) },
                                    onDisconnect = { viewModel.disconnectFromServer(server.id) },
                                    onOpenSessions = {
                                        onNavigateToSessions(
                                            server.url,
                                            server.username,
                                            server.password ?: "",
                                            server.displayName,
                                            server.id
                                        )
                                    },
                                    onServerSettings = {
                                        onNavigateToServerSettings(
                                            server.url,
                                            server.username,
                                            server.password ?: "",
                                            server.displayName,
                                            server.id
                                        )
                                    },
                                    onEdit = { viewModel.showEditServerDialog(server) },
                                    onDelete = { viewModel.deleteServer(server.id) },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Add/Edit Server Dialog
        if (serverForm.visible) key(serverForm.generation) {
            val formGeneration = serverForm.generation
            ServerDialog(
                server = serverForm.editingServer,
                saving = serverForm.isSaving,
                saveFailed = serverForm.saveStatus == ServerFormSaveStatus.ERROR,
                onDismiss = { viewModel.hideServerDialog(formGeneration) },
                onPair = viewModel::redeemPairing,
                onSave = { name, url, username, password, autoConnect ->
                    viewModel.saveServer(name, url, username, password, autoConnect, formGeneration)
                }
            )
        }

        if (dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME && showLocalLaunchOptionsDialog) {
            LocalServerLaunchOptionsDialog(
                enabled = uiState.localProxyEnabled,
                proxyUrl = uiState.localProxyUrl,
                noProxyList = uiState.localProxyNoProxy,
                allowLanAccess = uiState.localServerAllowLan,
                v2 = uiState.localControl.installed.channel == dev.minios.ocremote.domain.model.LocalServerChannel.V2,
                serverUsername = uiState.localServerUsername,
                serverPassword = uiState.localServerPassword,
                runInBackground = uiState.localServerRunInBackground,
                autoStart = uiState.localServerAutoStart,
                startupTimeoutSec = uiState.localServerStartupTimeoutSec,
                onDismiss = { showLocalLaunchOptionsDialog = false },
                onSave = { proxyEnabled, savedProxyUrl, savedNoProxyList, savedAllowLan, username, password, background, savedAutoStart, timeout ->
                    viewModel.saveLocalLaunchOptions(proxyEnabled, savedProxyUrl, savedNoProxyList, savedAllowLan,
                        username, password, background, savedAutoStart, timeout)
                    showLocalLaunchOptionsDialog = false
                },
            )
        }

        if (dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME && showLocalErrorDialog) {
            LocalRuntimeErrorDialog(uiState.localControlIssue, uiState.localControlOutcomeMessage,
                onCheck = { showLocalErrorDialog = false; requestLocalControl(viewModel::checkLocalInstallation) },
                onOpenTermux = { viewModel.setupLocalServer(context) },
                onDismiss = { showLocalErrorDialog = false })
        }
        if (dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME && showLocalRuntimeDialog) {
            val lifecycleBusy = uiState.localRuntimeStatus == LocalRuntimeStatus.Starting ||
                uiState.localRuntimeStatus == LocalRuntimeStatus.Stopping
            LocalRuntimeDialog(
                state = uiState.localControl.copy(busy = uiState.localControl.busy || lifecycleBusy),
                message = uiState.localControlMessage ?: uiState.localRuntimeMessage,
                probeFailure = uiState.localProbeFailure,
                checkedAtMillis = uiState.localCheckedAtMillis,
                availableBytes = uiState.localAvailableBytes,
                residentBytes = uiState.localResidentBytes,
                onInformation = { viewModel.refreshLocalRuntimeState(includeMemory = true) },
                messageIsError = uiState.localControlOutcomeIsError ||
                    (uiState.localControlOutcomeMessage == null && (uiState.localControlMessage != null || uiState.localRuntimeMessage != null)),
                canCancelWait = !lifecycleBusy,
                onSelect = viewModel::selectLocalChannel,
                onCheck = { requestLocalControl(viewModel::checkLocalInstallation) },
                onRun = { action, snapshot, target -> requestLocalControl { viewModel.maintainLocalRuntime(action, snapshot, target) } },
                onCopy = {
                    clipboardManager.setText(AnnotatedString(it))
                    Toast.makeText(context, R.string.home_local_fix_command_copied, Toast.LENGTH_SHORT).show()
                },
                onOpenTermux = { viewModel.setupLocalServer(context) },
                onExternalMaintenance = viewModel::expectExternalLocalMaintenance,
                action = localRuntimeAction,
                onCancelWait = viewModel::cancelLocalControlWait,
                onDismiss = { showLocalRuntimeDialog = false },
            )
        }

    }
}

@Composable
private fun FavoritesCard(onClick: () -> Unit) {
    val isAmoled = isAmoledTheme()
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = AppCardShape,
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer,
        ),
        border = appAmoledBorder(alpha = 0.65f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                Lucide.Star,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(R.string.cross_sessions_favorites),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            Icon(
                forwardChevronIcon(),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun UpdateAvailableCard(
    onWhatsNew: () -> Unit,
    updateState: UpdateState,
    onPrepareInstall: (dev.minios.ocremote.data.update.AvailableUpdate) -> Unit,
    onOpenInstaller: (String) -> Unit,
    onCheckUpdates: () -> Unit,
    onOpenRelease: (String) -> Unit,
) {
    val release = when (updateState) {
        is UpdateState.Available -> updateState.release
        is UpdateState.Error -> updateState.release
        else -> return
    }
    val isAmoled = isAmoledTheme()
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = AppCardShape,
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.primaryContainer,
        ),
        border = appAmoledBorder(),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Lucide.Download,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.update_available_title), style = MaterialTheme.typography.titleSmall)
                Text(
                    when (updateState) {
                        is UpdateState.Downloading -> updateState.progressPercent?.let {
                            stringResource(R.string.update_downloading_percent, it)
                        } ?: stringResource(R.string.update_downloading)

                        is UpdateState.Error -> if (release != null) {
                            stringResource(R.string.update_prepare_error)
                        } else {
                            stringResource(R.string.update_error)
                        }

                        else -> stringResource(R.string.update_available_message, requireNotNull(release).versionName)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (release != null) TextButton(onClick = onWhatsNew) {
                Text(stringResource(R.string.update_whats_new))
            }
            when (updateState) {
                is UpdateState.Downloading -> TextButton(
                    onClick = {},
                    enabled = false,
                ) { Text(stringResource(R.string.update_downloading)) }

                is UpdateState.ReadyToInstall -> TextButton(
                    onClick = { onOpenInstaller(updateState.apkPath) },
                ) { Text(stringResource(R.string.update_opening_installer)) }

                is UpdateState.Available -> AppPrimaryButton(
                    onClick = {
                        val availableRelease = requireNotNull(release)
                        if (UpdatePolicy.isInstallable(availableRelease)) onPrepareInstall(availableRelease)
                        else onOpenRelease(availableRelease.releaseUrl)
                    },
                ) {
                    Text(
                        stringResource(
                            if (UpdatePolicy.isInstallable(requireNotNull(release))) {
                                R.string.update_install_short
                            } else {
                                R.string.update_open_release
                            },
                        ),
                    )
                }

                is UpdateState.Error -> AppPrimaryButton(
                    onClick = {
                        if (release == null) onCheckUpdates()
                        else if (UpdatePolicy.isInstallable(release)) onPrepareInstall(release)
                        else onOpenRelease(release.releaseUrl)
                    },
                ) {
                    Text(
                        stringResource(
                            when {
                                release == null -> R.string.about_check_updates
                                UpdatePolicy.isInstallable(release) -> R.string.update_retry
                                else -> R.string.update_open_release
                            },
                        ),
                    )
                }

                else -> Unit
            }
        }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalRuntimeCard(
    control: dev.minios.ocremote.domain.model.LocalRuntimeControlState,
    onRuntime: () -> Unit,
    termuxInstalled: Boolean,
    runtimeStatus: LocalRuntimeStatus,
    localServerConnected: Boolean,
    localServerConnecting: Boolean,
    showLocalServerSettings: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenLocalSessions: () -> Unit,
    onOpenLocalServerSettings: () -> Unit,
    onInstallTermux: () -> Unit,
    onLaunchOptions: () -> Unit = onRuntime,
    onMaintenance: (dev.minios.ocremote.domain.model.LocalRuntimeMaintenance) -> Unit = {},
    hasIssue: Boolean = false,
    onCheck: () -> Unit = onRuntime,
    checkRequested: Boolean = false,
) {
    val changing = runtimeStatus == LocalRuntimeStatus.Starting || runtimeStatus == LocalRuntimeStatus.Stopping
    val running = runtimeStatus == LocalRuntimeStatus.Running || control.ownedRunning || control.legacyRunning ||
        control.runningVersion != null || control.processState in listOf("owned", "running") || localServerConnected
    val isAmoled = isAmoledTheme()
    val contentColor = if (isAmoled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    val version = control.runningVersion ?: control.installed.version
    val branch = dev.minios.ocremote.domain.model.LocalServerChannel.fromVersion(version)
    val summary = when {
        version != null && branch != null -> stringResource(R.string.local_runtime_version_summary, version, branch.name)
        control.checking -> stringResource(R.string.local_runtime_checking_short)
        runtimeStatus == LocalRuntimeStatus.Error -> stringResource(R.string.local_runtime_check_failed_short)
        control.installed.presence == dev.minios.ocremote.domain.model.LocalRuntimePresence.MISSING ->
            stringResource(R.string.home_local_status_needs_setup)
        else -> null
    }
    var menuOpen by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = AppCardShape,
        colors = CardDefaults.cardColors(containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
        border = appAmoledBorder(alpha = 0.65f),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.home_local_server_title),
                        style = MaterialTheme.typography.titleMedium, color = contentColor)
                    if (summary != null) Text(summary, style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.7f))
                }
                IconButton(onClick = onLaunchOptions) {
                    Icon(Lucide.SlidersHorizontal, stringResource(R.string.home_local_launch_options), tint = contentColor)
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        BadgedBox(badge = { if (hasIssue) Badge(containerColor = MaterialTheme.colorScheme.error) }) {
                            Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options), tint = contentColor)
                        }
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false },
                        modifier = Modifier.appPopupBorder(), containerColor = appPopupContainerColor()) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.server_settings_title)) },
                            leadingIcon = { Icon(Lucide.Settings, null) },
                            onClick = { menuOpen = false; onOpenLocalServerSettings() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.local_runtime_update_opencode)) },
                            leadingIcon = { Icon(Lucide.Download, null) },
                            onClick = { menuOpen = false; onMaintenance(dev.minios.ocremote.domain.model.LocalRuntimeMaintenance.UPDATE) })
                        if (control.installed.channel != dev.minios.ocremote.domain.model.LocalServerChannel.V2) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.local_runtime_switch)) },
                                leadingIcon = { Icon(Lucide.ArrowUp, null) },
                                onClick = { menuOpen = false; onMaintenance(dev.minios.ocremote.domain.model.LocalRuntimeMaintenance.UPGRADE_V2) })
                        }
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(stringResource(R.string.local_runtime_check)) },
                            leadingIcon = { Icon(Lucide.RefreshCw, null) },
                            enabled = !control.checking && !control.busy,
                            onClick = { menuOpen = false; onCheck() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.local_runtime_more_actions)) },
                            leadingIcon = {
                                Icon(if (hasIssue) Lucide.CircleAlert else Lucide.Wrench, null,
                                    tint = if (hasIssue) MaterialTheme.colorScheme.error else LocalContentColor.current)
                            }, onClick = { menuOpen = false; onRuntime() })
                    }
                }
            }
            if (control.busy || (checkRequested && control.checking)) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    !termuxInstalled -> AppSecondaryButton(onClick = onInstallTermux,
                        modifier = Modifier.fillMaxWidth(), outlined = true) {
                        Icon(Lucide.Download, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.home_local_install_termux))
                    }
                    changing -> AppSecondaryButton(onClick = {}, enabled = false,
                        modifier = Modifier.fillMaxWidth(), destructive = runtimeStatus == LocalRuntimeStatus.Stopping, outlined = true) {
                        dev.minios.ocremote.ui.components.LoadingIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(if (runtimeStatus == LocalRuntimeStatus.Starting)
                            R.string.home_local_status_starting else R.string.home_local_status_stopping))
                    }
                    running -> {
                        AppPrimaryButton(onClick = onOpenLocalSessions, modifier = Modifier.fillMaxWidth()) {
                            Icon(Lucide.MessageCircle, null, Modifier.size(18.dp).mirrorForRtl())
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.home_local_open_sessions))
                        }
                        AppSecondaryButton(onClick = onStop, enabled = !control.busy,
                            modifier = Modifier.fillMaxWidth(), destructive = true, outlined = true) {
                            Text(stringResource(R.string.home_local_stop))
                        }
                    }
                    control.installed.version != null -> AppPrimaryButton(onClick = onStart, enabled = !control.busy,
                        modifier = Modifier.fillMaxWidth()) {
                        Icon(Lucide.Play, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.home_local_start))
                    }
                    control.installed.presence == dev.minios.ocremote.domain.model.LocalRuntimePresence.MISSING ->
                        AppPrimaryButton(onClick = { onMaintenance(dev.minios.ocremote.domain.model.LocalRuntimeMaintenance.INSTALL) },
                            modifier = Modifier.fillMaxWidth()) {
                            Icon(Lucide.Wrench, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.home_local_setup))
                        }
                    control.checking -> dev.minios.ocremote.ui.components.ConnectionIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    else -> AppSecondaryButton(onClick = onCheck, modifier = Modifier.fillMaxWidth(), outlined = true) {
                        Icon(Lucide.RefreshCw, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.local_runtime_check))
                    }
                }
                if (!running && runtimeStatus == LocalRuntimeStatus.Error && control.canStop) {
                    AppSecondaryButton(onClick = onStop, enabled = !control.busy,
                        modifier = Modifier.fillMaxWidth(), destructive = true, outlined = true) {
                        Text(stringResource(R.string.home_local_stop))
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyServersView(
    onAddServer: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Icon(
                imageVector = Lucide.Plus,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            )
            Text(
                text = stringResource(R.string.home_no_servers),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                textAlign = TextAlign.Center
            )
            AppPrimaryButton(onClick = onAddServer) {
                Icon(Lucide.Plus, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.home_add_server))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerCard(
    modifier: Modifier = Modifier,
    server: ServerConfig,
    isConnected: Boolean,
    isConnecting: Boolean,
    connectionError: String?,
    showServerSettings: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenSessions: () -> Unit,
    onServerSettings: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }
    var showDeleteConfirmation by remember { mutableStateOf(false) }
    val isAmoled = isAmoledTheme()
    val cardContainerColor = if (isAmoled) {
        Color.Black
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val cardContentColor = if (isConnected && !isAmoled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = AppCardShape,
        colors = CardDefaults.cardColors(
            containerColor = cardContainerColor
        ),
        border = if (isAmoled) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
        } else {
            null
        }
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header row: name, URL, status, menu
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = server.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = cardContentColor
                    )
                    Text(
                        text = server.url,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cardContentColor.copy(alpha = 0.7f)
                    )
                    if (isConnected) {
                        Text(
                            text = stringResource(R.string.home_server_health_good),
                            style = MaterialTheme.typography.labelSmall,
                            color = StatusConnected
                        )
                    } else if (isConnecting) {
                        Text(
                            text = stringResource(R.string.home_connecting),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (showServerSettings) {
                        IconButton(onClick = onServerSettings) {
                            Icon(Lucide.Settings, contentDescription = stringResource(R.string.server_settings_title))
                        }
                    }
                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Lucide.EllipsisVertical, contentDescription = stringResource(R.string.more_options))
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                            modifier = Modifier.appPopupBorder(),
                            containerColor = appPopupContainerColor(),
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.home_edit)) },
                                onClick = {
                                    showMenu = false
                                    onEdit()
                                },
                                leadingIcon = {
                                    Icon(Lucide.Pencil, contentDescription = null)
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(R.string.server_delete),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    showDeleteConfirmation = true
                                },
                                leadingIcon = {
                                    Icon(
                                        Lucide.Trash2,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                }
                            )
                        }
                    }
                }
            }

            // Connection error
            if (connectionError != null) {
                Text(
                    text = connectionError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            if (isConnected) {
                AppPrimaryButton(
                    onClick = onOpenSessions,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        Lucide.MessageCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp).mirrorForRtl(),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.sessions_title), maxLines = 1)
                }
            } else {
                AppPrimaryButton(
                    onClick = onConnect,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isConnecting,
                ) {
                    if (isConnecting) {
                        dev.minios.ocremote.ui.components.ConnectionIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = if (isAmoled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.home_connecting))
                    } else {
                        Icon(Lucide.Play, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.home_connect))
                    }
                }
            }
            if (isConnected || isConnecting) {
                AppSecondaryButton(
                    onClick = onDisconnect,
                    modifier = Modifier.fillMaxWidth(),
                    destructive = true,
                    outlined = true,
                ) {
                    Icon(Lucide.X, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (isConnected) R.string.home_disconnect else R.string.cancel), maxLines = 1)
                }
            }
        }
    }

    if (showDeleteConfirmation) {
        AppDialog(onDismissRequest = { showDeleteConfirmation = false }) {
            Text(
                text = stringResource(R.string.server_delete_confirm_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp),
            )
            Text(
                text = stringResource(R.string.server_delete_confirm_message, server.displayName),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                AppSecondaryButton(
                    onClick = { showDeleteConfirmation = false },
                    outlined = true,
                ) {
                    Text(stringResource(R.string.cancel))
                }
                AppPrimaryButton(
                    onClick = {
                        showDeleteConfirmation = false
                        onDelete()
                    },
                    destructive = true,
                ) {
                    Text(stringResource(R.string.server_delete))
                }
            }
        }
    }
}

@Composable
private fun BatteryOptimizationBanner(
    onDisable: () -> Unit
) {
    val isAmoled = isAmoledTheme()
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.errorContainer,
        ),
        border = if (isAmoled) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f))
        } else null,
        shape = AppCardShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Lucide.BatteryWarning,
                contentDescription = null,
                tint = if (isAmoled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(24.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_battery_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (isAmoled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = stringResource(R.string.home_battery_message),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isAmoled) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                    },
                )
            }
            AppPrimaryButton(onClick = onDisable) {
                Text(stringResource(R.string.home_fix))
            }
        }
    }
}

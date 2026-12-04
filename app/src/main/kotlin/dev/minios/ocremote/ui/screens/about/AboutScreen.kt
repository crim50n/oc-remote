package dev.minios.ocremote.ui.screens.about
import dev.minios.ocremote.ui.components.readableContentWidth

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.R
import dev.minios.ocremote.data.update.UpdateState
import dev.minios.ocremote.data.update.UpdatePolicy
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.rememberUpdateInstallLauncher
import androidx.hilt.navigation.compose.hiltViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    showTopBar: Boolean = true,
    onOpenUpdateDetails: () -> Unit = {},
    onNavigateBack: () -> Unit = {},
    viewModel: AboutViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    fun openLink(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { dev.minios.ocremote.logging.AppLogger.e("About", "Unable to open link", it) }
    }
    val version = BuildConfig.VERSION_NAME
    val updateState by viewModel.updateState.collectAsState()
    val launchInstaller = rememberUpdateInstallLauncher(viewModel::installerLaunched)
    val isAmoled = isAmoledTheme()
    val cardColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer

    val readyUpdate = updateState as? UpdateState.ReadyToInstall
    val lifecycleState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(readyUpdate?.apkPath, lifecycleState) {
        if (lifecycleState == androidx.lifecycle.Lifecycle.State.RESUMED) readyUpdate?.let { launchInstaller(it.apkPath) }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        bottomBar = { dev.minios.ocremote.ui.components.UpdateTransferBar(updateState,
            onCancel = viewModel::cancelUpdateDownload, onDismiss = viewModel::dismissUpdateError,
            onRetry = { (updateState as? UpdateState.Error)?.release?.let(viewModel::prepareInstall) },
            onInstall = { (updateState as? UpdateState.ReadyToInstall)?.let { launchInstaller(it.apkPath) } }) },
        topBar = {
            if (showTopBar) TopAppBar(
                title = { Text(stringResource(R.string.about_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            backIcon(),
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .padding(padding)
                .readableContentWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AboutIdentity(version)

            Spacer(Modifier.height(24.dp))

            if (!dev.minios.ocremote.distribution.DistributionPolicy.SELF_UPDATE) {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = AppCardShape,
                    colors = CardDefaults.outlinedCardColors(containerColor = cardColor),
                    border = appAmoledBorder() ?: BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.about_updates_title)) },
                        leadingContent = { Icon(Lucide.Download, contentDescription = null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    Text(stringResource(R.string.play_updates_description), modifier = Modifier.padding(16.dp))
                    TextButton(onClick = {
                        openLink(dev.minios.ocremote.distribution.DistributionPolicy.PLAY_LISTING)
                    }, modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(stringResource(R.string.play_open_listing))
                    }
                }
            } else OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = AppCardShape,
                colors = CardDefaults.outlinedCardColors(containerColor = cardColor),
                border = appAmoledBorder() ?: BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                ListItem(
                    headlineContent = {
                        Text(stringResource(when (val state = updateState) {
                             UpdateState.Idle -> R.string.about_updates_title
                             UpdateState.Checking -> R.string.update_checking
                             UpdateState.UpToDate -> R.string.update_up_to_date
                             is UpdateState.Downloading -> R.string.update_downloading
                             is UpdateState.ReadyToInstall -> R.string.update_opening_installer
                             is UpdateState.Available -> R.string.update_available_title
                            is UpdateState.Error -> if (state.release != null) R.string.update_available_title else R.string.about_updates_title
                        }))
                    },
                    supportingContent = {
                        if (updateState != UpdateState.Checking && updateState != UpdateState.UpToDate) {
                        Text(
                            when (val state = updateState) {
                                UpdateState.Idle -> stringResource(R.string.about_check_updates_desc)
                                UpdateState.Checking, UpdateState.UpToDate -> ""
                                is UpdateState.Downloading -> stringResource(R.string.update_available_message, state.release.versionName)
                                is UpdateState.ReadyToInstall -> stringResource(R.string.update_available_message, state.release.versionName)
                                is UpdateState.Available -> stringResource(R.string.update_available_message, state.release.versionName)
                                is UpdateState.Error -> if (state.release != null) {
                                    stringResource(R.string.update_prepare_error)
                                } else {
                                    stringResource(R.string.update_error)
                                }
                            },
                        )
                        }
                    },
                    leadingContent = { Icon(Lucide.Download, contentDescription = null) },
                    trailingContent = {
                        if (updateState == UpdateState.Checking) {
                            dev.minios.ocremote.ui.components.LoadingIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                val buttonModifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)
                if (updateState is UpdateState.Available || (updateState as? UpdateState.Error)?.release != null) {
                    TextButton(onClick = onOpenUpdateDetails, modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(stringResource(R.string.update_whats_new))
                    }
                }
                if ((updateState is UpdateState.Available && updateState !is UpdateState.Downloading &&
                        updateState !is UpdateState.ReadyToInstall) || (updateState as? UpdateState.Error)?.release != null) {
                    TextButton(onClick = viewModel::checkForUpdates, modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(stringResource(R.string.about_check_updates))
                    }
                }
                when (val state = updateState) {
                    UpdateState.Idle, UpdateState.UpToDate -> AppPrimaryButton(
                        onClick = viewModel::checkForUpdates,
                        modifier = buttonModifier,
                    ) { Text(stringResource(R.string.about_check_updates)) }

                    UpdateState.Checking -> AppPrimaryButton(
                        onClick = {},
                        enabled = false,
                        modifier = buttonModifier,
                    ) { Text(stringResource(R.string.about_check_updates)) }

                    is UpdateState.Downloading, is UpdateState.ReadyToInstall -> Unit

                    is UpdateState.Available -> AppPrimaryButton(
                        onClick = {
                            if (UpdatePolicy.isInstallable(state.release)) {
                                viewModel.prepareInstall(state.release)
                            } else {
                                openLink(state.release.releaseUrl)
                            }
                        },
                        modifier = buttonModifier,
                    ) {
                        Text(
                            stringResource(
                                if (UpdatePolicy.isInstallable(state.release)) {
                                    R.string.update_download_and_install
                                } else {
                                    R.string.update_open_release
                                },
                            ),
                        )
                    }

                    is UpdateState.Error -> if (state.release == null) AppPrimaryButton(
                        onClick = viewModel::checkForUpdates,
                        modifier = buttonModifier,
                    ) {
                        Text(stringResource(R.string.about_check_updates))
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // Links
            val githubUrl = stringResource(R.string.about_github_url)

            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = AppCardShape,
                colors = CardDefaults.outlinedCardColors(
                    containerColor = cardColor,
                ),
                border = appAmoledBorder() ?: BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                AboutLink(
                    title = stringResource(R.string.about_github),
                    subtitle = githubUrl,
                    icon = Lucide.Code,
                    onClick = { openLink(githubUrl) },
                )

                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                )

                val openCodeUrl = stringResource(R.string.about_opencode_url)
                AboutLink(
                    title = stringResource(R.string.about_opencode),
                    subtitle = openCodeUrl,
                    icon = Lucide.Terminal,
                    onClick = { openLink(openCodeUrl) },
                )

                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                )

                AboutLink(
                    title = stringResource(R.string.about_license),
                    subtitle = stringResource(R.string.about_license_value),
                    icon = Lucide.FileText,
                    onClick = { openLink("https://github.com/crim50n/oc-remote/blob/HEAD/LICENSE") },
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
internal fun AboutIdentity(version: String) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_oc_remote_logo),
            contentDescription = null,
            modifier = Modifier.size(80.dp).clip(RoundedCornerShape(18.dp)),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.about_version, version),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.about_description),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.about_unofficial),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun AboutLink(title: String, subtitle: String, icon: ImageVector, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle, style = MaterialTheme.typography.bodySmall) },
        leadingContent = { Icon(icon, contentDescription = null) },
        trailingContent = {
            Icon(
                Lucide.ExternalLink,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
        },
        modifier = Modifier.clickable(onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

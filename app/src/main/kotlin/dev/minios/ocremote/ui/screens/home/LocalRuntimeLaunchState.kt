package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.data.repository.LocalRuntimeLaunchConfiguration

internal fun HomeUiState.localLaunchConfiguration() = LocalRuntimeLaunchConfiguration(
    localControl.selected, localProxyEnabled, localProxyUrl, localProxyNoProxy,
    localServerAllowLan,
    if (localControl.installed.channel == dev.minios.ocremote.domain.model.LocalServerChannel.V2) "opencode" else localServerUsername,
    localServerPassword,
    localServerRunInBackground, localServerStartupTimeoutSec,
)

internal fun HomeUiState.isCurrentLocalLaunch(captured: HomeUiState): Boolean =
    localLaunchRevision == captured.localLaunchRevision && localLaunchConfiguration() == captured.localLaunchConfiguration()

internal fun updateLocalLaunchConfiguration(
    before: HomeUiState,
    change: (HomeUiState) -> HomeUiState,
): HomeUiState {
    val after = change(before)
    return if (before.localLaunchConfiguration() != after.localLaunchConfiguration()) {
        after.copy(localLaunchRevision = before.localLaunchRevision + 1)
    } else after
}

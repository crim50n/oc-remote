package dev.minios.ocremote.ui.screens.about

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.update.UpdateRepository
import dev.minios.ocremote.data.update.UpdateState
import dev.minios.ocremote.data.update.AvailableUpdate
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AboutViewModel @Inject constructor(
    private val updateRepository: UpdateRepository,
) : ViewModel() {
    val updateState: StateFlow<UpdateState> = updateRepository.state
    private var checkJob: Job? = null

    init {
        viewModelScope.launch { updateRepository.restore() }
    }

    fun checkForUpdates() {
        if (checkJob?.isActive == true || updateState.value == UpdateState.Checking) return
        checkJob = viewModelScope.launch { updateRepository.check(manual = true) }
    }

    fun prepareInstall(release: AvailableUpdate) {
        viewModelScope.launch { updateRepository.prepareInstall(release) }
    }

    fun cancelUpdateDownload() = updateRepository.cancelDownload()
    fun dismissUpdateError() = updateRepository.dismissTransferError()

    fun installerLaunched() {
        updateRepository.markInstallerLaunched()
    }
}

package dev.minios.ocremote.ui.screens.server

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.minios.ocremote.data.voice.PhoneSubscriptionRepository
import dev.minios.ocremote.data.voice.PhoneSubscriptionState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import dev.minios.ocremote.logging.AppLogger as Log

/** Nonsecret screen/call-owner projection. Account/model changes never follow successful login automatically. */
internal class VoiceSubscriptionAccess(
    private val scope: CoroutineScope,
    private val repository: PhoneSubscriptionRepository,
    private val context: Context,
    private val selectedAccount: () -> String,
    private val invalidateCall: () -> Unit,
) {
    private val _state = MutableStateFlow(PhoneSubscriptionState())
    val state = _state.asStateFlow()
    private var catalogJob: Job? = null
    private var generation = 0L
    private var signInJob: Job? = null

    init {
        scope.launch {
            repository.state.collect { status ->
                val previous = _state.value
                val key = selectedAccount()
                project(status)
                if (previous.accounts.any { it.key == key && it.signedIn } &&
                    status.accounts.none { it.key == key && it.signedIn }) {
                    cancelCatalog()
                    invalidateCall()
                }
                if (status.accounts.any { it.key == key && it.signedIn && it.planEnabled } &&
                    previous.accounts.none { it.key == key && it.signedIn && it.planEnabled } &&
                    signInJob?.isActive != true) refresh()
            }
        }
        scope.launch { repository.inspect() }
    }
    private fun project(status: PhoneSubscriptionState = repository.state.value) {
        val previous = _state.value
        val key = selectedAccount()
        _state.value = status.copy(catalogAccount = previous.catalogAccount, models = previous.models,
            loadingModels = previous.loadingModels,
            error = status.error.takeIf { status.errorAccount == null || status.errorAccount == key },
            remoteRevocationUnconfirmed = status.remoteRevocationUnconfirmed && status.revocationAccount == key)
    }

    fun signIn(key: String?) {
        signInJob?.cancel()
        signInJob = scope.launch {
            repository.signIn(key, dev.minios.ocremote.data.voice.PhoneSubscriptionPage(
                receivedTitle = context.getString(dev.minios.ocremote.R.string.voice_auth_received),
                successTitle = context.getString(dev.minios.ocremote.R.string.voice_auth_success),
                successMessage = context.getString(dev.minios.ocremote.R.string.voice_auth_success_hint),
                failureTitle = context.getString(dev.minios.ocremote.R.string.voice_auth_failure),
                failureMessage = context.getString(dev.minios.ocremote.R.string.voice_auth_failure_hint),
                returnLabel = context.getString(dev.minios.ocremote.R.string.voice_auth_return),
                closeMessage = context.getString(dev.minios.ocremote.R.string.voice_auth_close_tab),
                appPackage = context.packageName,
            )) { url ->
                withContext(Dispatchers.Main.immediate) {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            refresh()
        }
    }
    fun cancelSignIn() { signInJob?.cancel() }
    fun signOut(key: String) {
        invalidateCall()
        cancelCatalog()
        scope.launch {
            try { repository.signOut(key) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { Log.e("PhoneSubscription", "Unable to persist local sign-out") }
        }
    }
    fun dismissWelcome(key: String) {
        scope.launch {
            try { repository.welcomeDismissed(key) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { Log.e("PhoneSubscription", "Unable to save welcome acknowledgement") }
        }
    }
    fun refresh() {
        project()
        cancelCatalog()
        val key = selectedAccount()
        if (_state.value.accounts.none { it.key == key && it.signedIn && it.planEnabled }) return
        val token = generation
        _state.update { it.copy(loadingModels = true, error = null) }
        catalogJob = scope.launch {
            try {
                val models = repository.catalog(key)
                ensureActive()
                if (token == generation && selectedAccount() == key)
                    _state.update { it.copy(catalogAccount = key, models = models) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // The repository records the attributed, redacted failure once; do not duplicate it.
                if (token == generation) _state.update { it.copy(error = "CATALOG") }
            } finally { if (token == generation) _state.update { it.copy(loadingModels = false) } }
        }
    }
    private fun cancelCatalog() {
        generation++
        catalogJob?.cancel()
        _state.update { it.copy(catalogAccount = null, models = emptyList(), loadingModels = false) }
    }
    fun close() { cancelSignIn(); cancelCatalog() }
}

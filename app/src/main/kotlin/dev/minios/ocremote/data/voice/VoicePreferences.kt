package dev.minios.ocremote.data.voice

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.voicePreferencesStore by preferencesDataStore("voice_preferences")

/** Nonsecret voice choices and legacy model preferences. Never stores a target or credential/token. */
@Singleton
class VoicePreferences internal constructor(private val store: DataStore<Preferences>) {
    @Inject constructor(@ApplicationContext context: Context) : this(context.voicePreferencesStore)

    // Observe only the saved audio selection, without running the voice setup hydration or migration.
    internal val hasAudioModel = store.data
        .map { values -> values[PHONE_MODEL]?.let(::supportedLivePhoneModel) == true }
        .catch {
            Log.e("Voice", "Unable to inspect saved voice model preference")
            emit(false)
        }
        .distinctUntilChanged()

    suspend fun read(): VoicePreferenceSelection {
        val saved = store.data.first()
        // Audio is API-only. Retire old routing choices without substituting their server model
        // for the user's API model, and without reading or activating a credential.
        val values = if (saved[SOURCE] != null || saved[SERVER_MODEL] != null) store.edit {
            it.remove(SOURCE)
            it.remove(SERVER_MODEL)
        } else saved
        return VoicePreferenceSelection(phoneModel = values[PHONE_MODEL], options = VoiceOptions(
            voice = values[VOICE]?.takeIf { VoiceOptions.supportsVoice(it) } ?: VoiceOptions.DEFAULT_VOICE,
            standbyEnabled = values[STANDBY_ENABLED] ?: true,
            standbyIdleTimeoutSeconds = values[STANDBY_IDLE_TIMEOUT_SECONDS]?.takeIf {
                it in VoiceOptions.MIN_IDLE_TIMEOUT_SECONDS..VoiceOptions.MAX_IDLE_TIMEOUT_SECONDS
            } ?: VoiceOptions.DEFAULT_IDLE_TIMEOUT_SECONDS,
            responsesEnabled = values[RESPONSES_ENABLED] ?: true,
        ))
    }

    suspend fun model(value: String) {
        require(value.isNotBlank() && value.length <= 256)
        store.edit {
            it[PHONE_MODEL] = value
            it.remove(SOURCE)
            it.remove(SERVER_MODEL)
        }
    }

    /** Accept the Live default on Done if no supported exact Live choice is already saved. */
    internal suspend fun modelIfUnset(value: String): String {
        require(supportedLivePhoneModel(value))
        return requireNotNull(store.edit {
            if (it[PHONE_MODEL]?.let(::supportedLivePhoneModel) != true) {
                it[PHONE_MODEL] = value
                it.remove(SOURCE)
                it.remove(SERVER_MODEL)
            }
        }[PHONE_MODEL])
    }

    suspend fun options(value: VoiceOptions) {
        store.edit {
            it[VOICE] = value.voice
            it[STANDBY_ENABLED] = value.standbyEnabled
            it[STANDBY_IDLE_TIMEOUT_SECONDS] = value.standbyIdleTimeoutSeconds
            it[RESPONSES_ENABLED] = value.responsesEnabled
            it.remove(SOURCE)
            it.remove(SERVER_MODEL)
        }
    }

    suspend fun reasoning(): VoiceReasoningSelection {
        val values = store.data.first()
        val saved = values[REASONING_SOURCE]
        // Unknown persisted sources must not silently select another authentication path.
        val source = if (saved == null || saved == "SESSION_MODEL") VoiceReasoningSource.UNSELECTED else
            VoiceReasoningSource.entries.singleOrNull { it.name == saved }
                ?: throw IllegalStateException("Unsupported saved reasoning source")
        return VoiceReasoningSelection(source, values[REASONING_SERVER_MODEL].orEmpty(),
            values[REASONING_PHONE_MODEL].orEmpty(), values[REASONING_SERVER_PROVIDER].orEmpty(),
            values[REASONING_SUBSCRIPTION_ACCOUNT].orEmpty(),
            values.asMap().entries.filter { it.key.name.startsWith(SUBSCRIPTION_MODEL_PREFIX) }
                .associate { it.key.name.removePrefix(SUBSCRIPTION_MODEL_PREFIX) to (it.value as String) },
            phoneEndpoint = values[REASONING_PHONE_ENDPOINT]?.let(::normalizedVoiceTextEndpoint) ?: OPENAI_TEXT_ENDPOINT,
            phoneProtocol = values[REASONING_PHONE_PROTOCOL]?.let { saved -> VoiceTextProtocol.entries.single { it.name == saved } }
                ?: VoiceTextProtocol.RESPONSES)
    }

    suspend fun reasoning(value: VoiceReasoningSelection) {
        require(value.serverModel.length <= 256 && value.phoneModel.length <= 256 && value.serverProvider.length <= 256)
        require(normalizedVoiceTextEndpoint(value.phoneEndpoint) == value.phoneEndpoint)
        require(value.subscriptionAccount.length <= 64 && value.subscriptionModels.size <= 32)
        require(value.subscriptionModels.all { (account, model) ->
            account.matches(Regex("[a-zA-Z0-9-]{1,64}")) && model.length in 1..256
        })
        store.edit {
            it[REASONING_SOURCE] = value.source.name
            it[REASONING_SERVER_MODEL] = value.serverModel
            it[REASONING_PHONE_MODEL] = value.phoneModel
            it[REASONING_SERVER_PROVIDER] = value.serverProvider
            it[REASONING_SUBSCRIPTION_ACCOUNT] = value.subscriptionAccount
            if (value.phoneEndpoint == OPENAI_TEXT_ENDPOINT) it.remove(REASONING_PHONE_ENDPOINT)
            else it[REASONING_PHONE_ENDPOINT] = value.phoneEndpoint
            if (value.phoneProtocol == VoiceTextProtocol.RESPONSES) it.remove(REASONING_PHONE_PROTOCOL)
            else it[REASONING_PHONE_PROTOCOL] = value.phoneProtocol.name
            value.subscriptionModels.forEach { (account, model) ->
                it[stringPreferencesKey(SUBSCRIPTION_MODEL_PREFIX + account)] = model
            }
        }
    }

    private companion object {
        val SOURCE = stringPreferencesKey("source")
        val SERVER_MODEL = stringPreferencesKey("server_model")
        val PHONE_MODEL = stringPreferencesKey("phone_model")
        val VOICE = stringPreferencesKey("voice")
        val STANDBY_ENABLED = booleanPreferencesKey("standby_enabled")
        val STANDBY_IDLE_TIMEOUT_SECONDS = intPreferencesKey("standby_idle_timeout_seconds")
        val RESPONSES_ENABLED = booleanPreferencesKey("responses_enabled")
        val REASONING_SOURCE = stringPreferencesKey("reasoning_source")
        val REASONING_SERVER_MODEL = stringPreferencesKey("reasoning_server_model")
        val REASONING_PHONE_MODEL = stringPreferencesKey("reasoning_phone_model")
        val REASONING_SERVER_PROVIDER = stringPreferencesKey("reasoning_server_provider")
        val REASONING_PHONE_ENDPOINT = stringPreferencesKey("reasoning_phone_endpoint")
        val REASONING_PHONE_PROTOCOL = stringPreferencesKey("reasoning_phone_protocol")
        val REASONING_SUBSCRIPTION_ACCOUNT = stringPreferencesKey("reasoning_subscription_account")
        const val SUBSCRIPTION_MODEL_PREFIX = "reasoning_subscription_model_"
    }
}

data class VoicePreferenceSelection(
    val phoneModel: String? = null,
    val options: VoiceOptions = VoiceOptions(),
)

/** An old family alias or retired phone route is not an API model ID for the Live-only picker. */
internal fun VoicePreferenceSelection.forPhoneLive(): VoicePreferenceSelection =
    copy(phoneModel = phoneModel?.takeIf(::supportedLivePhoneModel))

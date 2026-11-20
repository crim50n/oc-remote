package dev.minios.ocremote.data.voice

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

private val Context.voicePreferencesStore by preferencesDataStore("voice_preferences")

/** Nonsecret media/reasoning model choices only. Never stores a target or credential/token. */
@Singleton
class VoicePreferences internal constructor(private val store: DataStore<Preferences>) {
    @Inject constructor(@ApplicationContext context: Context) : this(context.voicePreferencesStore)

    suspend fun read(): VoicePreferenceSelection {
        val values = store.data.first()
        val savedSource = values[SOURCE]
        val source = savedSource?.let { saved -> VoiceCredentialSource.entries.firstOrNull { it.name == saved } }
        return VoicePreferenceSelection(
            source = source ?: VoiceCredentialSource.SERVER_BROKER,
            serverModel = values[SERVER_MODEL],
            phoneModel = values[PHONE_MODEL],
            requiresSourceChoice = savedSource != null && source == null,
        )
    }

    suspend fun source(value: VoiceCredentialSource) {
        store.edit { it[SOURCE] = value.name }
    }

    suspend fun model(source: VoiceCredentialSource, value: String) {
        require(value.isNotBlank() && value.length <= 256)
        store.edit { it[if (source == VoiceCredentialSource.PHONE_OPENAI_KEY) PHONE_MODEL else SERVER_MODEL] = value }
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
    val source: VoiceCredentialSource = VoiceCredentialSource.SERVER_BROKER,
    val serverModel: String? = null,
    val phoneModel: String? = null,
    val requiresSourceChoice: Boolean = false,
) {
    fun model(source: VoiceCredentialSource) =
        if (source == VoiceCredentialSource.PHONE_OPENAI_KEY) phoneModel else serverModel
}

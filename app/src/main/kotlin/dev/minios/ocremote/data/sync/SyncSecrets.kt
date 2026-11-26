package dev.minios.ocremote.data.sync

import dev.minios.ocremote.data.voice.PhoneVoiceKey
import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

internal fun Json.encryptSyncSecrets(secrets: PasswordSecrets, passphrase: CharArray): EncryptedSecrets {
    requireValidApiKeys(secrets.apiKeys)
    val plain = try {
        encodeToString(secrets).toByteArray()
    } catch (_: Exception) {
        throw IllegalArgumentException("Invalid sync credentials")
    }
    return try {
        PasswordCrypto.encrypt(plain, passphrase)
    } finally { plain.fill(0) }
}

internal fun Json.decryptSyncSecrets(envelope: EncryptedSecrets, passphrase: CharArray): PasswordSecrets {
    try {
        val plain = PasswordCrypto.decrypt(envelope, passphrase)
        return try {
            val decoded = parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true)) as JsonObject
            decoded["apiKeys"]?.let { entries ->
                // The shared Json instance is lenient for external APIs. Don't coerce an
                // unquoted number or boolean into a key, or an invalid entry into deletion.
                require(entries is JsonObject && entries.values.all {
                    it == JsonNull || (it is JsonPrimitive && it.isString)
                })
            }
            decodeFromJsonElement<PasswordSecrets>(decoded).also {
                requireValidApiKeys(it.apiKeys)
            }
        } finally { plain.fill(0) }
    } catch (_: Exception) {
        // In particular, kotlinx.serialization diagnostics can contain the decrypted JSON.
        // Neither the exception text nor its cause may leave the credential boundary.
        throw IllegalArgumentException("Incorrect passphrase or invalid encrypted credentials")
    }
}

private fun requireValidApiKeys(keys: Map<String, String?>) {
    require(keys.all { (scope, key) ->
        PhoneVoiceKeyStore.isApiKeyScope(scope) &&
            (key == null || (key.length in 1..PhoneVoiceKey.MAX_BYTES && key.all { it in '!'..'~' }))
    }) { "Invalid encrypted API key record" }
}

/** A device that opted out does not decrypt or change already-synced API credentials. */
internal fun SyncPayload.preserveOpaqueCredentials(previous: SyncPayload?): SyncPayload =
    if (previous?.version == SyncPayload.API_KEYS_VERSION) {
        copy(version = previous.version, passwordsIncluded = true, encryptedSecrets = previous.encryptedSecrets)
    } else {
        this
    }

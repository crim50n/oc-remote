package dev.minios.ocremote.data.sync

import dev.minios.ocremote.data.repository.SyncBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val PREFLIGHT_TIMEOUT_MS = 15_000L
private const val MAX_PREFLIGHT_PAYLOAD_CHARS = 5 * 1024 * 1024

internal class UnsafeSyncPassphraseChangeException : IllegalStateException(
    "The passphrase was not saved. Use the existing passphrase, or sync first and set up a new empty destination.",
)

internal fun sameSyncDestination(backend: SyncBackend, previousEndpoint: String, requestedEndpoint: String): Boolean {
    val previous = previousEndpoint.trim()
    val requested = requestedEndpoint.trim()
    if (previous == requested) return true
    return when (backend) {
        SyncBackend.GIST -> GistSyncTransport.parseGistId(previous)
            ?.equals(GistSyncTransport.parseGistId(requested), ignoreCase = true) == true
        SyncBackend.WEBDAV -> previous.toHttpUrlOrNull()?.withoutCredentialsOrFragment()?.let {
            it == requested.toHttpUrlOrNull()?.withoutCredentialsOrFragment()
        } == true
        SyncBackend.DOCUMENT, SyncBackend.NONE -> false
    }
}

private fun HttpUrl.withoutCredentialsOrFragment(): HttpUrl =
    newBuilder().username("").password("").fragment(null).build()

/**
 * Read-only preflight. Returns whether the same-destination v2 baseline must be retained.
 * This does not rotate any remote ciphertext.
 */
internal suspend fun Json.verifySyncPassphraseChange(
    proposedPassphrase: String,
    replacesStoredPassphrase: Boolean,
    baselineContent: String?,
    allowMissingRemote: Boolean,
    readRemoteContent: suspend () -> String?,
): Boolean = try {
    withTimeoutOrNull(PREFLIGHT_TIMEOUT_MS) {
        val baseline = baselineContent?.let { decodePassphraseCheckPayload(it) }
        val keepBaseline = baseline?.version == SyncPayload.API_KEYS_VERSION
        // No saved secret is at risk during first-time configuration. A device that
        // already has a v2 baseline, however, must not discard it when opting back in.
        if (!replacesStoredPassphrase && !keepBaseline) return@withTimeoutOrNull false

        val chars = proposedPassphrase.toCharArray()
        try {
            if (keepBaseline) verifyApiKeySnapshot(requireNotNull(baseline), chars)
            val remote = readRemoteContent()?.let { decodePassphraseCheckPayload(it) }
            require(remote != null || allowMissingRemote)
            if (remote?.version == SyncPayload.API_KEYS_VERSION) {
                verifyApiKeySnapshot(remote, chars)
            } else if (keepBaseline) {
                // A retained v2 baseline means force upload can no longer bypass decryption
                // of a legacy remote. Do not accept a passphrase that would break that path.
                remote?.encryptedSecrets?.let { decryptSyncSecrets(it, chars) }
            }
            keepBaseline
        } finally {
            chars.fill('\u0000')
        }
    } ?: throw UnsafeSyncPassphraseChangeException()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    // Never pass through raw response, endpoint, parsing, or credential diagnostics.
    throw UnsafeSyncPassphraseChangeException()
}

private fun Json.decodePassphraseCheckPayload(content: String): SyncPayload {
    require(content.length <= MAX_PREFLIGHT_PAYLOAD_CHARS)
    return decodeSyncPayload(content)
}

private fun Json.verifyApiKeySnapshot(payload: SyncPayload, passphrase: CharArray) {
    require(decryptSyncSecrets(requireNotNull(payload.encryptedSecrets), passphrase).apiKeys.isNotEmpty())
}

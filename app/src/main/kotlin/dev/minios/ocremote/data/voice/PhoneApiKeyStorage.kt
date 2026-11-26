package dev.minios.ocremote.data.voice

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A known saved key or explicit deletion; no record means unknown, never a deletion. */
internal data class PhoneApiKeyRecord(val key: String?, val revision: Long) {
    override fun toString() = "PhoneApiKeyRecord(redacted)"
}

/** Narrow allowlist for encrypted sync. Never enumerates or moves OAuth, proxy or transport credentials. */
internal class PhoneApiKeyStorage(
    private val directory: File,
    private val store: (String) -> PhoneVoiceKeyStore,
) {
    constructor(context: Context) : this(context.noBackupFilesDir, { scope -> PhoneVoiceKeyStore(context, scope) })

    suspend fun snapshot(): Map<String, PhoneApiKeyRecord> {
        val scopes = withContext(Dispatchers.IO) {
            try {
                checkNotNull(directory.list()).filter { PhoneVoiceKeyStore.isApiKeyScope(it) }.sorted()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw PhoneVoiceKeyFailure(PhoneVoiceKeyFailure.Reason.STORAGE) }
        }
        return buildMap {
            for (scope in scopes) {
                store(scope).readForSync()?.let { put(scope, it) }
            }
        }
    }

    suspend fun apply(expected: Map<String, PhoneApiKeyRecord>, accepted: Map<String, String?>) {
        for ((scope, key) in accepted) {
            val previous = expected[scope]
            if (previous == null || previous.key != key) store(scope).applyFromSync(previous, key)
        }
    }
}

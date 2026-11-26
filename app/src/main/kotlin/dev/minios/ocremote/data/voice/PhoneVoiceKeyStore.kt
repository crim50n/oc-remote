package dev.minios.ocremote.data.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

sealed interface PhoneVoiceKeyRead {
    data object Missing : PhoneVoiceKeyRead
    /** Caller owns and must close [key]; never put this result into UI or saved state. */
    class Available(val key: PhoneVoiceKey) : PhoneVoiceKeyRead {
        override fun toString() = "PhoneVoiceKeyRead.Available(redacted)"
    }
    /** Retains the unusable ciphertext until an explicit Delete or Replace action. No automatic import. */
    data object Corrupt : PhoneVoiceKeyRead
}

/**
 * Keystore-backed persistence, separate from DataStore, server accounts and ordinary exports.
 * Only encrypted app sync can transfer a saved API key.
 * Merely constructing/reading does not save, create a Keystore key or select a voice route.
 * UI must expose explicit Save/Replace/Delete; unsaved [PhoneVoiceKey] remains memory-only.
 */
class PhoneVoiceKeyStore internal constructor(
    private val noBackupDirectory: File,
    private val encryptionKey: PhoneVoiceEncryptionKey,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val storeLock: Any = STORE_LOCK,
    private val hooks: PhoneVoiceKeyStoreHooks = PhoneVoiceKeyStoreHooks.None,
    private val namespace: String = AUDIO_NAMESPACE,
) {
    private val revisionKey = File(noBackupDirectory, namespace).absolutePath

    constructor(context: Context) : this(context, AUDIO_NAMESPACE)

    /** Separate ciphertext directory and Keystore alias; never implicitly shares the audio key. */
    constructor(context: Context, reasoning: Boolean) :
        this(context, if (reasoning) REASONING_NAMESPACE else AUDIO_NAMESPACE)

    /** A custom endpoint gets a separate encrypted record and alias; never forward an old key. */
    internal constructor(context: Context, endpoint: String, protocol: VoiceTextProtocol) :
        this(context, "$CUSTOM_REASONING_PREFIX${endpointKeyScope(endpoint, protocol)}")

    internal constructor(context: Context, scope: String) : this(
        context.noBackupFilesDir,
        AndroidPhoneVoiceEncryptionKey(
            when (scope) {
                AUDIO_NAMESPACE -> "oc-remote-phone-voice-openai-v1"
                REASONING_NAMESPACE -> "oc-remote-phone-reasoning-openai-v1"
                else -> {
                    require(isApiKeyScope(scope))
                    "oc-remote-reasoning-" + scope.removePrefix(CUSTOM_REASONING_PREFIX)
                }
            },
        ),
        namespace = scope,
    )

    /**
     * Local configuration hint, not a credential check. Neither ciphertext nor key material is read.
     * Voice setup still checks readability and model access before a call can start.
     */
    internal val savedAudioKeyConfigured = audioKeyRevision.map {
        if (namespace != AUDIO_NAMESPACE) false else withContext(ioDispatcher) {
            synchronized(storeLock) {
                try {
                    val file = paths(create = false).file
                    file.isFile && file.length() in MIN_FILE_BYTES..MAX_FILE_BYTES && encryptionKey.hasEntry()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
            }
        }
    }.distinctUntilChanged()

    suspend fun read(): PhoneVoiceKeyRead {
        // withContext can discard its result when dispatching back to a cancelled caller. Retain
        // ownership outside that block until delivery succeeds, so its plaintext copy is still closed.
        var undelivered: PhoneVoiceKey? = null
        try {
            val result = withContext(ioDispatcher) {
                val operationContext = currentCoroutineContext()
                hooks.beforeLock(PhoneVoiceKeyStoreOperation.READ)
                synchronized(storeLock) {
                    operationContext.ensureActive()
                    readLocked {
                        undelivered = it
                        hooks.readProduced(it)
                    }
                }
            }
            // No suspension between successful dispatcher return and ownership transfer to caller.
            if (result is PhoneVoiceKeyRead.Available) undelivered = null
            return result
        } finally { undelivered?.close() }
    }

    private fun readLocked(onProduced: (PhoneVoiceKey) -> Unit = {}): PhoneVoiceKeyRead {
        return try {
            val file = paths(create = false).file
            if (!file.exists()) return PhoneVoiceKeyRead.Missing
            if (file.length() !in MIN_FILE_BYTES..MAX_FILE_BYTES) return PhoneVoiceKeyRead.Corrupt
            val bytes = file.inputStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    require(output.size() <= MAX_FILE_BYTES)
                }
                output.toByteArray()
            }
            try {
                require(bytes.size.toLong() in MIN_FILE_BYTES..MAX_FILE_BYTES)
                require(bytes.copyOfRange(0, HEADER.size).contentEquals(HEADER))
                val key = encryptionKey.get(create = false) ?: return PhoneVoiceKeyRead.Corrupt
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, HEADER.size, IV_BYTES))
                cipher.updateAAD(HEADER)
                val plain = cipher.doFinal(bytes, HEADER.size + IV_BYTES, bytes.size - HEADER.size - IV_BYTES)
                try {
                    // Malformed/decrypted bytes cannot be normalized into a key.
                    require(plain.size in 1..PhoneVoiceKey.MAX_BYTES && plain.all { it.toInt() in 33..126 })
                    val chars = CharArray(plain.size) { plain[it].toInt().toChar() }
                    try {
                        val produced = PhoneVoiceKey.fromUserInput(chars)
                        onProduced(produced)
                        PhoneVoiceKeyRead.Available(produced)
                    } finally { chars.fill('\u0000') }
                } finally { plain.fill(0) }
            } finally { bytes.fill(0) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            // No filesystem/Keystore/parser causes, paths, ciphertext or plaintext escape.
            PhoneVoiceKeyRead.Corrupt
        }
    }

    /**
     * Explicit user action only. Cancellation observed at the final pre-commit check preserves the
     * previous saved key. Once that check admits commit, the synchronous atomic move is not rolled
     * back by cancellation (including cancellation racing with the move or dispatcher return).
     */
    suspend fun save(key: PhoneVoiceKey): Unit = withContext(ioDispatcher) {
        val operationContext = currentCoroutineContext()
        hooks.beforeLock(PhoneVoiceKeyStoreOperation.SAVE)
        synchronized(storeLock) {
            // Monitor acquisition is not cancellable. A queued cancelled mutation must have no effects.
            operationContext.ensureActive()
            saveLocked(key, operationContext::ensureActive)
        }
    }

    private fun saveLocked(key: PhoneVoiceKey, ensureActive: () -> Unit) {
        var pending: File? = null
        try {
            val (file, staging, deletion) = paths(create = true)
            pending = staging
            val plain = key.bytes()
            val encrypted = try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, requireNotNull(encryptionKey.get(create = true)))
                require(cipher.iv.size == IV_BYTES)
                cipher.updateAAD(HEADER)
                HEADER + cipher.iv + cipher.doFinal(plain)
            } finally { plain.fill(0) }
            try {
                FileOutputStream(staging).use { output ->
                    output.write(encrypted)
                    output.fd.sync()
                }
                hooks.beforeSaveCommit()
                ensureActive()
                // Commit admitted by the final active check. The atomic move installs the value;
                // no later cancellation check or cancelled dispatcher return can undo that commit.
                Files.move(
                    staging.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
                notifyKeyChanged()
                // A valid saved ciphertext takes precedence over a stale deletion marker.
                if (isApiKeyScope(namespace)) Files.deleteIfExists(deletion.toPath())
            } finally { encrypted.fill(0) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            throw PhoneVoiceKeyFailure(PhoneVoiceKeyFailure.Reason.STORAGE)
        } finally {
            // A process kill may leave only encrypted staging bytes; read never restores an unacknowledged save.
            runCatching { pending?.delete() }
        }
    }

    /**
     * Explicit user action. Cancellation observed before commit admission leaves the key unchanged.
     * Once the final active check admits revocation, finish synchronous ciphertext cleanup even if
     * cancellation races with revocation or return delivery.
     */
    suspend fun delete() = withContext(ioDispatcher) {
        val operationContext = currentCoroutineContext()
        hooks.beforeLock(PhoneVoiceKeyStoreOperation.DELETE)
        synchronized(storeLock) {
            operationContext.ensureActive()
            deleteLocked(operationContext::ensureActive)
        }
    }

    private fun deleteLocked(ensureActive: () -> Unit) {
        try {
            val (file, staging, deletion) = paths(create = false)
            hooks.beforeDeleteCommit()
            ensureActive()
            // Commit admitted by the final active check; revocation is the irreversible step.
            // Never cancel halfway through the remaining synchronous ciphertext cleanup.
            try {
                encryptionKey.delete()
                if (isApiKeyScope(namespace)) {
                    paths(create = true)
                    // Intent only, no key material. Never infer revocation from missing ciphertext.
                    check(deletion.createNewFile() || (deletion.isFile && deletion.length() == 0L))
                }
                check((!file.exists() || file.delete()) && (!staging.exists() || staging.delete()))
            } finally {
                // Revocation can succeed even if removing the ciphertext fails.
                notifyKeyChanged()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            throw PhoneVoiceKeyFailure(PhoneVoiceKeyFailure.Reason.STORAGE)
        }
    }

    internal suspend fun readForSync(): PhoneApiKeyRecord? = withContext(ioDispatcher) {
        val operationContext = currentCoroutineContext()
        synchronized(storeLock) {
            operationContext.ensureActive()
            readSyncLocked()
        }
    }

    internal suspend fun applyFromSync(expected: PhoneApiKeyRecord?, key: String?) = withContext(ioDispatcher) {
        val operationContext = currentCoroutineContext()
        synchronized(storeLock) {
            operationContext.ensureActive()
            if (readSyncLocked() != expected) return@synchronized
            if (key == null) {
                deleteLocked(operationContext::ensureActive)
            } else {
                val chars = key.toCharArray()
                try {
                    PhoneVoiceKey.fromUserInput(chars).use { saveLocked(it, operationContext::ensureActive) }
                } finally { chars.fill('\u0000') }
            }
        }
    }

    private fun readSyncLocked(): PhoneApiKeyRecord? {
        check(isApiKeyScope(namespace))
        val revision = revisions[revisionKey] ?: 0L
        return try {
            when (val stored = readLocked()) {
                PhoneVoiceKeyRead.Missing -> {
                    val deletion = paths(create = false).deletion
                    if (!deletion.exists()) return null
                    check(deletion.isFile && deletion.length() == 0L)
                    PhoneApiKeyRecord(null, revision)
                }
                PhoneVoiceKeyRead.Corrupt -> throw PhoneVoiceKeyFailure(PhoneVoiceKeyFailure.Reason.STORAGE)
                is PhoneVoiceKeyRead.Available -> stored.key.use {
                    val bytes = it.bytes()
                    try {
                        PhoneApiKeyRecord(bytes.toString(Charsets.US_ASCII), revision)
                    } finally { bytes.fill(0) }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            throw PhoneVoiceKeyFailure(PhoneVoiceKeyFailure.Reason.STORAGE)
        }
    }

    private fun notifyKeyChanged() {
        if (isApiKeyScope(namespace)) revisions.merge(revisionKey, 1L) { previous, increment -> previous + increment }
        if (namespace == AUDIO_NAMESPACE) audioKeyRevision.update { it + 1 }
    }

    private data class Paths(val file: File, val staging: File, val deletion: File)

    private fun paths(create: Boolean): Paths {
        require(isApiKeyScope(namespace) || namespace == "voice-proxy-credentials")
        val directory = File(noBackupDirectory, namespace)
        require(!Files.isSymbolicLink(directory.toPath()))
        require(directory.canonicalFile.parentFile == noBackupDirectory.canonicalFile)
        require(!directory.exists() || directory.isDirectory)
        if (create) check(directory.isDirectory || directory.mkdirs())
        val file = File(directory, "openai-key.bin")
        val pending = File(directory, "openai-key.pending")
        val deletion = File(directory, "openai-key.deleted")
        require(listOf(file, pending, deletion).none { Files.isSymbolicLink(it.toPath()) })
        return Paths(file, pending, deletion)
    }

    companion object {
        internal const val AUDIO_NAMESPACE = "voice-credentials"
        internal const val REASONING_NAMESPACE = "voice-reasoning-credentials"
        private const val CUSTOM_REASONING_PREFIX = "voice-reasoning-"
        private val customReasoningScope = Regex("$CUSTOM_REASONING_PREFIX[a-f0-9]{64}")
        private val STORE_LOCK = Any() // Serializes all store instances, including explicit Delete versus Save.
        private val audioKeyRevision = MutableStateFlow(0L) // One device-local audio store, shared by its app instances.
        private val revisions = ConcurrentHashMap<String, Long>()
        private val HEADER = byteArrayOf(0x4f, 0x43, 0x56, 0x4b, 1) // OCVK + version, authenticated as AAD.
        private const val IV_BYTES = 12
        private const val MIN_FILE_BYTES = 5L + IV_BYTES + 16 + 1
        private const val MAX_FILE_BYTES = 5L + IV_BYTES + 16 + PhoneVoiceKey.MAX_BYTES

        internal fun isApiKeyScope(scope: String): Boolean =
            scope == AUDIO_NAMESPACE || scope == REASONING_NAMESPACE || customReasoningScope.matches(scope)
    }
}

/** Internal scheduling/ownership fixture seams; production uses defaults and never exports a key. */
internal enum class PhoneVoiceKeyStoreOperation { READ, SAVE, DELETE }

internal interface PhoneVoiceKeyStoreHooks {
    fun beforeLock(operation: PhoneVoiceKeyStoreOperation) {}
    fun readProduced(key: PhoneVoiceKey) {}
    fun beforeSaveCommit() {}
    fun beforeDeleteCommit() {}

    data object None : PhoneVoiceKeyStoreHooks
}

/** Test seam supplies ordinary AES keys on the JVM; it does not substitute for Android Keystore tests. */
internal interface PhoneVoiceEncryptionKey {
    fun get(create: Boolean): SecretKey?
    /** Optional metadata-only check; never fall back to loading the key for discovery. */
    fun hasEntry(): Boolean = false
    fun delete()
}

private class AndroidPhoneVoiceEncryptionKey(private val alias: String) : PhoneVoiceEncryptionKey {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun hasEntry(): Boolean = store().containsAlias(alias)

    override fun get(create: Boolean): SecretKey? {
        val existing = store().getKey(alias, null) as? SecretKey
        if (existing != null || !create) return existing
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()
    }

    override fun delete() { store().deleteEntry(alias) }
}

/** Exact canonical endpoint AND dialect are credential scope, not just a display preference. */
internal fun endpointKeyScope(endpoint: String, protocol: VoiceTextProtocol): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(
        (normalizedVoiceTextEndpoint(endpoint) + "\n" + protocol.name).toByteArray(Charsets.UTF_8)
    ).joinToString("") { "%02x".format(it) }

/** Proxy credentials use their own encryption key and non-backed-up namespace. */
internal fun phoneProxyStore(context: Context) = PhoneVoiceKeyStore(context.noBackupFilesDir,
    AndroidPhoneVoiceEncryptionKey("oc-remote-phone-proxy-v1"), namespace = "voice-proxy-credentials")

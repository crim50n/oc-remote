package dev.minios.ocremote.data.push

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val STORE_KEY = "ocremote.push-store.v1"
private const val KEYSTORE = "AndroidKeyStore"
private const val MAX_STORE_BYTES = 2 * 1024 * 1024
private const val NONCE_BYTES = 12
private const val FORMAT: Byte = 1

@Serializable
internal class PushDevice(
    val revision: String,
    val ref: String,
    // URL only; server credentials are looked up in the saved profile and never written here.
    val target: String,
    val tokenGeneration: String,
    val relayOrigin: String,
    val privateKey: String,
    val publicKey: String,
    val callback: PushCallback,
    val sharedKey: String? = null,
    val verifiedAt: Long = 0,
    val paused: Boolean = false,
) {
    fun withCallback(value: PushCallback) = PushDevice(
        revision, ref, target, tokenGeneration, relayOrigin, privateKey, publicKey, value,
    )

    fun confirmed(key: String, now: Long) = PushDevice(
        revision, ref, target, tokenGeneration, relayOrigin, privateKey, publicKey, callback, key, now,
    )

    fun withPause(value: Boolean) = PushDevice(
        revision, ref, target, tokenGeneration, relayOrigin, privateKey, publicKey, callback, sharedKey, verifiedAt, value,
    )

    fun retired() = PushDevice(revision, ref, target, tokenGeneration, relayOrigin, "", "", callback)
}

@Serializable
internal class PushState(
    val tokenGeneration: String = UUID.randomUUID().toString(),
    val tokenDigest: String? = null,
    val devices: Map<String, PushDevice> = emptyMap(),
) {
    fun withToken(digest: String?) = PushState(tokenDigest = digest, devices = devices.mapValues { it.value.retired() })
    fun withDevices(value: Map<String, PushDevice>) = PushState(tokenGeneration, tokenDigest, value)
}

internal interface PushStore {
    fun load(): PushState
    fun save(state: PushState)
    fun clear()
}

/** Keystore-wrapped state outside both cloud backup and device transfer. */
internal class AndroidPushStore(context: Context, private val json: Json) : PushStore {
    private val file by lazy { File(context.noBackupFilesDir, "push-registration.bin") }
    private val pending by lazy { File(file.parentFile, "push-registration.pending") }

    override fun load(): PushState {
        if (!file.exists()) return PushState()
        val encoded = file.inputStream().use {
            require(it.channel.size() <= MAX_STORE_BYTES)
            it.readBytes()
        }
        val key = keyStore().getKey(STORE_KEY, null) as? SecretKey ?: return PushState()
        val plaintext = PushStoreCipher.open(key, encoded)
        return try {
            json.decodeFromString<PushState>(pushUtf8(plaintext))
        } finally {
            plaintext.fill(0)
        }
    }

    override fun save(state: PushState) {
        val plaintext = json.encodeToString(state).toByteArray()
        val sealed = try {
            PushStoreCipher.seal(getOrCreateKey(), plaintext)
        } finally {
            plaintext.fill(0)
        }
        require(sealed.size <= MAX_STORE_BYTES)
        try {
            FileOutputStream(pending).use {
                it.write(sealed)
                it.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }

    override fun clear() {
        try {
            keyStore().deleteEntry(STORE_KEY)
        } finally {
            file.delete()
            pending.delete()
        }
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore().getKey(STORE_KEY, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    STORE_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
}

internal object PushStoreCipher {
    fun seal(key: SecretKey, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        require(cipher.iv.size == NONCE_BYTES)
        cipher.updateAAD(STORE_KEY.toByteArray())
        return byteArrayOf(FORMAT) + cipher.iv + cipher.doFinal(plaintext)
    }

    fun open(key: SecretKey, sealed: ByteArray): ByteArray {
        require(sealed.size >= 1 + NONCE_BYTES + 16 && sealed[0] == FORMAT)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 1, NONCE_BYTES))
        cipher.updateAAD(STORE_KEY.toByteArray())
        return cipher.doFinal(sealed, 1 + NONCE_BYTES, sealed.size - 1 - NONCE_BYTES)
    }
}

package dev.minios.ocremote.data.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface PhoneSubscriptionPersistence {
    fun read(): PhoneSubscriptionRecords?
    fun write(records: PhoneSubscriptionRecords)
    /** Durable selected-account logout barrier, including when envelope replacement fails. */
    fun forget(key: String)
    fun allow(key: String)
    /** Write-ahead barrier must be durable BEFORE a rotating grant can consume the old token. */
    fun beginRotation(key: String)
}

/** Independent versioned envelope/alias. All operations are serialized by the singleton account owner. */
internal class PhoneSubscriptionStore(
    private val directory: File,
    private val json: Json,
    private val key: PhoneVoiceEncryptionKey,
) : PhoneSubscriptionPersistence {
    constructor(context: Context, json: Json) : this(
        File(context.noBackupFilesDir, "phone-chatgpt-subscription"), json, SubscriptionEncryptionKey(),
    )

    private fun file(name: String): File {
        require(!Files.isSymbolicLink(directory.toPath()))
        check(directory.isDirectory || directory.mkdirs())
        return File(directory, name).also { require(!Files.isSymbolicLink(it.toPath())) }
    }

    override fun read(): PhoneSubscriptionRecords? {
        val source = file("accounts.bin")
        if (!source.exists()) return null
        try {
            require(source.length() in 34..MAX_BYTES.toLong())
            val bytes = source.inputStream().use { it.readBytesLimited(MAX_BYTES) }
            try {
                require(bytes.take(HEADER.size).toByteArray().contentEquals(HEADER))
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, requireNotNull(key.get(false)),
                    GCMParameterSpec(128, bytes, HEADER.size, 12))
                cipher.updateAAD(HEADER)
                val plain = cipher.doFinal(bytes, HEADER.size + 12, bytes.size - HEADER.size - 12)
                try {
                    val decoded = json.decodeFromString<PhoneSubscriptionRecords>(plain.toString(Charsets.UTF_8)).also {
                        require(it.version == 1 && it.hostId.length in 1..256 && it.accounts.size <= 32)
                        require(it.accounts.size + it.pending.size <= 32)
                        require(it.pending.map { pending -> pending.clientId }.distinct().size == it.pending.size)
                        it.pending.forEach { pending ->
                            require(pending.key.matches(Regex("[a-zA-Z0-9-]{1,64}")))
                            require(pending.clientId.length in 1..256 && pending.clientId != "dynamic_agent_client")
                        }
                        require(it.accounts.map { account -> account.key }.distinct().size == it.accounts.size)
                        require(it.accounts.map { account -> account.clientId }.distinct().size == it.accounts.size)
                        it.accounts.forEach { account ->
                            require(account.key.matches(Regex("[a-zA-Z0-9-]{1,64}")))
                            require(account.clientId != "dynamic_agent_client" && account.clientId.isNotBlank())
                            require(account.issuer == SUBSCRIPTION_ISSUER && account.subject.isNotBlank())
                        }
                    }
                    return PhoneSubscriptionRecords(hostId = decoded.hostId, pending = decoded.pending,
                        accounts = decoded.accounts.map { account ->
                            val barrier = file("signed-out-${account.key}")
                            if (!barrier.exists()) account
                            else if (barrier.inputStream().use { it.read() } == 2)
                                account.quarantined(account.pendingRefresh)
                            else account.cleared(account.revocationUnconfirmed ||
                                account.tokens != null || account.pendingRefresh != null)
                        })
                } finally { plain.fill(0) }
            } finally { bytes.fill(0) }
        } catch (_: Exception) { throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.STORAGE) }
    }

    override fun write(records: PhoneSubscriptionRecords) {
        try {
            val plain = json.encodeToString(records).toByteArray(Charsets.UTF_8)
            val bytes = try {
                require(plain.size < MAX_BYTES - 64)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, requireNotNull(key.get(true)))
                require(cipher.iv.size == 12)
                cipher.updateAAD(HEADER)
                HEADER + cipher.iv + cipher.doFinal(plain)
            } finally { plain.fill(0) }
            val pending = file("accounts.pending")
            try {
                FileOutputStream(pending).use { it.write(bytes); it.fd.sync() }
                Files.move(pending.toPath(), file("accounts.bin").toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { bytes.fill(0); pending.delete() }
        } catch (_: Exception) { throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.STORAGE) }
    }

    override fun forget(key: String) {
        require(key.matches(Regex("[a-zA-Z0-9-]{1,64}")))
        FileOutputStream(file("signed-out-$key")).use { it.write(1); it.fd.sync() }
    }

    override fun allow(key: String) {
        require(key.matches(Regex("[a-zA-Z0-9-]{1,64}")))
        check(file("signed-out-$key").let { !it.exists() || it.delete() })
    }

    override fun beginRotation(key: String) {
        require(key.matches(Regex("[a-zA-Z0-9-]{1,64}")))
        FileOutputStream(file("signed-out-$key")).use { it.write(2); it.fd.sync() }
    }

    private companion object {
        val HEADER = byteArrayOf(0x4f, 0x43, 0x53, 0x55, 1)
        const val MAX_BYTES = 1024 * 1024
    }
}

internal fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        require(output.size() + count <= limit)
        output.write(buffer, 0, count)
    }
}

private class SubscriptionEncryptionKey : PhoneVoiceEncryptionKey {
    private val alias = "oc-remote-phone-chatgpt-subscription-v1"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    override fun get(create: Boolean): SecretKey? {
        val existing = store().getKey(alias, null) as? SecretKey
        if (existing != null || !create) return existing
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
    override fun delete() = store().deleteEntry(alias)
}

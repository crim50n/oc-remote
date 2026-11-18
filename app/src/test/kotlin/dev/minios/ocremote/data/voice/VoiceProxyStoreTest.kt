package dev.minios.ocremote.data.voice

import java.io.File
import java.nio.file.Files
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class VoiceProxyStoreTest {
    private class CipherKey : PhoneVoiceEncryptionKey {
        val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        override fun get(create: Boolean): SecretKey = key
        override fun delete() = Unit
    }
    private fun store(root: File, key: CipherKey, hooks: PhoneVoiceKeyStoreHooks = PhoneVoiceKeyStoreHooks.None) =
        PhoneVoiceKeyStore(root, key, Dispatchers.IO, hooks = hooks, namespace = "voice-proxy-credentials")

    @Test fun encryptedConfigurationRoundTripsAndStatusNeverContainsProxyCredentials(): Unit = runBlocking {
        val root = Files.createTempDirectory("voice-proxy-test").toFile()
        try {
            val key = CipherKey()
            val first = VoiceProxyRepository(store(root, key), Json)
            val config = VoiceProxyConfiguration(true, "http://proxy-user:proxy-password@proxy.example:3128", ".internal,localhost")
            first.save(config)
            val files = root.walkTopDown().filter { it.isFile }.toList()
            assertEquals(1, files.size)
            assertFalse(files.single().readBytes().toString(Charsets.ISO_8859_1).contains("proxy-password"))
            assertFalse(first.state.value.toString().contains("proxy-user"))
            assertEquals("http://proxy.example:3128", first.state.value.endpoint)
            assertEquals(config, VoiceProxyRepository(store(root, key), Json).snapshot())
        } finally { root.deleteRecursively() }
    }
    @Test fun corruptedSavedProxyFailsClosedInsteadOfSilentlyUsingTheSystemConnection(): Unit = runBlocking {
        val root = Files.createTempDirectory("voice-proxy-corrupt").toFile()
        try {
            val key = CipherKey()
            VoiceProxyRepository(store(root, key), Json).save(VoiceProxyConfiguration(true, "http://proxy.example:3128"))
            root.walkTopDown().single { it.isFile }.writeBytes(byteArrayOf(1, 2, 3))
            val reopened = VoiceProxyRepository(store(root, key), Json)
            reopened.inspect()
            assertTrue(reopened.state.value.failed)
            VoiceProviderClients(network = reopened).use { clients ->
                try { clients.current(); fail("Corrupt config must not create a direct client") }
                catch (_: java.io.IOException) { }
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun explicitDisableCanBeSavedEvenAfterAnInvalidDraftAndDoesNotLoseItsPrivateDraft(): Unit = runBlocking {
        val root = Files.createTempDirectory("voice-proxy-disable").toFile()
        try {
            val key = CipherKey()
            val repository = VoiceProxyRepository(store(root, key), Json)
            val config = VoiceProxyConfiguration(false, "invalid unfinished proxy URL")
            repository.save(config)
            assertFalse(repository.state.value.enabled)
            assertEquals("", repository.state.value.endpoint)
            assertEquals(config, VoiceProxyRepository(store(root, key), Json).snapshot())
        } finally { root.deleteRecursively() }
    }
    @Test fun callerCancellationAfterAdmittedSaveCannotLeaveDiskAndLiveRouteDifferent(): Unit = runBlocking {
        val root = Files.createTempDirectory("voice-proxy-cancel").toFile()
        try {
            val key = CipherKey()
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val hooks = object : PhoneVoiceKeyStoreHooks {
                override fun beforeSaveCommit() { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            }
            val repository = VoiceProxyRepository(store(root, key, hooks), Json)
            val config = VoiceProxyConfiguration(true, "http://proxy.example:3128")
            val save = launch(Dispatchers.IO) { repository.save(config) }
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, java.util.concurrent.TimeUnit.SECONDS) })
            save.cancel(); release.countDown()
            withTimeout(5000) { save.join() }
            assertEquals(config, repository.snapshot())
            assertEquals(config, VoiceProxyRepository(store(root, key), Json).snapshot())
            assertTrue(repository.state.value.enabled)
        } finally { root.deleteRecursively() }
    }
    @Test fun customTextEndpointKeysUseTheirOwnValidatedNamespace(): Unit = runBlocking {
        val root = Files.createTempDirectory("voice-endpoint-key").toFile()
        try {
            val key = CipherKey()
            val scope = endpointKeyScope("https://text.example/v1", VoiceTextProtocol.CHAT_COMPLETIONS)
            val store = PhoneVoiceKeyStore(root, key, namespace = "voice-reasoning-$scope")
            PhoneVoiceKey.fromUserInput("provider-fixture-key".toCharArray()).use { store.save(it) }
            val result = store.read() as PhoneVoiceKeyRead.Available
            result.key.use { assertEquals("Bearer provider-fixture-key", it.authorization()) }
            assertEquals(PhoneVoiceKeyRead.Missing, PhoneVoiceKeyStore(root, key).read())
            assertTrue(File(root, "voice-reasoning-$scope/openai-key.bin").isFile)
        } finally { root.deleteRecursively() }
    }

}

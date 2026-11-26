package dev.minios.ocremote.data.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** JVM AES fixtures exercise real files and scope/ownership controls; Android supplies Keystore in production. */
class PhoneApiKeyStorageTest {
    @get:Rule val temporary = TemporaryFolder()

    private val audio = PhoneVoiceKeyStore.AUDIO_NAMESPACE
    private val reasoning = PhoneVoiceKeyStore.REASONING_NAMESPACE
    private val proxy = "voice-proxy-credentials"
    private val endpoint = "https://fixture.example/v1"
    private val custom = "voice-reasoning-${endpointKeyScope(endpoint, VoiceTextProtocol.CHAT_COMPLETIONS)}"
    private val alternate = "voice-reasoning-${endpointKeyScope(endpoint, VoiceTextProtocol.RESPONSES)}"

    @Test fun savesAndRestoresOnlyTheAllowlistedKeyScopes() = runBlocking {
        val source = fixture()
        source.save(audio, "PRIVATE_AUDIO")
        source.save(reasoning, "PRIVATE_REASONING")
        source.save(custom, "PRIVATE_CUSTOM")
        source.save(alternate, "PRIVATE_DIALECT")
        source.save(proxy, "PRIVATE_PROXY")
        File(source.directory, "phone-subscriptions").mkdirs()

        val snapshot = source.storage.snapshot()
        assertEquals(setOf(audio, reasoning, custom, alternate), snapshot.keys)
        assertFalse(snapshot.toString().contains("PRIVATE_"))
        val destination = fixture()
        destination.save(proxy, "PRIVATE_DESTINATION_PROXY")
        destination.storage.apply(destination.storage.snapshot(), snapshot.mapValues { it.value.key })

        assertEquals("PRIVATE_AUDIO", destination.read(audio))
        assertEquals("PRIVATE_REASONING", destination.read(reasoning))
        assertEquals("PRIVATE_CUSTOM", destination.read(custom))
        assertEquals("PRIVATE_DIALECT", destination.read(alternate))
        assertEquals("PRIVATE_DESTINATION_PROXY", destination.read(proxy))
        destination.directory.walkTopDown().filter(File::isFile).forEach {
            assertFalse(it.readBytes().toString(Charsets.ISO_8859_1).contains("PRIVATE_"))
        }
    }

    @Test fun legacyAbsenceDoesNotDeleteAndExplicitTombstoneRemainsAfterReopening() = runBlocking {
        val device = fixture()
        device.save(audio, "PRIVATE_AUDIO")
        device.save(reasoning, "PRIVATE_REASONING")
        val before = device.storage.snapshot()
        device.storage.apply(before, emptyMap())
        assertEquals("PRIVATE_AUDIO", device.read(audio))
        device.storage.apply(before, mapOf(reasoning to null))
        val after = PhoneApiKeyStorage(device.directory, device::store).snapshot()
        assertTrue(after.containsKey(reasoning))
        assertNull(after.getValue(reasoning).key)
        assertFalse(File(device.directory, "$reasoning/openai-key.bin").exists())
        assertNull(device.encryption.getValue(reasoning).key)
        assertSame(PhoneVoiceKeyRead.Missing, device.store(reasoning).read())
        assertEquals("PRIVATE_AUDIO", device.read(audio))
        device.save(reasoning, "PRIVATE_REPLACEMENT")
        assertEquals("PRIVATE_REPLACEMENT", device.storage.snapshot().getValue(reasoning).key)
        assertFalse(File(device.directory, "$reasoning/openai-key.deleted").exists())
    }

    @Test fun concurrentLocalReplacementOrDeletionCannotBeUndoneBySync() = runBlocking {
        val device = fixture()
        device.save(audio, "PRIVATE_AUDIO")
        device.save(reasoning, "PRIVATE_REASONING")
        val readBeforeNetwork = device.storage.snapshot()
        device.save(audio, "PRIVATE_AUDIO_AGAIN")
        device.save(audio, "PRIVATE_AUDIO") // ABA: same secret as captured, deliberately saved again.
        device.store(reasoning).delete()
        device.save(custom, "PRIVATE_NEW_CUSTOM")
        device.storage.apply(
            readBeforeNetwork, mapOf(audio to null, reasoning to "PRIVATE_REVIVED", custom to "PRIVATE_REMOTE"),
        )
        assertEquals("PRIVATE_AUDIO", device.read(audio))
        assertSame(PhoneVoiceKeyRead.Missing, device.store(reasoning).read())
        assertEquals("PRIVATE_NEW_CUSTOM", device.read(custom))
    }

    @Test fun lostFileIsUnknownAndCorruptCiphertextIsNotTreatedAsDeletion() = runBlocking {
        val device = fixture()
        device.save(audio, "PRIVATE_AUDIO")
        val file = File(device.directory, "$audio/openai-key.bin")
        assertTrue(file.delete())
        assertFalse(device.storage.snapshot().containsKey(audio))
        file.writeText("PRIVATE_CORRUPT_CIPHERTEXT")
        try {
            device.storage.snapshot()
            fail("Unreadable keys must not be interpreted as deleted")
        } catch (error: PhoneVoiceKeyFailure) {
            assertEquals(PhoneVoiceKeyFailure.Reason.STORAGE, error.reason)
            assertFalse(error.stackTraceToString().contains("PRIVATE_CORRUPT_CIPHERTEXT"))
        }
        assertTrue(file.exists())
    }

    private fun fixture() = Fixture(temporary.newFolder())

    private class Fixture(val directory: File) {
        val encryption = mutableMapOf<String, FixtureKey>()
        fun store(scope: String) = PhoneVoiceKeyStore(
            directory, encryption.getOrPut(scope, ::FixtureKey), namespace = scope,
        )
        val storage = PhoneApiKeyStorage(directory, ::store)

        suspend fun save(scope: String, value: String) {
            PhoneVoiceKey.fromUserInput(value.toCharArray()).use { store(scope).save(it) }
        }

        suspend fun read(scope: String) =
            (store(scope).read() as PhoneVoiceKeyRead.Available).key.use {
                it.authorization().removePrefix("Bearer ")
            }
    }

    private class FixtureKey : PhoneVoiceEncryptionKey {
        var key: SecretKey? = null
        override fun get(create: Boolean): SecretKey? {
            if (key == null && create) key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            return key
        }
        override fun delete() { key = null }
    }
}

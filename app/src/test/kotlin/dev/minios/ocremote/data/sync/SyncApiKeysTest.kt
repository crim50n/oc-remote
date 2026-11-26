package dev.minios.ocremote.data.sync

import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import dev.minios.ocremote.data.voice.VoiceTextProtocol
import dev.minios.ocremote.data.voice.endpointKeyScope
import dev.minios.ocremote.di.NetworkModule
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncApiKeysTest {
    private val json = NetworkModule.provideJson()
    private val passphrase = "fixture-only-passphrase".toCharArray()
    private val audio = PhoneVoiceKeyStore.AUDIO_NAMESPACE
    private val reasoning = PhoneVoiceKeyStore.REASONING_NAMESPACE
    private val custom = "voice-reasoning-" +
        endpointKeyScope("https://fixture.example/v1", VoiceTextProtocol.CHAT_COMPLETIONS)

    @Test fun onlyCiphertextCarriesScopedKeysAndAnExplicitTombstone() {
        val secrets = PasswordSecrets(
            passwords = mapOf("server" to "FIXTURE_PASSWORD"),
            apiKeys = mapOf(audio to "FIXTURE_AUDIO", reasoning to null, custom to "FIXTURE_CUSTOM"),
        )
        val wire = json.encodeToString(SyncPayload(
            version = SyncPayload.API_KEYS_VERSION,
            passwordsIncluded = true,
            encryptedSecrets = json.encryptSyncSecrets(secrets, passphrase),
        ))
        assertFalse(wire.contains("FIXTURE_"))
        assertFalse(wire.contains(audio))
        assertFalse(wire.contains(custom))
        assertFalse(wire.contains("apiKeys"))
        val payload = json.decodeSyncPayload(wire)
        val restored = json.decryptSyncSecrets(requireNotNull(payload.encryptedSecrets), passphrase)
        assertEquals(secrets, restored)
        assertTrue(restored.apiKeys.containsKey(reasoning))
        assertNull(restored.apiKeys[reasoning])
        assertFalse(restored.toString().contains("FIXTURE_"))
    }

    @Test fun versionOnePasswordOnlyRestoreDoesNotDeclareAnyKeyDeleted() {
        val previous = """{"passwords":{"server":"old-password"}}"""
        val envelope = PasswordCrypto.encrypt(previous.toByteArray(), passphrase)
        val payload = json.decodeSyncPayload(json.encodeToString(SyncPayload(encryptedSecrets = envelope)))
        assertEquals(SyncPayload.VERSION, payload.version)
        val secrets = json.decryptSyncSecrets(requireNotNull(payload.encryptedSecrets), passphrase)
        assertEquals(mapOf("server" to "old-password"), secrets.passwords)
        assertTrue(secrets.apiKeys.isEmpty())
        assertFalse(json.encodeToString(secrets).contains("apiKeys"))
        val local = mapOf(audio to "AUDIO", custom to "CUSTOM")
        assertEquals(local, mergeSyncApiKeys(emptyMap(), local, secrets.apiKeys).keys)
    }

    @Test fun absenceOnBothSidesDoesNotDiscardLastAgreedKeysOrDeletions() {
        val baseline = mapOf(audio to "BASE_AUDIO", reasoning to null, custom to "BASE_CUSTOM")
        val merged = mergeSyncApiKeys(baseline, emptyMap(), emptyMap())
        assertEquals(0, merged.conflictCount)
        assertEquals(baseline, merged.keys)
        val updated = mergeSyncApiKeys(baseline, mapOf(audio to "NEW_AUDIO"), emptyMap())
        assertEquals(baseline + (audio to "NEW_AUDIO"), updated.keys)
    }

    @Test fun deletionMergesIndependentlyButConflictsWithOtherDeviceReplacement() {
        val baseline = mapOf(audio to "BASE_AUDIO", reasoning to "BASE_REASONING")
        val local = mapOf(audio to null, reasoning to "BASE_REASONING")
        val remote = mapOf(audio to "BASE_AUDIO", reasoning to "NEW_REASONING", custom to "NEW_CUSTOM")
        assertEquals(
            mapOf(audio to null, reasoning to "NEW_REASONING", custom to "NEW_CUSTOM"),
            mergeSyncApiKeys(baseline, local, remote).keys,
        )
        val replacement = remote + (audio to "NEW_AUDIO")
        assertEquals(1, mergeSyncApiKeys(baseline, local, replacement).conflictCount)
        assertNull(mergeSyncApiKeys(baseline, local, replacement, SyncConflictPreference.LOCAL).keys[audio])
        assertEquals(
            "NEW_AUDIO",
            mergeSyncApiKeys(baseline, local, replacement, SyncConflictPreference.REMOTE).keys[audio],
        )
    }

    @Test fun conflictSummaryOnlyReportsCredentialCounts() {
        val settings = SyncPayload()
        val base = canonicalizeSyncData(settings, emptyMap(), apiKeys = mapOf(audio to "PRIVATE_BASE"))
        val local = base.copy(apiKeys = mapOf(audio to "PRIVATE_LOCAL"))
        val remote = base.copy(apiKeys = mapOf(audio to "PRIVATE_REMOTE"))
        val merge = mergeSyncData(base, local, remote, json)
        val summary = buildSyncConflictSummary(
            local.payload, remote.payload, "identity", json, conflictCounts = merge.conflictCounts,
        )
        assertEquals(SyncConflictArea.PASSWORDS, summary.differences.single().area)
        assertEquals(1, summary.differences.single().changedCount)
        assertTrue(summary.encryptedPasswordsHidden)
        assertFalse(json.encodeToString(summary).contains("PRIVATE_"))
        assertFalse(merge.toString().contains("PRIVATE_"))
    }

    @Test fun optedOutRewritePreservesExistingCiphertextAndVersionWithoutDecrypting() {
        val envelope = EncryptedSecrets(iterations = 310000, salt = "", iv = "", ciphertext = "opaque")
        val existing = SyncPayload(
            version = SyncPayload.API_KEYS_VERSION,
            passwordsIncluded = true,
            encryptedSecrets = envelope,
        )
        val withoutOptIn = SyncPayload(passwordsIncluded = false, settings = SyncSettings(appTheme = "dark"))
        assertEquals(withoutOptIn, withoutOptIn.preserveOpaqueCredentials(null))
        val rewritten = withoutOptIn.preserveOpaqueCredentials(existing)
        assertEquals(SyncPayload.API_KEYS_VERSION, rewritten.version)
        assertEquals(true, rewritten.passwordsIncluded)
        assertEquals(envelope, rewritten.encryptedSecrets)
        assertEquals("dark", rewritten.settings.appTheme)
        assertThrows(IllegalArgumentException::class.java) {
            json.decodeSyncPayload("""{"version":2,"passwordsIncluded":true}""")
        }
    }

    @Test fun malformedSecretJsonAndInvalidCredentialTypesNeverEscapeInAnException() {
        val samples = listOf(
            """{"passwords":{},"apiKeys":{"$audio":["RAW_FIXTURE_SECRET"]}}""",
            """{"passwords":{},"apiKeys":{"$audio":true}}""",
            """{"passwords":{},"apiKeys":{"$audio":"RAW_FIXTURE_SECRET with spaces"}}""",
            """{"passwords":{},"apiKeys":{"voice-proxy-credentials":"RAW_FIXTURE_SECRET"}}""",
            """{"passwords":{},"apiKeys":{"../../outside":"RAW_FIXTURE_SECRET"}}""",
            "{\"passwords\":\"RAW_FIXTURE_SECRET\"",
        )
        for (sample in samples) {
            val envelope = PasswordCrypto.encrypt(sample.toByteArray(), passphrase)
            val error = assertThrows(IllegalArgumentException::class.java) {
                json.decryptSyncSecrets(envelope, passphrase)
            }
            assertEquals("Incorrect passphrase or invalid encrypted credentials", error.message)
            assertNull(error.cause)
            assertFalse(error.stackTraceToString().contains("RAW_FIXTURE_SECRET"))
        }
    }
}

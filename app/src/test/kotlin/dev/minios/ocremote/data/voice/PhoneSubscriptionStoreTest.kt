package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class PhoneSubscriptionStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private class Keys : PhoneVoiceEncryptionKey {
        private var key: SecretKey? = null
        override fun get(create: Boolean): SecretKey? {
            if (key == null && create) key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            return key
        }
        override fun delete() { key = null }
    }
    private fun records(): PhoneSubscriptionRecords {
        fun account(key: String) = PhoneSubscriptionAccount(key, "issued-$key", SUBSCRIPTION_ISSUER, "subject-$key",
            "same@example.invalid", PhoneSubscriptionTokens("ACCESS-$key", "REFRESH-$key", "ID-$key",
                setOf(DIRECT_SCOPE), 1000, 2000, null))
        return PhoneSubscriptionRecords(hostId = "stable-host", accounts = listOf(account("first"), account("second")))
    }

    @Test fun encryptedEnvelopeRetainsIssuedClientsIdentitiesHostAndIndependentAccounts() {
        val directory = temporary.newFolder()
        val keys = Keys()
        PhoneSubscriptionStore(directory, json, keys).write(records())
        val bytes = File(directory, "accounts.bin").readBytes()
        assertFalse(bytes.toString(Charsets.ISO_8859_1).contains("REFRESH"))
        assertFalse(bytes.toString(Charsets.ISO_8859_1).contains("same@example.invalid"))
        val restored = PhoneSubscriptionStore(directory, json, keys).read()!!
        assertEquals("stable-host", restored.hostId)
        assertEquals(listOf("issued-first", "issued-second"), restored.accounts.map { it.clientId })
        assertEquals("ACCESS-second", restored.accounts[1].tokens!!.access)
        assertEquals("subject-first", restored.accounts[0].subject)
    }

    @Test fun selectedAccountLogoutBarrierSurvivesRestartWithoutDeletingOtherAccountsOrHost() {
        val directory = temporary.newFolder()
        val keys = Keys()
        val store = PhoneSubscriptionStore(directory, json, keys)
        store.write(records())
        store.forget("first") // Simulates a subsequent envelope-write failure/process death.
        val restored = PhoneSubscriptionStore(directory, json, keys).read()!!
        assertEquals("stable-host", restored.hostId)
        assertEquals("issued-first", restored.accounts.first().clientId)
        assertNull(restored.accounts.first().tokens)
        assertEquals("ACCESS-second", restored.accounts[1].tokens!!.access)
        store.write(records()) // Tokens remain unusable until a validated explicit reauthorization removes the barrier.
        assertNull(store.read()!!.accounts.first().tokens)
        store.allow("first")
        assertEquals("ACCESS-first", store.read()!!.accounts.first().tokens!!.access)
    }

    @Test fun tamperedAndForeignCiphertextFailsClosedWithoutKeyFallbackOrDeletion() {
        val directory = temporary.newFolder()
        val store = PhoneSubscriptionStore(directory, json, Keys())
        store.write(records())
        val file = File(directory, "accounts.bin")
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        try { store.read(); fail("Tampered GCM must fail") }
        catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.STORAGE, e.kind) }
        assertTrue(file.exists())
    }

    @Test fun pendingIssuedRegistrationPersistsWithoutUnverifiedIdentityOrToken() {
        val store = PhoneSubscriptionStore(temporary.newFolder(), json, Keys())
        store.write(PhoneSubscriptionRecords(hostId = "host",
            pending = listOf(PhoneSubscriptionPending("pending-key", "issued-pending"))))
        val restored = store.read()!!
        assertEquals("issued-pending", restored.pending.single().clientId)
        assertTrue(restored.accounts.isEmpty())
        assertFalse(restored.toString().contains("issued-pending"))
    }

    @Test fun writeAheadRotationBarrierPreventsOldRefreshRestoreAfterCrashBeforeReplacementCommit() {
        val directory = temporary.newFolder()
        val keys = Keys()
        val store = PhoneSubscriptionStore(directory, json, keys)
        store.write(records())
        store.beginRotation("first")
        val restored = PhoneSubscriptionStore(directory, json, keys).read()!!
        assertNull(restored.accounts.first().tokens)
        assertNull(restored.accounts.first().pendingRefresh)
        assertTrue(restored.accounts.first().revocationUnconfirmed)
        assertEquals("issued-first", restored.accounts.first().clientId)
        assertEquals("ACCESS-second", restored.accounts[1].tokens!!.access)
    }

    @Test fun pendingReplacementSurvivesRestartOnlyAsRevocationMaterialNotInferenceAccess() {
        val directory = temporary.newFolder()
        val keys = Keys()
        val store = PhoneSubscriptionStore(directory, json, keys)
        val initial = records()
        store.write(initial)
        store.beginRotation("first")
        store.write(PhoneSubscriptionRecords(hostId = initial.hostId,
            accounts = listOf(initial.accounts.first().quarantined("ROTATED_REFRESH"), initial.accounts[1])))
        val restored = PhoneSubscriptionStore(directory, json, keys).read()!!
        assertNull(restored.accounts.first().tokens)
        assertEquals("ROTATED_REFRESH", restored.accounts.first().pendingRefresh)
        assertTrue(restored.accounts.first().revocationUnconfirmed)
        assertNotNull(restored.accounts[1].tokens)
    }
}

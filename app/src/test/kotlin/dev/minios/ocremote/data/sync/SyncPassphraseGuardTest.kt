package dev.minios.ocremote.data.sync

import dev.minios.ocremote.data.repository.SyncBackend
import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import dev.minios.ocremote.di.NetworkModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPassphraseGuardTest {
    private val json = NetworkModule.provideJson()
    private val current = "fixture-current"
    private val proposed = "fixture-proposed"

    @Test fun rejectsReplacingThePassphraseForAnExistingV2SnapshotEvenWithoutABaseline() = runTest {
        val remote = encryptedPayload(current)
        val error = rejected {
            json.verifySyncPassphraseChange(proposed, true, null, false) { remote }
        }
        assertNull(error.cause)
        assertFalse(error.message.orEmpty().contains(proposed))
        assertTrue(error.message.orEmpty().contains("new empty destination"))
    }

    @Test fun doesNotDiscardV2BaselineWhenRemoteIsMissingOrAcceptsTheProposedPassphrase() = runTest {
        val baseline = encryptedPayload(current)
        for (remote in listOf(null, encryptedPayload(proposed))) {
            rejected { json.verifySyncPassphraseChange(proposed, true, baseline, true) { remote } }
        }
    }

    @Test fun recoveringTheCorrectPassphraseRetainsAVerifiedV2Baseline() = runTest {
        val baseline = encryptedPayload(proposed)
        val remote = encryptedPayload(proposed)
        assertTrue(json.verifySyncPassphraseChange(proposed, true, baseline, false) { remote })
        assertTrue(json.verifySyncPassphraseChange(proposed, false, baseline, false) { remote })
        assertTrue(json.verifySyncPassphraseChange(proposed, true, baseline, true) { null })
    }

    @Test fun recoveringTheCorrectPassphraseWorksEvenIfTheOldBaselineWasAlreadyLost() = runTest {
        val remote = encryptedPayload(proposed)
        assertFalse(json.verifySyncPassphraseChange(proposed, true, null, false) { remote })
    }

    @Test fun legacyPasswordOnlySnapshotCanStillBeExplicitlyReplaced() = runTest {
        val legacy = encryptedPayload(current, withApiKeys = false)
        assertFalse(json.verifySyncPassphraseChange(proposed, true, legacy, false) { legacy })
    }

    @Test fun retainedV2BaselineDoesNotBreakRecoveryFromAnUnreadableLegacyRemote() = runTest {
        val baseline = encryptedPayload(proposed)
        val legacyRemote = encryptedPayload(current, withApiKeys = false)
        rejected { json.verifySyncPassphraseChange(proposed, true, baseline, false) { legacyRemote } }
    }

    @Test fun firstEntryOnANewDeviceDoesNotRequireLiveAccessToTheExistingDestination() = runTest {
        var reads = 0
        assertFalse(json.verifySyncPassphraseChange(proposed, false, null, false) {
            reads++
            error("Live access is unavailable")
        })
        assertEquals(0, reads)
    }

    @Test fun newEmptyDestinationCanAcceptReplacementButAmbiguousAbsenceCannot() = runTest {
        assertFalse(json.verifySyncPassphraseChange(proposed, true, null, true) { null })
        rejected { json.verifySyncPassphraseChange(proposed, true, null, false) { null } }
    }

    @Test fun malformedUnknownAndUnreadableResponsesAndTimeoutFailClosedWithoutDetails() = runTest {
        for (response in listOf("sensitive fixture contents", """{"version":3}""", """{"version":2}""")) {
            val error = rejected {
                json.verifySyncPassphraseChange(proposed, true, null, true) { response }
            }
            assertNull(error.cause)
            assertFalse(error.stackTraceToString().contains(response))
        }
        val error = rejected {
            json.verifySyncPassphraseChange(proposed, true, null, true) { error("sensitive fixture transport detail") }
        }
        assertFalse(error.stackTraceToString().contains("sensitive fixture transport detail"))
        rejected {
            json.verifySyncPassphraseChange(proposed, true, null, true) {
                delay(30_000)
                null
            }
        }
    }

    @Test fun cancellationIsNotReportedAsValidationFailure() = runTest {
        val cancellation = CancellationException("fixture cancellation")
        val error = runCatching {
            json.verifySyncPassphraseChange(proposed, true, null, true) { throw cancellation }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(cancellation.message, error?.message)
    }

    @Test fun alternateGistAndWebDavReferencesStillProtectTheSameDestination() {
        assertTrue(sameSyncDestination(SyncBackend.GIST, "aBcdE1", "https://gist.github.com/someone/abcde1/"))
        assertFalse(sameSyncDestination(SyncBackend.GIST, "aBcdE1", ""))
        assertTrue(sameSyncDestination(
            SyncBackend.WEBDAV,
            "https://example.invalid/dav/sync.json",
            "https://EXAMPLE.invalid:443/dav/old/../sync.json#saved",
        ))
        assertFalse(sameSyncDestination(
            SyncBackend.WEBDAV, "https://example.invalid/dav/old.json", "https://example.invalid/dav/new.json",
        ))
        assertTrue(sameSyncDestination(SyncBackend.DOCUMENT, "content://fake/one", "content://fake/one"))
        assertFalse(sameSyncDestination(SyncBackend.DOCUMENT, "content://fake/one", "content://fake/two"))
    }

    private fun encryptedPayload(passphrase: String, withApiKeys: Boolean = true): String {
        val apiKeys = if (withApiKeys) mapOf(PhoneVoiceKeyStore.AUDIO_NAMESPACE to null) else emptyMap()
        return json.encodeToString(SyncPayload(
            version = if (withApiKeys) SyncPayload.API_KEYS_VERSION else SyncPayload.VERSION,
            passwordsIncluded = true,
            encryptedSecrets = json.encryptSyncSecrets(
                PasswordSecrets(mapOf("server" to "fixture-password"), apiKeys),
                passphrase.toCharArray(),
            ),
        ))
    }

    private suspend fun rejected(block: suspend () -> Unit): UnsafeSyncPassphraseChangeException {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected a sanitized passphrase rejection", error is UnsafeSyncPassphraseChangeException)
        return error as UnsafeSyncPassphraseChangeException
    }
}

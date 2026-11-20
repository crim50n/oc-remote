package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.PhoneVoiceKey
import dev.minios.ocremote.data.voice.PhoneVoiceKeyFailure
import dev.minios.ocremote.data.voice.PhoneVoiceKeyRead
import dev.minios.ocremote.data.voice.VoiceFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoicePhoneAccessTest {
    private fun key() = PhoneVoiceKey.fromUserInput("fixture-not-a-real-api-key".toCharArray())
    private fun closed(key: PhoneVoiceKey) {
        try { key.bytes(); fail("Key should have been closed") }
        catch (e: PhoneVoiceKeyFailure) { assertEquals(PhoneVoiceKeyFailure.Reason.CLOSED, e.reason) }
    }

    @Test fun successfullyDeliveredReadKeyIsClosedAndDoesNotSelectOrSaveAnything() = runTest {
        val readKey = key()
        var saves = 0
        val access = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Available(readKey) }, { saves++ }, {}, {})
        access.inspect(); runCurrent()
        assertEquals(VoiceSavedKeyStatus.AVAILABLE, access.state.value.saved)
        assertFalse(access.state.value.useSaved)
        assertFalse(access.state.value.ready)
        assertEquals(0, saves)
        closed(readKey)
        assertFalse(access.state.value.toString().contains("fixture-not"))
        access.close()
    }

    @Test fun missingAndCorruptNeedExplicitFixNeverFallbackToSomeOtherKey() = runTest {
        for ((read, expected) in listOf(
            PhoneVoiceKeyRead.Missing to VoiceSavedKeyStatus.MISSING,
            PhoneVoiceKeyRead.Corrupt to VoiceSavedKeyStatus.CORRUPT,
        )) {
            val access = VoicePhoneAccess(this, { read }, { fail("No implicit save") }, { fail("No implicit delete") }, {})
            access.inspect(); runCurrent()
            assertEquals(expected, access.state.value.saved)
            access.inspect(useSaved = true); runCurrent()
            assertFalse(access.state.value.ready)
            try { access.acquire { true }; fail() }
            catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.AUTH, e.reason) }
            access.close()
        }
    }

    @Test fun savedInputCanBeReusedForLaterCallsAndIsClearedOnRemoval() = runTest {
        var invalidations = 0
        var persisted = false
        val access = VoicePhoneAccess(this, {
            if (persisted) PhoneVoiceKeyRead.Available(key()) else PhoneVoiceKeyRead.Missing
        }, { persisted = true }, { persisted = false }, { invalidations++ })
        val input = "fixture-saved-key".toCharArray()
        access.submit(input); runCurrent()
        assertTrue(input.all { it == '\u0000' })
        assertTrue(access.state.value.ready)
        val first = access.acquire { true }
        access.endCall()
        closed(first)
        val second = access.acquire { true }
        access.endCall()
        closed(second)
        assertEquals(1, invalidations)
        access.remove(); runCurrent()
        assertFalse(persisted)
        assertFalse(access.state.value.ready)
        access.close()
    }

    @Test fun sourceChangeAndReplaceDeleteInvalidateAndCloseOwnedCallSnapshots() = runTest {
        lateinit var access: VoicePhoneAccess
        var invalidations = 0
        var saves = 0
        var deletes = 0
        access = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Available(key()) }, { saves++ }, { deletes++ },
            { invalidations++; access.endCall() })
        access.submit("fixture-first".toCharArray()); runCurrent()
        val first = access.acquire { true }
        access.submit("fixture-replacement".toCharArray()); runCurrent()
        closed(first)
        assertEquals(2, saves)
        assertTrue(access.state.value.useSaved)
        val saved = access.acquire { true }
        access.remove(); runCurrent()
        closed(saved)
        assertEquals(1, deletes)
        assertEquals(VoiceSavedKeyStatus.MISSING, access.state.value.saved)
        access.submit("fixture-source-change".toCharArray()); runCurrent()
        val active = access.acquire { true }
        access.close()
        closed(active)
        assertFalse(access.state.value.ready)
        assertEquals(4, invalidations)
    }

    @Test fun lateReadAfterUiCancellationIsOwnedAndClosedWithoutStaleSelection() = runTest {
        val release = CompletableDeferred<Unit>()
        val readKey = key()
        val access = VoicePhoneAccess(this, {
            withContext(NonCancellable) { release.await() }
            PhoneVoiceKeyRead.Available(readKey)
        }, {}, {}, {})
        access.inspect(); runCurrent()
        access.close()
        release.complete(Unit); runCurrent()
        closed(readKey)
        assertFalse(access.state.value.useSaved)
        assertFalse(access.state.value.ready)
    }

    @Test fun cancelledSaveMayHaveCommittedSoReentryReadsActualStateWithoutSelectingIt() = runTest {
        val release = CompletableDeferred<Unit>()
        var persisted = false
        var reads = 0
        val access = VoicePhoneAccess(this, {
            reads++
            if (persisted) PhoneVoiceKeyRead.Available(key()) else PhoneVoiceKeyRead.Missing
        }, {
            withContext(NonCancellable) { release.await(); persisted = true }
        }, {}, {})
        access.submit("fixture-save".toCharArray()); runCurrent()
        access.close()
        release.complete(Unit); runCurrent()
        assertTrue(persisted)
        assertFalse(access.state.value.useSaved)
        access.inspect(); runCurrent()
        assertEquals(1, reads)
        assertEquals(VoiceSavedKeyStatus.AVAILABLE, access.state.value.saved)
        assertFalse(access.state.value.useSaved)
        assertFalse(access.state.value.ready)
        access.close()
    }

    @Test fun staleCallAfterSavedReadClosesTheDeliveredKeyInsteadOfTransferringIt() = runTest {
        val second = key()
        var read = 0
        var current = true
        val access = VoicePhoneAccess(this, {
            read++
            if (read == 1) PhoneVoiceKeyRead.Available(key())
            else { current = false; PhoneVoiceKeyRead.Available(second) }
        }, {}, {}, {})
        access.inspect(useSaved = true); runCurrent()
        try { access.acquire { current }; fail() }
        catch (_: CancellationException) { }
        closed(second)
        access.close()
    }

    @Test fun idleStopStartRestoresOnlyExplicitPhoneReasoningSourceWithoutStartingOrSaving() = runTest {
        var reads = 0
        val access = VoicePhoneAccess(this, { reads++; PhoneVoiceKeyRead.Available(key()) },
            { fail("Resume must not save") }, {}, { fail("Inspection must not start/invalidate media") })
        val source = dev.minios.ocremote.data.voice.VoiceReasoningSource.PHONE_RESPONSES
        restoreVoiceReasoningAccess(source, access); runCurrent()
        assertTrue(access.state.value.ready)
        access.close()
        assertFalse(access.state.value.ready)
        restoreVoiceReasoningAccess(dev.minios.ocremote.data.voice.VoiceReasoningSource.UNSELECTED, access); runCurrent()
        assertEquals(1, reads); assertFalse(access.state.value.ready)
        restoreVoiceReasoningAccess(source, access); runCurrent()
        assertEquals(2, reads); assertTrue(access.state.value.ready)
        access.close()
    }

    @Test fun resumedReasoningReadsOnlyExplicitlySavedKeyWithoutMemoryMode() = runTest {
        val access = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Available(key()) }, {}, {}, {})
        restoreVoiceReasoningAccess(dev.minios.ocremote.data.voice.VoiceReasoningSource.PHONE_RESPONSES, access)
        runCurrent()
        assertTrue(access.state.value.useSaved)
        assertTrue(access.state.value.ready)
        access.acquire { true }.use {
            assertEquals("Bearer fixture-not-a-real-api-key", it.authorization())
        }
        access.close()
    }

    @Test fun sourceChangeAndDeletionRetireLateForegroundReasoningInspection() = runTest {
        val release = CompletableDeferred<Unit>()
        val late = key()
        var deleted = 0
        val access = VoicePhoneAccess(this, {
            withContext(NonCancellable) { release.await() }
            PhoneVoiceKeyRead.Available(late)
        }, {}, { deleted++ }, {})
        restoreVoiceReasoningAccess(dev.minios.ocremote.data.voice.VoiceReasoningSource.PHONE_RESPONSES, access)
        runCurrent()
        access.close() // Owner's explicit reasoning source change retires its generation.
        access.remove(); runCurrent()
        release.complete(Unit); runCurrent()
        closed(late)
        assertEquals(1, deleted)
        assertFalse(access.state.value.ready)
        assertFalse(access.state.value.useSaved)
        assertEquals(VoiceSavedKeyStatus.MISSING, access.state.value.saved)
        access.close()
    }
    @Test fun mediaAndReasoningLeasesHaveSeparateOwnershipAcrossEndAndKeyRemoval() = runTest {
        lateinit var media: VoicePhoneAccess
        var deleted = false
        media = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Available(key()) }, {}, { deleted = true },
            { media.endCall() })
        val reasoning = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Available(key()) }, {}, {}, {})
        media.inspect(useSaved = true); reasoning.inspect(useSaved = true); runCurrent()
        val audio = media.acquireForMedia { true }
        val text = reasoning.acquire { true }
        try {
            media.endCall(); reasoning.endCall()
            closed(text)
            assertEquals("Bearer fixture-not-a-real-api-key", audio.authorization())
            media.remove(); runCurrent()
            assertTrue(deleted)
            media.close()
            assertEquals("Bearer fixture-not-a-real-api-key", audio.authorization())
        } finally { audio.close(); media.close(); reasoning.close() }
        closed(audio)
    }

    @Test fun staleMediaReadErasesTheUndeliveredLease() = runTest {
        var current = true
        var reads = 0
        val stale = key()
        val access = VoicePhoneAccess(this, {
            if (++reads == 1) PhoneVoiceKeyRead.Available(key())
            else { current = false; PhoneVoiceKeyRead.Available(stale) }
        }, {}, {}, {})
        access.inspect(useSaved = true); runCurrent()
        try { access.acquireForMedia { current }; fail("Stale lease") }
        catch (_: CancellationException) { }
        closed(stale)
        access.close()
    }

}

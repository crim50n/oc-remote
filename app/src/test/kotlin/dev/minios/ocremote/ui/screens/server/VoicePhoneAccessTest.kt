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

    @Test fun unsavedInputIsConsumedForOneCallClosedAtEndAndNeverPersisted() = runTest {
        var invalidations = 0
        val access = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Missing }, { fail("One call must not save") }, {}, { invalidations++ })
        val input = "fixture-one-call".toCharArray()
        access.submit(input, persist = false)
        assertTrue(input.all { it == '\u0000' })
        assertTrue(access.state.value.ready)
        val snapshot = access.acquire { true }
        assertFalse(access.state.value.oneCallReady)
        assertEquals(1, invalidations)
        access.endCall()
        closed(snapshot)
        try { access.acquire { true }; fail("No implicit reuse") }
        catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.AUTH, e.reason) }
        access.close()
    }

    @Test fun sourceChangeAndReplaceDeleteInvalidateAndCloseOwnedCallSnapshots() = runTest {
        lateinit var access: VoicePhoneAccess
        var invalidations = 0
        var saves = 0
        var deletes = 0
        access = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Available(key()) }, { saves++ }, { deletes++ },
            { invalidations++; access.endCall() })
        access.submit("fixture-first".toCharArray(), false)
        val first = access.acquire { true }
        access.submit("fixture-replacement".toCharArray(), true); runCurrent()
        closed(first)
        assertEquals(1, saves)
        assertTrue(access.state.value.useSaved)
        val saved = access.acquire { true }
        access.remove(); runCurrent()
        closed(saved)
        assertEquals(1, deletes)
        assertEquals(VoiceSavedKeyStatus.MISSING, access.state.value.saved)
        access.submit("fixture-source-change".toCharArray(), false)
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
        access.submit("fixture-save".toCharArray(), true); runCurrent()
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
        restoreVoiceReasoningAccess(dev.minios.ocremote.data.voice.VoiceReasoningSource.SESSION_MODEL, access); runCurrent()
        assertEquals(1, reads); assertFalse(access.state.value.ready)
        restoreVoiceReasoningAccess(source, access); runCurrent()
        assertEquals(2, reads); assertTrue(access.state.value.ready)
        access.close()
    }

    @Test fun resumedSavedReasoningInspectionKeepsOneCallKeyPrecedence() = runTest {
        val access = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Available(key()) }, {}, {}, {})
        access.submit("explicit-one-call".toCharArray(), false)
        restoreVoiceReasoningAccess(dev.minios.ocremote.data.voice.VoiceReasoningSource.PHONE_RESPONSES, access)
        runCurrent()
        assertTrue(access.state.value.oneCallReady)
        assertFalse(access.state.value.useSaved)
        access.acquire { true }.use { assertEquals("Bearer explicit-one-call", it.authorization()) }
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
}

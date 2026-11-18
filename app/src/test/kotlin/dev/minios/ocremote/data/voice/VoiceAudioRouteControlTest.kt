package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceAudioRouteControlTest {
    private class Backend(
        var actual: VoiceAudioRouteState = VoiceAudioRouteState(VoiceAudioOutput.EARPIECE, true),
    ) : VoiceAudioRouteBackend {
        val requests = mutableListOf<Boolean>()
        var accepts = true
        override fun read() = actual
        override fun setSpeaker(enabled: Boolean): Boolean {
            requests += enabled
            return accepts
        }
    }

    @Test fun attachAndDeviceCallbacksObserveWithoutOverridingExternalOutput() {
        val control = VoiceAudioRouteControl()
        val backend = Backend(VoiceAudioRouteState(VoiceAudioOutput.EXTERNAL, true))
        val binding = control.attach(backend) { true }
        repeat(5) { binding.refresh() }
        assertEquals(VoiceAudioOutput.EXTERNAL, control.state.value.output)
        assertTrue(backend.requests.isEmpty())
        binding.close()
        assertEquals(VoiceAudioRouteState(), control.state.value)
    }

    @Test fun acceptedRequestDoesNotOptimisticallyClaimAnUnobservedSpeakerRoute() {
        val control = VoiceAudioRouteControl()
        val backend = Backend()
        val binding = control.attach(backend) { true }
        assertTrue(control.speaker(true))
        assertEquals(listOf(true), backend.requests)
        assertEquals(VoiceAudioOutput.EARPIECE, control.state.value.output)
        backend.actual = VoiceAudioRouteState(VoiceAudioOutput.SPEAKER, true)
        binding.refresh()
        assertEquals(VoiceAudioOutput.SPEAKER, control.state.value.output)
        // Refreshes/recompositions must never replay a user request.
        repeat(5) { binding.refresh() }
        assertEquals(listOf(true), backend.requests)
        binding.close()
    }

    @Test fun rejectedRequestLeavesTheActualRouteSelectedAndAllowsLaterExplicitChoice() {
        val control = VoiceAudioRouteControl()
        val backend = Backend().apply { accepts = false }
        val binding = control.attach(backend) { true }
        assertFalse(control.speaker(true))
        assertEquals(VoiceAudioOutput.EARPIECE, control.state.value.output)
        backend.accepts = true
        assertTrue(control.speaker(true))
        assertEquals(listOf(true, true), backend.requests)
        binding.close()
    }

    @Test fun arrivalBetweenUiFrameAndTapRechecksLegacyHeadsetSafety() {
        val control = VoiceAudioRouteControl()
        val backend = Backend()
        val binding = control.attach(backend) { true }
        backend.actual = voiceAudioRouteState(VoiceAudioOutput.EXTERNAL, true, true, legacyExternal = true)
        assertFalse(control.speaker(true))
        assertTrue(backend.requests.isEmpty())
        assertEquals(VoiceAudioOutput.EXTERNAL, control.state.value.output)
        assertFalse(control.state.value.canToggle)
        binding.close()
    }

    @Test fun invalidationAndStaleBindingCannotCommandOrClearTheNextLease() {
        val control = VoiceAudioRouteControl()
        val first = Backend()
        var current = true
        val old = control.attach(first) { current }
        current = false
        assertFalse(control.speaker(true))
        old.refresh()
        assertEquals(VoiceAudioRouteState(), control.state.value)
        old.close()
        val second = Backend(VoiceAudioRouteState(VoiceAudioOutput.SPEAKER, true))
        val next = control.attach(second) { true }
        old.refresh()
        old.close()
        assertEquals(VoiceAudioOutput.SPEAKER, control.state.value.output)
        assertTrue(control.speaker(false))
        assertTrue(first.requests.isEmpty())
        assertEquals(listOf(false), second.requests)
        next.close()
        assertFalse(control.speaker(true))
    }

    @Test fun failedInitialReadDoesNotStrandBindingOwnership() {
        val control = VoiceAudioRouteControl()
        val failed = object : VoiceAudioRouteBackend {
            override fun read(): VoiceAudioRouteState = error("fixture")
            override fun setSpeaker(enabled: Boolean) = false
        }
        try {
            control.attach(failed) { true }
            fail("Initial read must fail")
        } catch (_: IllegalStateException) { }
        val next = control.attach(Backend()) { true }
        assertTrue(control.state.value.canToggle)
        next.close()
    }

    @Test fun communicationDeviceApiAllowsExplicitExternalToBuiltinChoiceButLegacyDoesNot() {
        assertTrue(voiceAudioRouteState(VoiceAudioOutput.EXTERNAL, true, true).canToggle)
        assertFalse(voiceAudioRouteState(VoiceAudioOutput.EXTERNAL, true, true, legacyExternal = true).canToggle)
        assertTrue(voiceAudioRouteState(VoiceAudioOutput.EARPIECE, true, true).canToggle)
        assertTrue(voiceAudioRouteState(VoiceAudioOutput.SPEAKER, true, true).canToggle)
    }

    @Test fun tabletMissingOutputAndUnknownRoutesNeverAdvertiseAnEarpieceToggle() {
        assertFalse(voiceAudioRouteState(VoiceAudioOutput.SPEAKER, true, false).canToggle)
        assertFalse(voiceAudioRouteState(VoiceAudioOutput.EARPIECE, false, true).canToggle)
        assertFalse(voiceAudioRouteState(VoiceAudioOutput.UNKNOWN, true, true).canToggle)
    }

    @Test fun legacyReadsPlatformFlagsAndHeadsetsRatherThanLastRequest() {
        assertEquals(VoiceAudioRouteState(VoiceAudioOutput.EARPIECE, true),
            legacyVoiceAudioRouteState(false, false, false, true, true))
        assertEquals(VoiceAudioRouteState(VoiceAudioOutput.SPEAKER, true),
            legacyVoiceAudioRouteState(true, false, false, true, true))
        assertEquals(VoiceAudioRouteState(VoiceAudioOutput.EXTERNAL, false),
            legacyVoiceAudioRouteState(true, true, false, true, true))
        assertEquals(VoiceAudioRouteState(VoiceAudioOutput.EXTERNAL, false),
            legacyVoiceAudioRouteState(false, false, true, true, true))
        // An existing speaker override is observed, but a legacy headset cannot be
        // safely controlled with speaker flags alone.
        assertEquals(VoiceAudioRouteState(VoiceAudioOutput.SPEAKER, false),
            legacyVoiceAudioRouteState(true, false, true, true, true))
    }

    @Test fun legacyTabletWithoutSpeakerOverrideStillObservesItsOnlyBuiltinOutput() {
        assertEquals(VoiceAudioRouteState(VoiceAudioOutput.SPEAKER, false),
            legacyVoiceAudioRouteState(false, false, false, true, false))
        assertEquals(VoiceAudioRouteState(),
            legacyVoiceAudioRouteState(false, false, false, false, false))
    }

    @Test fun processLeaseGateRejectsOverlapUntilReleaseAndIgnoresStaleRelease() {
        val gate = VoiceAudioLeaseGate()
        val first = Any()
        val second = Any()
        assertTrue(gate.claim(first))
        assertFalse(gate.claim(second))
        gate.release(second)
        assertFalse(gate.claim(second))
        gate.release(first)
        assertTrue(gate.claim(second))
        gate.release(first)
        assertFalse(gate.claim(first))
        gate.release(second)
        assertTrue(gate.claim(first))
    }
}

package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceCommunicationRoutingTest {
    private val earpiece = VoiceCommunicationDevice(1, VoiceCommunicationKind.EARPIECE)
    private val speaker = VoiceCommunicationDevice(2, VoiceCommunicationKind.SPEAKER)
    private val bluetooth = VoiceCommunicationDevice(3, VoiceCommunicationKind.BLUETOOTH)
    private val usb = VoiceCommunicationDevice(4, VoiceCommunicationKind.USB)
    private val wired = VoiceCommunicationDevice(5, VoiceCommunicationKind.WIRED)
    private val aid = VoiceCommunicationDevice(6, VoiceCommunicationKind.HEARING_AID)

    @Test fun autoSelectsAlreadyConnectedHeadphonesInsteadOfThePhoneEarpiece() {
        for (headset in listOf(bluetooth, usb, wired, aid)) {
            val devices = VoiceCommunicationSnapshot(listOf(earpiece, speaker, headset), earpiece.id)
            assertEquals(headset, preferredVoiceCommunicationDevice(devices, false))
            assertEquals(speaker, preferredVoiceCommunicationDevice(devices, true))
        }
    }

    @Test fun currentHeadsetIsStableAmongSeveralConnectedOutputs() {
        val devices = VoiceCommunicationSnapshot(listOf(earpiece, speaker, usb, bluetooth), bluetooth.id)
        assertEquals(bluetooth, preferredVoiceCommunicationDevice(devices, false))
    }

    @Test fun turningSpeakerOffReturnsToHeadphonesNotAlwaysToEarpiece() {
        var actual = VoiceCommunicationSnapshot(listOf(earpiece, speaker, bluetooth), earpiece.id)
        val requests = mutableListOf<Int>()
        val routing = VoiceCommunicationRouting({ actual }, { requests += it; true })
        assertTrue(routing.start(false))
        assertEquals(bluetooth.id, routing.requestedId)
        // An accepted asynchronous request does not change the observed platform output.
        assertEquals(earpiece.id, actual.activeId)
        actual = actual.copy(activeId = bluetooth.id)
        assertTrue(routing.select(true))
        actual = actual.copy(activeId = speaker.id)
        assertTrue(routing.select(false))
        assertEquals(listOf(bluetooth.id, speaker.id, bluetooth.id), requests)
    }

    @Test fun autoHandlesHeadphonesConnectedDuringCallWithoutReplayingOnOrdinaryRefresh() {
        var actual = VoiceCommunicationSnapshot(listOf(earpiece, speaker), earpiece.id)
        val requests = mutableListOf<Int>()
        val routing = VoiceCommunicationRouting({ actual }, { requests += it; true })
        assertTrue(routing.start(false))
        actual = actual.copy(devices = actual.devices + bluetooth)
        routing.devicesChanged()
        repeat(5) { routing.devicesChanged() }
        assertEquals(listOf(earpiece.id, bluetooth.id), requests)
        actual = actual.copy(activeId = bluetooth.id)
        repeat(5) { routing.devicesChanged() }
        assertEquals(2, requests.size)
    }

    @Test fun explicitSpeakerSurvivesHeadphoneArrivalUntilUserReturnsToAuto() {
        var actual = VoiceCommunicationSnapshot(listOf(earpiece, speaker), earpiece.id)
        val requests = mutableListOf<Int>()
        val routing = VoiceCommunicationRouting({ actual }, { requests += it; true })
        assertTrue(routing.start(true))
        actual = actual.copy(devices = actual.devices + bluetooth, activeId = speaker.id)
        routing.devicesChanged()
        assertEquals(listOf(speaker.id), requests)
        assertTrue(routing.select(false))
        assertEquals(listOf(speaker.id, bluetooth.id), requests)
    }

    @Test fun rejectedRequestIsNotReportedAsAppliedAndDoesNotReplacePreviousMode() {
        var actual = VoiceCommunicationSnapshot(listOf(earpiece, speaker), earpiece.id)
        val requests = mutableListOf<Int>()
        var accepted = true
        val routing = VoiceCommunicationRouting({ actual }, { requests += it; accepted })
        assertTrue(routing.start(false))
        accepted = false
        assertFalse(routing.select(true))
        assertEquals(earpiece.id, routing.requestedId)
        accepted = true
        actual = actual.copy(devices = actual.devices + usb)
        routing.devicesChanged()
        assertEquals(listOf(earpiece.id, speaker.id, usb.id), requests)
    }

    @Test fun tabletWithHeadsetCanToggleEvenWithoutAnEarpiece() {
        assertTrue(voiceAudioRouteState(VoiceAudioOutput.EXTERNAL, true, false).canToggle)
        assertTrue(voiceAudioRouteState(VoiceAudioOutput.SPEAKER, true, false, hasHeadset = true).canToggle)
        assertFalse(voiceAudioRouteState(VoiceAudioOutput.SPEAKER, true, false).canToggle)
        assertEquals(bluetooth, preferredVoiceCommunicationDevice(
            VoiceCommunicationSnapshot(listOf(speaker, bluetooth), speaker.id), false))
    }

    @Test fun removedAndUnsupportedDevicesNeverWinSelection() {
        assertEquals(earpiece, preferredVoiceCommunicationDevice(
            VoiceCommunicationSnapshot(listOf(earpiece, speaker), bluetooth.id), false))
        assertEquals(speaker, preferredVoiceCommunicationDevice(
            VoiceCommunicationSnapshot(listOf(speaker), null), false))
        assertNull(preferredVoiceCommunicationDevice(VoiceCommunicationSnapshot(
            listOf(VoiceCommunicationDevice(8, VoiceCommunicationKind.OTHER)), null), false))
    }

    @Test fun switchingBackBeforeTheFirstRequestIsObservedSupersedesTheOldRequest() {
        val actual = VoiceCommunicationSnapshot(listOf(earpiece, speaker, bluetooth), bluetooth.id)
        val requests = mutableListOf<Int>()
        val routing = VoiceCommunicationRouting({ actual }, { requests += it; true })
        assertTrue(routing.start(false))
        assertTrue(routing.select(true))
        assertTrue(routing.select(false))
        assertEquals(listOf(bluetooth.id, speaker.id, bluetooth.id), requests)
    }
}

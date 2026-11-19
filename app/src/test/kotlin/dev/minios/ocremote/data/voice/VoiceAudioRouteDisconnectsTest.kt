package dev.minios.ocremote.data.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure callback-order fixtures: no AudioManager, hardware, microphone or provider access. */
class VoiceAudioRouteDisconnectsTest {
    private val speaker = 1
    private val bluetooth = 10
    private val usb = 20

    @Test fun unusedBluetoothAndUsbRemovalWhileSpeakerIsActiveDoesNotStop() {
        for (unused in listOf(bluetooth, usb)) {
            val routes = VoiceAudioRouteDisconnects()
            routes.observe(null, setOf(speaker, bluetooth, usb))
            assertFalse(routes.removed(setOf(unused)))
            routes.observe(null, setOf(speaker, bluetooth, usb) - unused)
        }
    }

    @Test fun unusedRemovalAfterSpeakerCallbackDoesNotStop() {
        for (unused in listOf(bluetooth, usb)) {
            val routes = VoiceAudioRouteDisconnects()
            routes.observe(null, setOf(speaker, bluetooth, usb))
            routes.observe(null, setOf(speaker, bluetooth, usb) - unused)
            assertFalse(routes.removed(setOf(unused)))
        }
    }

    @Test fun unusedExternalRemovalWhileAnotherHeadsetIsActiveDoesNotStopInEitherOrder() {
        for ((active, unused) in listOf(bluetooth to usb, usb to bluetooth)) {
            for (routeCallbackFirst in listOf(false, true)) {
                val routes = VoiceAudioRouteDisconnects()
                routes.observe(active, setOf(speaker, bluetooth, usb))
                if (routeCallbackFirst) routes.observe(active, setOf(speaker, active))
                assertFalse(routes.removed(setOf(unused)))
                routes.observe(active, setOf(speaker, active))
                assertTrue(routes.removed(setOf(active)))
            }
        }
    }

    @Test fun activeExternalRemovalBeforeFallbackCallbackStops() {
        for (active in listOf(bluetooth, usb)) {
            val routes = VoiceAudioRouteDisconnects()
            routes.observe(active, setOf(speaker, active))
            assertTrue(routes.removed(setOf(active)))
            routes.observe(null, setOf(speaker))
            assertFalse(routes.removed(setOf(active)))
        }
    }

    @Test fun fallbackCallbackBeforeActiveExternalRemovalRetainsTheLostOutputIdentity() {
        for (active in listOf(bluetooth, usb)) {
            val routes = VoiceAudioRouteDisconnects()
            routes.observe(active, setOf(speaker, active))
            repeat(3) { routes.observe(null, setOf(speaker)) }
            assertTrue(routes.removed(setOf(active)))
            assertFalse(routes.removed(setOf(active)))
        }
    }

    @Test fun removalOfActiveHeadsetStillStopsWhenFallbackAlreadySelectedAnotherHeadset() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(bluetooth, setOf(speaker, bluetooth, usb))
        routes.observe(usb, setOf(speaker, usb))
        assertTrue(routes.removed(setOf(bluetooth)))
    }

    @Test fun unrelatedRemovalDoesNotEraseAnActiveDisconnectAwaitingItsCallback() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(bluetooth, setOf(speaker, bluetooth, usb))
        routes.observe(null, setOf(speaker))
        assertFalse(routes.removed(setOf(usb)))
        routes.observe(null, setOf(speaker))
        assertTrue(routes.removed(setOf(bluetooth)))
    }

    @Test fun deliberateHandoffToSpeakerMakesStillAvailableHeadsetUnused() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(bluetooth, setOf(speaker, bluetooth, usb))
        routes.observe(null, setOf(speaker, bluetooth, usb))
        // The device later disappears, but was no longer the active communication route.
        routes.observe(null, setOf(speaker, usb))
        assertFalse(routes.removed(setOf(bluetooth)))
    }

    @Test fun deliberateHandoffToAnotherHeadsetDoesNotRetainTheOldAvailableOutput() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(bluetooth, setOf(speaker, bluetooth, usb))
        routes.observe(usb, setOf(speaker, bluetooth, usb))
        routes.observe(usb, setOf(speaker, usb))
        assertFalse(routes.removed(setOf(bluetooth)))
        assertTrue(routes.removed(setOf(usb)))
    }

    @Test fun unknownLegacyOutputNeverGuessesWhichOfSeveralHeadsetsWasActive() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(null, setOf(speaker, bluetooth, usb))
        assertFalse(routes.removed(setOf(bluetooth, usb)))
    }
    @Test fun a2dpProfileDropDoesNotEndLiveScoCommunication() {
        val speaker = 1
        val sco = 42
        val a2dp = 43
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(sco, setOf(speaker, sco, a2dp))
        // Samsung may broadcast AUDIO_BECOMING_NOISY as the music A2DP profile
        // disappears, while the call's independent Bluetooth SCO device is intact.
        assertFalse(routes.noisyRequiresStop(sco, setOf(speaker, sco)))
        assertFalse(routes.removed(setOf(a2dp)))
        assertFalse(routes.noisyRequiresStop(sco, setOf(speaker, sco)))
        assertTrue("Genuine SCO removal still stops", routes.removed(setOf(sco)))
    }

    @Test fun noisyPrecedesRealVoiceHeadsetRemovalAndMustStillStopSafely() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(bluetooth, setOf(speaker, bluetooth, usb))
        // The platform reports a built-in fallback before onAudioDevicesRemoved.
        assertTrue(routes.noisyRequiresStop(null, setOf(speaker, usb)))
        assertTrue(routes.removed(setOf(bluetooth)))
        assertFalse(routes.removed(setOf(bluetooth)))
    }

    @Test fun noisyDoesNotStopOnSafeUserHandoffToBuiltinSpeaker() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(bluetooth, setOf(speaker, bluetooth, usb))
        routes.observe(null, setOf(speaker, bluetooth, usb)) // Explicit speaker handoff
        assertFalse(routes.noisyRequiresStop(null, setOf(speaker, usb)))
        assertFalse(routes.removed(setOf(bluetooth)))
    }

    @Test fun staleCommunicationDeviceIdMissingFromAvailableOutputsIsUnsafe() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(bluetooth, setOf(speaker, bluetooth))
        // The AudioManager may return a stale device while the available list has
        // already dropped it. The noisy decision must not trust that stale ID.
        assertTrue(routes.noisyRequiresStop(bluetooth, setOf(speaker)))
    }

    @Test fun noisyFromUnrelatedBluetoothProfileWhileUsingEarpieceIsHarmless() {
        val routes = VoiceAudioRouteDisconnects()
        routes.observe(null, setOf(speaker, bluetooth, usb))
        assertFalse(routes.noisyRequiresStop(null, setOf(speaker, usb)))
        assertFalse(routes.hasLostExternal())
    }

    @org.junit.Test fun noisyNotificationIsRelevantOnlyForAnActiveOrJustLostHeadset() {
        val tracker = VoiceAudioRouteDisconnects()
        org.junit.Assert.assertFalse(tracker.hasActiveOrLostExternal())
        tracker.observe(7, setOf(1, 7))
        org.junit.Assert.assertTrue(tracker.hasActiveOrLostExternal())
        tracker.observe(null, setOf(1, 7)) // Explicit handoff while headset remains connected.
        org.junit.Assert.assertFalse(tracker.hasActiveOrLostExternal())
        tracker.observe(7, setOf(1, 7))
        tracker.observe(null, setOf(1)) // Lost headset before removal callback.
        org.junit.Assert.assertTrue(tracker.hasActiveOrLostExternal())
        tracker.removed(setOf(7))
        org.junit.Assert.assertFalse(tracker.hasActiveOrLostExternal())
    }

}

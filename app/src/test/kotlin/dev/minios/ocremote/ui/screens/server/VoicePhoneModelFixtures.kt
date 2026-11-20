package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.testPhoneVoiceModels
import dev.minios.ocremote.data.voice.VoiceCatalogOrigin
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels

/** Synthetic account model inventory used by unit fixtures, never shipped with the app. */
internal fun phoneModels() = VoiceModels(
    testPhoneVoiceModels.map {
        VoiceModel(it, "openai", listOf("webrtc"), true, VoiceCatalogOrigin.IMPLEMENTED_PHONE_ROUTE)
    },
    "gpt-realtime-2.1",
)

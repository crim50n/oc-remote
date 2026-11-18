package dev.minios.ocremote.voice

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.minios.ocremote.data.voice.VoiceCallRuntime

/** Debug-only test access to the exact runtime injected into the real microphone service. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface VoiceBackgroundTestAccess {
    fun voiceCallRuntime(): VoiceCallRuntime
}

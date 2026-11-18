package dev.minios.ocremote.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.minios.ocremote.data.voice.VoiceCallForeground
import dev.minios.ocremote.service.AndroidVoiceCallForeground

@Module
@InstallIn(SingletonComponent::class)
abstract class VoiceCallModule {
    @Binds
    abstract fun voiceCallForeground(implementation: AndroidVoiceCallForeground): VoiceCallForeground
}

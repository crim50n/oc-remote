package dev.minios.ocremote.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.service.AndroidServerConnectionCommands

@Module
@InstallIn(SingletonComponent::class)
abstract class ServerConnectionModule {
    @Binds
    abstract fun connectionCommands(implementation: AndroidServerConnectionCommands): ServerConnectionCommands
}

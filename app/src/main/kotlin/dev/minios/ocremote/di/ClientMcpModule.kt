package dev.minios.ocremote.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.minios.ocremote.data.repository.ClientMcpBridge
import dev.minios.ocremote.data.repository.ClientMcpRepository

@Module
@InstallIn(SingletonComponent::class)
abstract class ClientMcpModule {
    @Binds abstract fun bridge(repository: ClientMcpRepository): ClientMcpBridge
}

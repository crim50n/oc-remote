package dev.minios.ocremote.voice

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.minios.ocremote.data.voice.PhoneSubscriptionRepository

/** Debug-only access to the existing singleton; never exports credentials. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface PhoneSubscriptionCatalogTestAccess {
    fun phoneSubscriptionRepository(): PhoneSubscriptionRepository
}

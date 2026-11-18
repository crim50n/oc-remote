package dev.minios.ocremote.di

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.minios.ocremote.data.repository.GlobalFileTransferManager

/** Application/root-navigation access without creating a screen-owned transfer instance. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface FileTransfersEntryPoint {
    fun fileTransfers(): GlobalFileTransferManager
}

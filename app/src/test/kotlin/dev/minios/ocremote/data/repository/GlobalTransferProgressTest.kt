package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.GlobalTransferStage
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.TransferFailure
import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.TransferPhase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

class GlobalTransferProgressTest {
    private fun queue(
        scope: CoroutineScope,
        recovery: () -> TransferRecovery = { TransferRecovery() },
        operation: suspend ((Long, Long?) -> Unit) -> TransferResult,
    ) = GlobalTransferQueue(scope, object : TransferForeground {
        override fun start(id: String) = Unit
        override suspend fun awaitReady(id: String) = Unit
        override fun finished(id: String) = Unit
    }, execute = { _: String, progress -> operation(progress) }, renew = { value, _ -> value },
        onError = {}, clockMs = { 0 }, recovery = { recovery() })

    @Test fun finalReceivedBytesArePublishedBeforeTheOperationFinishes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val received = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val queue = queue(scope) { progress ->
            progress(1, 79_000_000); progress(79_000_000, 79_000_000)
            received.complete(Unit); finish.await(); TransferResult()
        }
        try {
            queue.enqueue("owner", "app.apk", TransferKind.DOWNLOAD, "request", false)
            withTimeout(5000) { received.await() }
            val item = queue.transfers.value.single()
            assertEquals(GlobalTransferStatus.RUNNING, item.status)
            assertEquals(79_000_000L, item.file.bytes)
            assertEquals(100, item.progressPercent)
        } finally { finish.complete(Unit); scope.cancel() }
    }

    @Test fun newlyKnownTotalIsPublishedWithoutWaitingForAnotherChunk() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val received = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val queue = queue(scope) { progress ->
            progress(50, null); progress(50, 100)
            received.complete(Unit); finish.await(); TransferResult()
        }
        try {
            queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "request", false)
            withTimeout(5000) { received.await() }
            val item = queue.transfers.value.single()
            assertEquals(50L, item.file.bytes)
            assertEquals(100L, item.file.total)
            assertEquals(50, item.progressPercent)
        } finally { finish.complete(Unit); scope.cancel() }
    }

    @Test fun lastThrottledChunkIsPublishedEvenWhenTheNetworkGoesQuiet() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val finish = CompletableDeferred<Unit>()
        val queue = queue(scope) { progress ->
            progress(1, null); progress(500, null)
            finish.await(); TransferResult()
        }
        try {
            queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "request", false)
            val item = withTimeout(5000) {
                queue.transfers.first { it.singleOrNull()?.file?.bytes == 500L }
            }.single()
            assertTrue(item.active)
            assertNull(item.file.total)
            assertNull(item.progressPercent)
        } finally { finish.complete(Unit); scope.cancel() }
    }

    @Test fun verifiedSavingSnapshotUsesCommittedBytesBeforeTheFinalProgressCallback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val received = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val recovery = AtomicReference(TransferRecovery(durable = true, total = 100))
        val id = UUID.randomUUID().toString()
        lateinit var queue: GlobalTransferQueue<String>
        queue = queue(scope, recovery = { recovery.get() }) { progress ->
            progress(1, 100)
            recovery.set(TransferRecovery(durable = true, bytes = 100, total = 100,
                localComplete = true, stage = GlobalTransferStage.SAVING))
            queue.refresh(id)
            received.complete(Unit); finish.await(); progress(100, 100); TransferResult()
        }
        try {
            queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "request", false, id = id)
            withTimeout(5000) { received.await() }
            val item = queue.transfers.value.single()
            assertEquals(100L, item.file.bytes)
            assertEquals(100L, item.file.total)
            assertEquals(GlobalTransferStage.SAVING, item.stage)
            assertNull("The local save is not finished", item.progressPercent)
            assertTrue(item.active)
        } finally { finish.complete(Unit); scope.cancel() }
    }

    @Test fun delayedProgressCannotChangeACompletedTransferBackToRunning() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val queue = queue(scope) { progress ->
            progress(1, null); progress(500, null); TransferResult()
        }
        try {
            queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "request", false)
            withTimeout(5000) { queue.transfers.first { it.singleOrNull()?.status == GlobalTransferStatus.COMPLETED } }
            delay(350)
            val item = queue.transfers.value.single()
            assertEquals(GlobalTransferStatus.COMPLETED, item.status)
            assertEquals(TransferPhase.COMPLETED, item.file.phase)
            assertEquals(500L, item.file.bytes)
            assertFalse(item.active)
        } finally { scope.cancel() }
    }

    @Test fun cacheCapacityAndSpoolStorageFailuresStayDistinct() = runBlocking {
        for ((error, expected) in listOf(
            TransferCacheLimit() to TransferFailure.CACHE_LIMIT,
            TransferStorageLimit() to TransferFailure.STORAGE_LIMIT,
        )) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = queue(scope) { throw error }
            try {
                queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "request", false)
                val item = withTimeout(5000) { queue.transfers.first { it.singleOrNull()?.active == false } }.single()
                assertEquals(expected, item.failure)
                assertEquals(1, item.attempt)
            } finally { scope.cancel() }
        }
    }
}

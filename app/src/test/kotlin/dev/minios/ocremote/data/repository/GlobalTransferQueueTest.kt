package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.TransferFailure
import dev.minios.ocremote.domain.model.TransferKind
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class GlobalTransferQueueTest {
    private class Gate : TransferForeground {
        val ready = CompletableDeferred<Unit>()
        var rejection: Exception? = null
        val admissions = AtomicInteger()
        val retirements = AtomicInteger()
        override fun start(id: String) { admissions.incrementAndGet(); rejection?.let { throw it } }
        override suspend fun awaitReady(id: String) { ready.await() }
        override fun finished(id: String) { retirements.incrementAndGet() }
    }

    @Test fun navigationOwnerCanDisappearWhileAdmittedTransferFinishes() = runBlocking {
        val application = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val viewModel = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate()
        val began = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val writes = AtomicInteger()
        val queue = GlobalTransferQueue(application, gate,
            execute = { _: String, progress ->
                writes.incrementAndGet(); progress(3, 6); began.complete(Unit)
                finish.await(); progress(6, 6); TransferResult("content://result", "text/plain")
            }, renew = { request, _ -> request }, onError = { throw AssertionError(it) })
        try {
            val id = requireNotNull(queue.enqueue("route", "file", TransferKind.DOWNLOAD, "snapshot", false))
            // Admission is synchronous, but work is gated on successful startForeground acknowledgement.
            assertEquals(1, gate.admissions.get())
            assertEquals(0, writes.get())
            gate.ready.complete(Unit)
            withTimeout(5000) { began.await() }
            val collector = viewModel.launch { queue.transfers.collect { } }
            viewModel.cancel(); collector.join()
            assertTrue(queue.transfers.value.single().active)
            finish.complete(Unit)
            val completed = withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.COMPLETED } }.single()
            assertEquals(id, completed.id)
            assertEquals(6L, completed.file.bytes)
            assertEquals("content://result", completed.file.uri)
            assertFalse(queue.retry(id))
            assertEquals(1, writes.get())
        } finally { application.cancel(); viewModel.cancel() }
    }

    @Test fun rejectedForegroundStartCannotDispatchWorkAndCanBeRetriedExplicitlyOnce() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { rejection = IllegalStateException("background start rejected") }
        val writes = AtomicInteger()
        val hold = CompletableDeferred<Unit>()
        val queue = GlobalTransferQueue(scope, gate, execute = { _: String, _ ->
            writes.incrementAndGet(); hold.await(); TransferResult()
        }, renew = { request, _ -> request }, onError = {})
        try {
            val id = requireNotNull(queue.enqueue("owner", "upload", TransferKind.UPLOAD, "source", false))
            assertEquals(TransferFailure.START_REJECTED, queue.transfers.value.single().failure)
            assertEquals(0, writes.get())
            assertTrue(queue.stopIfIdle { })
            gate.rejection = null; gate.ready.complete(Unit)
            assertTrue(queue.retry(id))
            assertFalse(queue.retry(id))
            hold.complete(Unit)
            withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.COMPLETED } }
            assertEquals(1, writes.get())
            assertEquals(2, queue.transfers.value.single().attempt)
        } finally { scope.cancel() }
    }

    @Test fun cancellationWaitsForNonCancellableCloseAndPartialCleanup() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val opened = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val allowClose = CompletableDeferred<Unit>()
        var closed = false
        val destination = ByteArrayOutputStream()
        val failures = AtomicInteger()
        val queue = GlobalTransferQueue(scope, gate, execute = { _: String, progress ->
            try {
                destination.write(byteArrayOf(1, 2)); progress(2, null); opened.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleaning.complete(Unit); allowClose.await()
                    destination.close(); closed = true; destination.reset()
                }
            }
        }, renew = { request, _ -> request }, onError = { failures.incrementAndGet() })
        try {
            val id = requireNotNull(queue.enqueue("owner", "download", TransferKind.DOWNLOAD, "source", true))
            withTimeout(5000) { opened.await() }
            queue.cancel(id)
            withTimeout(5000) { cleaning.await() }
            queue.failActive(TransferFailure.SERVICE_STOPPED)
            assertTrue(queue.transfers.value.single().active)
            assertFalse(queue.stopIfIdle { fail("Cannot stop while cleanup owns the stream") })
            allowClose.complete(Unit)
            val canceled = withTimeout(5000) { queue.transfers.first { !it.single().active } }.single()
            assertEquals(GlobalTransferStatus.CANCELED, canceled.status)
            assertNull(canceled.failure); assertNull(canceled.file.uri)
            assertTrue(closed); assertEquals(0, destination.size()); assertEquals(0, failures.get())
            assertFalse(queue.retry(id)) // Deleted SAF document must never be silently reused.
        } finally { allowClose.complete(Unit); scope.cancel() }
    }

    @Test fun failedUploadIsNotAutomaticallyReissuedAndDuplicateManualRetriesDoNotDuplicateMutation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val attempts = AtomicInteger()
        val holdRetry = CompletableDeferred<Unit>()
        val queue = GlobalTransferQueue(scope, gate, execute = { _: String, progress ->
            progress(100, null)
            if (attempts.incrementAndGet() == 1) throw IOException("response was lost")
            holdRetry.await(); TransferResult()
        }, renew = { request, _ -> request }, onError = {})
        try {
            val id = requireNotNull(queue.enqueue("owner", "upload", TransferKind.UPLOAD, "immutable-source-and-target", false))
            val failed = withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.FAILED } }.single()
            assertEquals(100L, failed.file.bytes)
            assertFalse(failed.canResume)
            assertTrue(failed.canRestart)
            assertTrue(failed.remoteMutationUncertain)
            assertEquals(1, attempts.get())
            assertTrue(queue.retry(id)); assertFalse(queue.retry(id))
            holdRetry.complete(Unit)
            withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.COMPLETED } }
            assertEquals(2, attempts.get())
            assertFalse(queue.transfers.value.single().remoteMutationUncertain)
        } finally { scope.cancel() }
    }

    @Test fun boundedQueueSerializesOperationsAndRetainsOnlyFiniteRecentItems() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val hold = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val maximum = AtomicInteger()
        val removed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val queue = GlobalTransferQueue(scope, gate, execute = { _: String, _ ->
            val count = running.incrementAndGet(); maximum.accumulateAndGet(count, ::maxOf)
            try { entered.complete(Unit); hold.await(); TransferResult() } finally { running.decrementAndGet() }
        }, renew = { request, _ -> request }, onError = {}, maxActive = 2, maxRecent = 1,
            removed = { removed += it.id })
        try {
            val first = requireNotNull(queue.enqueue("a", "first", TransferKind.DOWNLOAD, "a", false))
            withTimeout(5000) { entered.await() }
            requireNotNull(queue.enqueue("b", "second", TransferKind.DOWNLOAD, "b", false))
            assertNull(queue.enqueue("c", "third", TransferKind.DOWNLOAD, "c", false))
            assertEquals(2, gate.admissions.get())
            hold.complete(Unit)
            withTimeout(5000) { queue.transfers.first { it.size == 1 && !it.single().active } }
            assertEquals(1, maximum.get())
            assertEquals(listOf(first), removed.toList())
            val id = queue.transfers.value.single().id
            queue.dismiss(id); assertTrue(queue.transfers.value.isEmpty())
            assertEquals(listOf(first, id), removed.toList())
        } finally { hold.complete(Unit); scope.cancel() }
    }

    @Test fun serviceTimeoutSurfacesFailureOnlyAfterCleanupAndDoesNotRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val opened = CompletableDeferred<Unit>()
        var closed = false
        val queue = GlobalTransferQueue(scope, gate, execute = { _: String, _ ->
            try { opened.complete(Unit); awaitCancellation() } finally { closed = true }
        }, renew = { request, _ -> request }, onError = {})
        try {
            queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "snapshot", false)
            withTimeout(5000) { opened.await() }
            queue.failActive(TransferFailure.TIME_LIMIT)
            val failed = withTimeout(5000) { queue.transfers.first { !it.single().active } }.single()
            assertTrue(closed)
            assertEquals(GlobalTransferStatus.FAILED, failed.status)
            assertEquals(TransferFailure.TIME_LIMIT, failed.failure)
            assertEquals(1, gate.admissions.get())
        } finally { scope.cancel() }
    }

    @Test fun progressIsThrottledButTerminalBytesAreExact() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val checkpoint = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val queue = GlobalTransferQueue(scope, gate, execute = { _: String, progress ->
            progress(1, 1000)
            repeat(998) { progress(it + 2L, 1000) }
            checkpoint.complete(Unit); finish.await(); progress(1000, 1000); TransferResult()
        }, renew = { request, _ -> request }, onError = {}, clockMs = { 0 })
        try {
            queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "snapshot", false)
            withTimeout(5000) { checkpoint.await() }
            assertEquals(1L, queue.transfers.value.single().file.bytes)
            finish.complete(Unit)
            val done = withTimeout(5000) { queue.transfers.first { !it.single().active } }.single()
            assertEquals(1000L, done.file.bytes)
        } finally { finish.complete(Unit); scope.cancel() }
    }

    @Test fun cancelingQueuedMiddleEntryDoesNotLetLaterWorkOvertakeItsPredecessor() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val opened = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val order = java.util.concurrent.CopyOnWriteArrayList<String>()
        val queue = GlobalTransferQueue(scope, gate, execute = { request: String, _ ->
            order += request
            if (request == "first") { opened.complete(Unit); finishFirst.await() }
            TransferResult()
        }, renew = { request, _ -> request }, onError = {})
        try {
            queue.enqueue("owner", "first", TransferKind.DOWNLOAD, "first", false)
            withTimeout(5000) { opened.await() }
            val second = requireNotNull(queue.enqueue("owner", "second", TransferKind.DOWNLOAD, "second", false))
            queue.enqueue("owner", "third", TransferKind.DOWNLOAD, "third", false)
            queue.cancel(second)
            withTimeout(5000) { queue.transfers.first { it.first { item -> item.id == second }.status == GlobalTransferStatus.CANCELED } }
            assertEquals(listOf("first"), order.toList())
            finishFirst.complete(Unit)
            withTimeout(5000) { queue.transfers.first { it.none { item -> item.active } } }
            assertEquals(listOf("first", "third"), order.toList())
        } finally { finishFirst.complete(Unit); scope.cancel() }
    }

    @Test fun obsoleteServiceCanFailOnlyItsOwnAdmissionsAndNewQueuedWorkStillCompletes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val opened = CompletableDeferred<Unit>()
        val queue = GlobalTransferQueue(scope, gate, execute = { request: String, _ ->
            if (request == "old-service") { opened.complete(Unit); awaitCancellation() }
            TransferResult()
        }, renew = { request, _ -> request }, onError = {})
        try {
            val old = requireNotNull(queue.enqueue("owner", "first", TransferKind.DOWNLOAD, "old-service", false))
            withTimeout(5000) { opened.await() }
            val next = requireNotNull(queue.enqueue("owner", "next", TransferKind.DOWNLOAD, "new-service", false))
            queue.fail(setOf(old), TransferFailure.SERVICE_STOPPED)
            val all = withTimeout(5000) { queue.transfers.first { it.none { item -> item.active } } }
            assertEquals(TransferFailure.SERVICE_STOPPED, all.first { it.id == old }.failure)
            assertEquals(GlobalTransferStatus.COMPLETED, all.first { it.id == next }.status)
        } finally { scope.cancel() }
    }

    @Test fun cancelSupersedingPauseDuringCheckpointMustDeleteBeforeAcknowledgingCancellation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val began = CompletableDeferred<Unit>()
        val checkpointing = CompletableDeferred<Unit>()
        val releaseCheckpoint = CompletableDeferred<Unit>()
        var retained = true
        val queue = GlobalTransferQueue(scope, gate, execute = { _: String, progress ->
            progress(3, 6); began.complete(Unit); awaitCancellation()
        }, renew = { request, _ -> request }, onError = {}, recovery = {
            TransferRecovery(durable = retained, bytes = 3, total = 6, canPause = retained, canResume = retained)
        }, settled = { _, stop ->
            if (stop == TransferStop.PAUSE) { checkpointing.complete(Unit); releaseCheckpoint.await() }
            if (stop == TransferStop.CANCEL) retained = false
        })
        try {
            val id = requireNotNull(queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "spool", false))
            withTimeout(5000) { began.await() }
            assertTrue(queue.pause(id))
            withTimeout(5000) { checkpointing.await() }
            queue.cancel(id)
            releaseCheckpoint.complete(Unit)
            val canceled = withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.CANCELED } }.single()
            assertFalse(retained)
            assertFalse(canceled.durable)
            assertFalse(canceled.canResume)
            assertEquals(1, gate.admissions.get())
            assertEquals(1, gate.retirements.get())
        } finally { releaseCheckpoint.complete(Unit); scope.cancel() }
    }

    @Test fun explicitCancelAfterNetworkErrorStillAcknowledgesDeletionAsCancellation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = Gate().apply { ready.complete(Unit) }
        val id = java.util.UUID.randomUUID().toString()
        var retained = true
        lateinit var queue: GlobalTransferQueue<String>
        queue = GlobalTransferQueue(scope, gate, execute = { _: String, _ -> throw IOException("socket lost") },
            renew = { request, _ -> request }, onError = { queue.cancel(id) },
            recovery = { TransferRecovery(durable = retained, bytes = 3, total = 6, canResume = retained) },
            settled = { _, stop -> if (stop == TransferStop.CANCEL) retained = false })
        try {
            queue.enqueue("owner", "file", TransferKind.DOWNLOAD, "spool", false, id = id)
            val canceled = withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.CANCELED } }.single()
            assertFalse(retained)
            assertNull(canceled.failure)
            assertFalse(canceled.canResume)
        } finally { scope.cancel() }
    }
}

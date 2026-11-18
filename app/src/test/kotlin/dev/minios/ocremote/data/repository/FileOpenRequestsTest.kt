package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.domain.model.TransferKind
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class FileOpenRequestsTest {
    @Test fun explicitOpenSurvivesScreenOwnerRemovalAndCompletionAndDispatchesOnce() = runBlocking {
        val application = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val screen = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val requests = FileOpenRequests()
        val finish = CompletableDeferred<Unit>()
        val launches = AtomicInteger()
        val queue = GlobalTransferQueue(application, object : TransferForeground {
            override fun start(id: String) = Unit
            override suspend fun awaitReady(id: String) = Unit
            override fun finished(id: String) = Unit
        }, execute = { _: String, _ -> finish.await(); TransferResult("content://local/result", "text/plain") },
            renew = { request, _ -> request }, onError = { throw AssertionError(it) })
        try {
            val id = requireNotNull(queue.enqueue("workspace", "file.txt", TransferKind.DOWNLOAD, "immutable-target", false))
            requests.request(id, FileOpenAction.OPEN)
            screen.cancel()
            finish.complete(Unit)
            withTimeout(5000) { queue.transfers.first { it.single().status == GlobalTransferStatus.COMPLETED } }
            val request = requests.requests.value.single()
            assertTrue(requests.dispatch(request, { queue.transfers.value.single().file.uri }, { true }) { launches.incrementAndGet() })
            assertFalse(requests.dispatch(request, { "same-uri" }, { true }) { launches.incrementAndGet() })
            assertEquals(1, launches.get())
            assertTrue(requests.requests.value.isEmpty())
        } finally { screen.cancel(); application.cancel() }
    }

    @Test fun pauseDuringSuspendedPreparationKeepsRequestForNextResumedOwner() = runBlocking {
        val requests = FileOpenRequests().apply { request("id", FileOpenAction.OPEN) }
        val request = requests.requests.value.single()
        val preparing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var resumed = true
        var launches = 0
        val oldRoot = launch {
            assertFalse(requests.dispatch(request, {
                preparing.complete(Unit); finish.await(); "prepared-uri"
            }, { resumed }) { launches++ })
        }
        preparing.await(); resumed = false; finish.complete(Unit); oldRoot.join()
        assertEquals(listOf(request), requests.requests.value)
        resumed = true
        assertTrue(requests.dispatch(request, { "prepared-uri" }, { resumed }) { launches++ })
        assertEquals(1, launches)
    }

    @Test fun recreationCancelsPreparationWithoutConsumingExplicitIntent() = runBlocking {
        val requests = FileOpenRequests().apply { request("id", FileOpenAction.SHARE) }
        val request = requests.requests.value.single()
        val started = CompletableDeferred<Unit>()
        val oldRoot = launch {
            requests.dispatch<String>(request, { started.complete(Unit); awaitCancellation() }, { true }) { fail("Canceled owner launched") }
        }
        started.await(); oldRoot.cancelAndJoin()
        assertEquals(listOf(request), requests.requests.value)
        assertTrue(requests.dispatch(request, { "uri" }, { true }) { })
    }

    @Test fun ordinaryDownloadAndNewProcessNeverInheritOldOpenIntent() {
        val oldProcess = FileOpenRequests()
        assertTrue(oldProcess.requests.value.isEmpty()) // Download alone does not request Open.
        oldProcess.request("completed-download", FileOpenAction.OPEN)
        val newProcess = FileOpenRequests()
        assertTrue(newProcess.requests.value.isEmpty())
    }
}

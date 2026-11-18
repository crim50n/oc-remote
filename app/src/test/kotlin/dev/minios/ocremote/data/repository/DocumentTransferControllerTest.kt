package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.TransferKind
import dev.minios.ocremote.domain.model.TransferPhase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DocumentTransferControllerTest {
    @Test fun progressIsVisibleBeforeCompletionAndResultKeepsTheDocument() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sink = ByteArrayOutputStream()
        val controller = DocumentTransferController(scope) { sink }
        val finish = CompletableDeferred<Unit>()
        try {
            controller.start("image.png", TransferKind.SAVE, "document", "image/png") { out, progress ->
                out.write(byteArrayOf(1, 2)); progress(2, 4)
                finish.await()
                out.write(byteArrayOf(3, 4)); progress(4, 4)
            }
            val running = withTimeout(5000) { controller.state.first { it?.phase == TransferPhase.RUNNING } }!!
            assertEquals(50, running.percent)
            assertNull(running.uri)
            finish.complete(Unit)
            val done = withTimeout(5000) { controller.state.first { it?.phase == TransferPhase.COMPLETED } }!!
            assertEquals("document", done.uri)
            assertEquals("image/png", done.mime)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), sink.toByteArray())
            controller.dismiss()
            assertNull(controller.state.value)
        } finally { scope.cancel() }
    }

    @Test fun failureClearsPartialDataAndRetryWritesAgain() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sink = AtomicReference(ByteArrayOutputStream())
        val attempts = AtomicInteger()
        val failures = java.util.concurrent.CopyOnWriteArrayList<Exception>()
        val controller = DocumentTransferController(scope, reportError = { _, error -> failures.add(error) }) {
            ByteArrayOutputStream().also(sink::set)
        }
        try {
            controller.start("session.json", TransferKind.EXPORT, "document", "application/json") { out, progress ->
                out.write(1); progress(1, null)
                if (attempts.incrementAndGet() == 1) throw IOException("test failure")
                out.write(2); progress(2, null)
            }
            withTimeout(5000) { controller.state.first { it?.phase == TransferPhase.FAILED } }
            assertEquals(0, sink.get().size())
            controller.retry()
            val done = withTimeout(5000) { controller.state.first { it?.phase == TransferPhase.COMPLETED } }!!
            assertEquals(2, attempts.get())
            assertEquals(1, failures.size)
            assertNull(done.percent)
            assertArrayEquals(byteArrayOf(1, 2), sink.get().toByteArray())
        } finally { scope.cancel() }
    }

    @Test fun cancellationClearsPartialDataAndDoesNotReportSuccess() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sink = AtomicReference(ByteArrayOutputStream())
        val controller = DocumentTransferController(scope) { ByteArrayOutputStream().also(sink::set) }
        try {
            controller.start("session.json", TransferKind.EXPORT, "document", "application/json") { out, progress ->
                out.write(1); progress(1, null)
                awaitCancellation()
            }
            withTimeout(5000) { controller.state.first { it?.phase == TransferPhase.RUNNING } }
            controller.cancel()
            withTimeout(5000) { controller.state.first { it == null } }
            assertEquals(0, sink.get().size())
        } finally { scope.cancel() }
    }
}

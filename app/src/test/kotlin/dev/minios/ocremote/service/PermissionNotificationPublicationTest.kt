package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.ServerConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PermissionNotificationPublicationTest {
    private class Store(private var record: PermissionNotificationRecord?) : PermissionActionStore {
        @Synchronized override fun get(token: String) = record?.takeIf { it.token == token }
        @Synchronized override fun remove(token: String) { if (record?.token == token) record = null }
    }

    @Test fun failedAnswerAfterChatActivationKeepsTheRequestWithoutResurrectingItsNotification() = runBlocking {
        withTimeout(5_000) {
            val record = permissionRecord()
            val store = Store(record)
            val visibility = SessionNotificationVisibility()
            val publication = PermissionNotificationPublication(store, visibility::postUnlessActive)
            var visible = false
            assertTrue(publication.postIfRetained(record) { visible = true })
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val action = PermissionNotificationAction(store, { ServerConnection("https://permission.example", "Bearer fixture") },
                { true }, { true }, { _, _ ->
                    entered.complete(Unit)
                    release.await()
                    throw IOException("Fixture failure after opening chat")
                }, { fail("Unacknowledged request was removed") })
            val reply = async(start = CoroutineStart.UNDISPATCHED) { action.answer(record.token, PermissionNotificationDecision.ONCE) }
            entered.await()
            visibility.activate(record.serverId, record.sessionId) { visible = false }
            release.complete(Unit)
            assertEquals(PermissionActionResult.RETRY, reply.await())
            val retained = requireNotNull(store.get(record.token))
            assertFalse(publication.postIfRetained(retained) { visible = true })
            assertFalse(visible)
            assertNotNull(store.get(record.token))
        }
    }

    @Test fun retirementBetweenFailureLookupAndPublishCannotRestoreTheStaleNotification() {
        val record = permissionRecord()
        val store = Store(record)
        val visibility = SessionNotificationVisibility()
        val publication = PermissionNotificationPublication(store, visibility::postUnlessActive)
        var visible = true
        val failureSnapshot = requireNotNull(store.get(record.token))
        publication.retire(record) { visible = false }
        assertFalse(publication.postIfRetained(failureSnapshot) { visible = true })
        assertFalse(visible)
        assertNull(store.get(record.token))
    }

    @Test fun retirementDuringPublishWaitsThenCancelsThePublishedNotification() {
        val record = permissionRecord()
        val store = Store(record)
        val visibility = SessionNotificationVisibility()
        val publication = PermissionNotificationPublication(store, visibility::postUnlessActive)
        val publishing = CountDownLatch(1)
        val releasePublish = CountDownLatch(1)
        val retiring = CountDownLatch(1)
        val visible = AtomicBoolean(false)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val post = threads.submit<Boolean> {
                publication.postIfRetained(record) {
                    publishing.countDown()
                    check(releasePublish.await(5, TimeUnit.SECONDS))
                    visible.set(true)
                }
            }
            assertTrue(publishing.await(5, TimeUnit.SECONDS))
            val retire = threads.submit {
                retiring.countDown()
                publication.retire(record) { visible.set(false) }
            }
            assertTrue(retiring.await(5, TimeUnit.SECONDS))
            assertFalse("Retirement must share publication's ledger monitor", retire.isDone)
            releasePublish.countDown()
            assertTrue(post.get(5, TimeUnit.SECONDS))
            retire.get(5, TimeUnit.SECONDS)
            assertFalse(visible.get())
            assertNull(store.get(record.token))
        } finally {
            releasePublish.countDown()
            threads.shutdownNow()
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun activationDuringPublishCancelsAfterwardWithoutTakingTheLedgerInReverseOrder() {
        val record = permissionRecord()
        val store = Store(record)
        val visibility = SessionNotificationVisibility()
        val publication = PermissionNotificationPublication(store, visibility::postUnlessActive)
        val publishing = CountDownLatch(1)
        val releasePublish = CountDownLatch(1)
        val activating = CountDownLatch(1)
        val visible = AtomicBoolean(false)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val post = threads.submit<Boolean> {
                publication.postIfRetained(record) {
                    publishing.countDown()
                    check(releasePublish.await(5, TimeUnit.SECONDS))
                    visible.set(true)
                }
            }
            assertTrue(publishing.await(5, TimeUnit.SECONDS))
            val activate = threads.submit {
                activating.countDown()
                visibility.activate(record.serverId, record.sessionId) { visible.set(false) }
            }
            assertTrue(activating.await(5, TimeUnit.SECONDS))
            assertFalse(activate.isDone)
            releasePublish.countDown()
            assertTrue(post.get(5, TimeUnit.SECONDS))
            activate.get(5, TimeUnit.SECONDS)
            assertFalse(visible.get())
            assertFalse(publication.postIfRetained(record) { visible.set(true) })
            assertNotNull(store.get(record.token))
        } finally {
            releasePublish.countDown()
            threads.shutdownNow()
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}

package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.SessionDeepLink
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class NavigationIngressTest {
    private val link = SessionDeepLink("target", "session", "original-delivery")
    private val sibling = ServerConfig("sibling", "https://same.test", password = "sibling-password")
    private val target = sibling.copy(id = link.serverId, password = null)

    @Test
    fun registryFailureRetainsExactDeliveryAndRetryCanOnlyBeConsumedOnce() = runTest {
        val deliveries = SessionNotificationDelivery()
        deliveries.submit(link)
        val initial = requireNotNull(deliveries.pending.value)
        assertEquals(SessionNotificationResolution.ReadUnavailable, resolveSessionNotification(initial.link) {
            throw IOException("fixture")
        })
        assertEquals(initial, deliveries.pending.value)
        assertTrue(deliveries.retry(initial))
        assertFalse(deliveries.retry(initial))
        val retry = requireNotNull(deliveries.pending.value)
        assertEquals(link, retry.link)
        assertEquals(SessionNotificationResolution.Found(NotificationSessionTarget(target.id, link.sessionId)),
            resolveSessionNotification(retry.link) { listOf(sibling, target) })
        assertFalse(deliveries.consume(initial))
        assertTrue(deliveries.consume(retry))
        assertFalse(deliveries.consume(retry))
        assertNull(deliveries.pending.value)
    }

    @Test
    fun deletedIdIsMissingEvenWhenAnotherProfileStillSharesItsEndpoint() = runTest {
        assertEquals(SessionNotificationResolution.Missing, resolveSessionNotification(link) { listOf(sibling) })
        assertEquals(SessionNotificationResolution.Missing, resolveSessionNotification(link) {
            listOf(target, target.copy(password = "ambiguous"), sibling)
        })
    }

    @Test
    fun managedNotificationOpensTheTabButLeavesRuntimeConnectExplicitInFull() = runTest {
        val savedLocal = target.copy(url = LocalServerManager.LOCAL_SERVER_URL, name = "Renamed runtime")
        assertEquals(
            SessionNotificationResolution.Found(
                NotificationSessionTarget(link.serverId, link.sessionId),
                requiresExplicitLocalConnect = DistributionPolicy.LOCAL_RUNTIME,
            ),
            resolveSessionNotification(link) { listOf(sibling.copy(name = "Local OpenCode"), savedLocal) },
        )
    }

    @Test
    fun pushTapRequiresBothAnExactSavedRevisionAndTheSelectedEnrollment() = runTest {
        val original = target.copy(localConnectionRevision = "first")
        val replacement = original.copy(localConnectionRevision = "second")
        val pushed = link.copy(profileRevision = "first")
        val selected = { id: String, revision: String -> id == target.id && revision == "first" }
        assertEquals(
            SessionNotificationResolution.Found(NotificationSessionTarget(target.id, link.sessionId, "first")),
            resolveSessionNotification(pushed, selected) { listOf(original) },
        )
        assertEquals(SessionNotificationResolution.Missing,
            resolveSessionNotification(pushed, selected) { listOf(replacement) })
        assertEquals(SessionNotificationResolution.Missing,
            resolveSessionNotification(pushed) { listOf(original) })
    }

    @Test
    fun pushTapRetiredDuringTheAsyncProfileReadDoesNotOpen() = runTest {
        val original = target.copy(localConnectionRevision = "first")
        val pushed = link.copy(profileRevision = "first")
        var selected = true
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val resolution = async {
            resolveSessionNotification(pushed, isPushTarget = { _, _ -> selected }) {
                reading.complete(Unit)
                resume.await()
                listOf(original)
            }
        }
        reading.await()
        selected = false
        resume.complete(Unit)
        assertEquals(SessionNotificationResolution.Missing, resolution.await())
    }

    @Test
    fun newerTapCannotBeClaimedByAnOldHeldReadOrRetryCallback() = runTest {
        val deliveries = SessionNotificationDelivery()
        deliveries.submit(link)
        val held = requireNotNull(deliveries.pending.value)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val oldRead = async {
            resolveSessionNotification(held.link) {
                started.complete(Unit)
                finish.await()
                listOf(sibling, target)
            }
        }
        started.await()
        val latest = link.copy(serverId = sibling.id, deliveryId = "newer-delivery")
        deliveries.submit(latest)
        finish.complete(Unit)
        assertTrue(oldRead.await() is SessionNotificationResolution.Found)
        assertFalse(deliveries.consume(held))
        assertFalse(deliveries.retry(held))
        assertEquals(latest, deliveries.pending.value?.link)
    }
}

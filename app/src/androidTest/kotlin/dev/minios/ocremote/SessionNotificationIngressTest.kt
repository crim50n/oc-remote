package dev.minios.ocremote

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.navigation.NotificationSessionTarget
import dev.minios.ocremote.ui.navigation.SessionNotificationDelivery
import dev.minios.ocremote.ui.navigation.SessionNotificationIngress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class SessionNotificationIngressTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun heldDeliveryRetriesOnceAndDoesNotReopenOnRemount() = verifyRetry(deleteBeforeRetry = false)

    @Test
    fun deletedProfileIsNotOpenedWhenTheReadRecovers() = verifyRetry(deleteBeforeRetry = true)

    private fun verifyRetry(deleteBeforeRetry: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val deliveries = SessionNotificationDelivery()
        val target = ServerConfig("target", "https://same.test")
        val sibling = target.copy(id = "sibling", password = "do not use")
        val link = SessionDeepLink(target.id, "session", "original-delivery")
        val mount = mutableIntStateOf(0)
        val opened = mutableListOf<NotificationSessionTarget>()
        var profiles = listOf(sibling, target)
        var attempts = 0
        var retries = 0
        deliveries.submit(link)

        compose.setContent {
            key(mount.intValue) {
                SessionNotificationIngress(
                    deliveries = deliveries,
                    foreground = true,
                    isForegroundNow = { true },
                    read = {
                        if (++attempts == 1) throw IOException("fixture read")
                        assertEquals(link, deliveries.pending.value?.link)
                        profiles
                    },
                    retrySavedServerRead = { retries++ },
                    onOpen = { target, _ -> opened += target },
                )
            }
        }
        compose.onNodeWithText(context.getString(R.string.saved_servers_read_unavailable)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(link, deliveries.pending.value?.link)
            assertEquals(emptyList<NotificationSessionTarget>(), opened)
            if (deleteBeforeRetry) profiles = listOf(sibling)
        }
        compose.onNodeWithText(context.getString(R.string.retry)).performClick()
        compose.runOnIdle {
            assertNull(deliveries.pending.value)
            mount.intValue++
        }
        compose.runOnIdle {
            assertEquals(1, retries)
            assertEquals(2, attempts)
            assertEquals(
                if (deleteBeforeRetry) emptyList() else listOf(NotificationSessionTarget(target.id, link.sessionId)),
                opened,
            )
        }
    }
}

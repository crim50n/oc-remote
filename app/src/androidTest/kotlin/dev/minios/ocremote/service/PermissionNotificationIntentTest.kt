package dev.minios.ocremote.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.ContextWrapper
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

/** Pure Android identity/persistence checks: no server, permission answer or model execution. */
class PermissionNotificationIntentTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun explicitPackageTargetedImmutablePendingIntentsNeverAliasClonedRequestIds() {
        val tokens = List(3) { UUID.randomUUID().toString() }
        val intents = tokens.flatMap { token -> PermissionNotificationDecision.entries.map { permissionActionIntent(context, token, it) } }
        val pending = mutableListOf<PendingIntent>()
        try {
            intents.forEach { intent ->
                assertEquals(context.packageName, intent.`package`)
                assertNotNull(intent.component)
                assertEquals(setOf("permission_token", "permission_decision"), intent.extras!!.keySet())
                val value = if (intent.component!!.className == PermissionConfirmationActivity::class.java.name) {
                    PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                } else {
                    assertEquals(PermissionActionReceiver::class.java.name, intent.component!!.className)
                    PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                }
                if (Build.VERSION.SDK_INT >= 31) assertTrue(value.isImmutable)
                pending += value
            }
            assertEquals(9, pending.toSet().size)
            intents.forEachIndexed { index, intent ->
                intents.forEachIndexed { otherIndex, other ->
                    assertEquals(index == otherIndex, intent.filterEquals(other))
                }
            }
        } finally { pending.forEach { it.cancel() } }
    }

    @Suppress("DEPRECATION")
    @Test fun receiverAndConfirmationActivityAreNotExported() {
        assertFalse(context.packageManager.getReceiverInfo(ComponentName(context, PermissionActionReceiver::class.java), 0).exported)
        assertFalse(context.packageManager.getActivityInfo(ComponentName(context, PermissionConfirmationActivity::class.java), 0).exported)
    }

    @Test fun aNewStoreInstanceRecoversOnlyThePersistedIdentityAndAcknowledgedRemoval() {
        val directory = File(context.cacheDir, "permission-fixture-${UUID.randomUUID()}").apply { mkdirs() }
        val fixture = object : ContextWrapper(context) { override fun getNoBackupFilesDir() = directory }
        val json = Json { ignoreUnknownKeys = true }
        val token = UUID.randomUUID().toString()
        val record = PermissionNotificationRecord(token, "server-a", "session", "request", "/project", "workspace",
            "V1", "salted-fingerprint", "request-fingerprint", "dead-process", 3, 1_000, listOf("git *"), "https://example.test")
        try {
            PermissionNotificationStore(fixture, json).put(record)
            val restored = PermissionNotificationStore(fixture, json)
            assertEquals(record, restored.get(token))
            val raw = File(directory, "permission-notifications.json").readText()
            assertFalse(raw.contains("Authorization"))
            assertFalse(raw.contains("password"))
            restored.remove(token)
            assertNull(PermissionNotificationStore(fixture, json).get(token))
        } finally { directory.deleteRecursively() }
    }
}

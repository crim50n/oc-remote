package dev.minios.ocremote

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.ResultReceiver
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.service.AndroidServerConnectionCommands
import dev.minios.ocremote.service.OpenCodeConnectionService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerConnectionCommandsTest {
    @Test fun revisionBoundConnectSendsNoCredentialsAndReportsAdmission() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val started = mutableListOf<Intent>()
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun startService(service: Intent): ComponentName? {
                started += service
                return service.component
            }
        }
        val adapter: ServerConnectionCommands = AndroidServerConnectionCommands(context)
        val admission = mutableListOf<Boolean>()
        adapter.connectRevision("exact-profile", "opaque-old-revision") { admission += it }
        adapter.connectRevision("exact-profile", "opaque-current-revision") { admission += it }
        val id = OpenCodeConnectionService.EXTRA_SERVER_ID
        val revision = OpenCodeConnectionService.EXTRA_CONNECTION_REVISION
        val callback = OpenCodeConnectionService.EXTRA_COMMAND_COMPLETED
        assertEquals(listOf("opaque-old-revision", "opaque-current-revision"), started.map { it.getStringExtra(revision) })
        started.forEach {
            assertEquals(setOf(id, revision, callback), it.extras?.keySet())
            assertEquals("exact-profile", it.getStringExtra(id))
        }
        @Suppress("DEPRECATION")
        fun finish(index: Int, code: Int) = requireNotNull(started[index].getParcelableExtra<ResultReceiver>(callback)).send(code, null)

        finish(0, 0)
        finish(1, OpenCodeConnectionService.RESULT_CONNECTION_ADMITTED)
        instrumentation.waitForIdleSync()
        assertEquals(listOf(false, true), admission)
    }

    @Test fun adapterSendsExactIdAndCompletesOnlyTheAcknowledgedCommand() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val starts = mutableListOf<Intent>()
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun startService(service: Intent): ComponentName? {
                starts += service
                return service.component
            }
        }
        val adapter: ServerConnectionCommands = AndroidServerConnectionCommands(context)
        val completed = mutableListOf<String>()
        adapter.connect("profile/a +é") { completed += "first" }
        adapter.connect("profile-b") { completed += "second" }
        adapter.disconnect("profile/a +é") { completed += "disconnect" }
        adapter.disconnect("profile-b")

        val id = OpenCodeConnectionService.EXTRA_SERVER_ID
        val callback = OpenCodeConnectionService.EXTRA_COMMAND_COMPLETED
        assertEquals(listOf("profile/a +é", "profile-b", "profile/a +é", "profile-b"),
            starts.map { it.getStringExtra(id) })
        assertEquals(listOf(OpenCodeConnectionService.ACTION_CONNECT, OpenCodeConnectionService.ACTION_CONNECT,
            OpenCodeConnectionService.ACTION_DISCONNECT, OpenCodeConnectionService.ACTION_DISCONNECT),
            starts.map(Intent::getAction))
        starts.forEachIndexed { index, intent ->
            assertEquals(ComponentName(context, OpenCodeConnectionService::class.java), intent.component)
            assertEquals(if (index < 3) setOf(id, callback) else setOf(id), intent.extras?.keySet())
        }
        assertTrue(completed.isEmpty())
        @Suppress("DEPRECATION")
        fun finish(index: Int) = requireNotNull(starts[index].getParcelableExtra<ResultReceiver>(callback)).send(0, null)

        finish(1)
        finish(2)
        instrumentation.waitForIdleSync()
        assertEquals(listOf("second", "disconnect"), completed)
        finish(0)
        instrumentation.waitForIdleSync()
        assertEquals(listOf("second", "disconnect", "first"), completed)
    }

    @Test fun restrictedBackgroundStartMarksForegroundAcknowledgement() {
        val starts = mutableListOf<Intent>()
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(base) {
            override fun startService(service: Intent): ComponentName? = throw IllegalStateException()

            override fun startForegroundService(service: Intent): ComponentName? {
                starts += service
                return service.component
            }
        }

        AndroidServerConnectionCommands(context).connect("fallback", null)
        val start = starts.single()
        assertEquals(OpenCodeConnectionService.ACTION_CONNECT, start.action)
        assertEquals("fallback", start.getStringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID))
        assertTrue(start.getBooleanExtra(OpenCodeConnectionService.EXTRA_FOREGROUND_START, false))
    }
}

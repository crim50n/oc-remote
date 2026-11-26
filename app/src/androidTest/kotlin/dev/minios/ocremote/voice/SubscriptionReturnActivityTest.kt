package dev.minios.ocremote.voice

import android.app.Instrumentation
import android.content.ClipData
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.SubscriptionReturnActivity
import dev.minios.ocremote.data.voice.PhoneSubscriptionPage
import dev.minios.ocremote.testing.BrowserReturnCallerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SubscriptionReturnActivityTest {
    @Test fun legacyBrowserReturnResumesTheOriginalAppTaskWithoutForwardingCallbackData() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val html = PhoneSubscriptionPage(appPackage = context.packageName).html(PhoneSubscriptionPage.Result.SUCCESS)
        val returnLink = html.substringAfter("href=\"", "").substringBefore('"')
        assertEquals("intent://auth-return#Intent;scheme=${context.packageName};package=${context.packageName};end", returnLink)
        val browserReturn = Intent.parseUri(returnLink, Intent.URI_INTENT_SCHEME)
            .addCategory(Intent.CATEGORY_BROWSABLE)
        assertEquals("${context.packageName}://auth-return", browserReturn.dataString)
        assertEquals(SubscriptionReturnActivity::class.java.name,
            browserReturn.resolveActivity(context.packageManager)?.className)

        // An old or untrusted page can attach parameters; these are not an OAuth grant.
        browserReturn.data = browserReturn.data!!.buildUpon().appendQueryParameter("code", "fixture-code").build()
        browserReturn.putExtra("state", "fixture-state")
        browserReturn.clipData = ClipData.newPlainText("legacy", "fixture-payload")
        val outgoing = LinkedBlockingQueue<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className == MainActivity::class.java.name) outgoing.add(Intent(intent))
                return null
            }
        }
        val callbacks = ActivityLifecycleMonitorRegistry.getInstance()
        val callbackTasks = LinkedBlockingQueue<Int>()
        val resumed = LinkedBlockingQueue<Pair<MainActivity, Int>>()
        val lifecycle = ActivityLifecycleCallback { activity, stage ->
            when {
                activity is SubscriptionReturnActivity && stage == Stage.PRE_ON_CREATE ->
                    callbackTasks.add(activity.taskId)
                activity is MainActivity && stage == Stage.RESUMED ->
                    resumed.add(activity to activity.taskId)
                else -> Unit
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            lateinit var original: MainActivity
            var originalTask = -1
            app.onActivity {
                original = it
                originalTask = it.taskId
            }
            ActivityScenario.launch(BrowserReturnCallerActivity::class.java).use { browser ->
                instrumentation.addMonitor(monitor)
                instrumentation.runOnMainSync { callbacks.addLifecycleCallback(lifecycle) }
                try {
                    var callerTask = -1
                    browser.onActivity {
                        callerTask = it.taskId
                        assertNotEquals("The browser fixture must have a distinct task", originalTask, callerTask)
                        // Deliberately no NEW_TASK on the incoming link: the real callback
                        // first enters the browser's task, just as an ordinary Activity launch.
                        it.startActivity(browserReturn)
                    }
                    assertEquals("The callback first opens in the caller's task",
                        callerTask, callbackTasks.poll(5, TimeUnit.SECONDS))
                    val (returned, returnTask) = checkNotNull(resumed.poll(5, TimeUnit.SECONDS)) {
                        "The legacy return did not resume MainActivity"
                    }
                    assertEquals("The return must foreground the app task, not the caller's", originalTask, returnTask)
                    assertSame(original, returned)

                    val forwarded = outgoing.poll(5, TimeUnit.SECONDS)
                    assertNotNull("The legacy return must start MainActivity", forwarded)
                    requireNotNull(forwarded)
                    assertNull(forwarded.action)
                    assertNull(forwarded.data)
                    assertNull(forwarded.extras)
                    assertNull(forwarded.clipData)
                    assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP, forwarded.flags)
                } finally {
                    instrumentation.runOnMainSync { callbacks.removeLifecycleCallback(lifecycle) }
                    instrumentation.removeMonitor(monitor)
                }
            }
        }
    }
}

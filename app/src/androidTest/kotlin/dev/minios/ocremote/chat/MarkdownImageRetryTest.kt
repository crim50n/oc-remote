package dev.minios.ocremote.chat

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.screens.chat.MarkdownContent
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MarkdownImageRetryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun retryRefetchesAnUndecodableCachedHttpImageAndThenEnablesPreview() {
        val requests = AtomicInteger()
        val path = "/${UUID.randomUUID()}.png"
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
                val served = worker.submit {
                    for (body in listOf("invalid PNG".encodeToByteArray(), pngBytes())) {
                        server.accept().use { socket ->
                            socket.soTimeout = 5_000
                            val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                            check(reader.readLine() == "GET $path HTTP/1.1")
                            while (!reader.readLine().isNullOrEmpty()) Unit
                            requests.incrementAndGet()
                            val headers = "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\n" +
                                "Cache-Control: max-age=3600\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            socket.getOutputStream().apply {
                                write(headers.toByteArray(Charsets.US_ASCII))
                                write(body)
                                flush()
                            }
                        }
                    }
                }

                showMarkdown("Before ![Build result](http://127.0.0.1:${server.localPort}$path) after")
                waitFor(retryAction)
                assertEquals(1, requests.get())
                compose.onNode(retryAction)
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, unavailable))
                    .performTouchInput { click() }
                compose.onNodeWithContentDescription(label(R.string.close)).assertDoesNotExist()
                waitFor(previewAction)
                served.get(5, TimeUnit.SECONDS)
                assertEquals(2, requests.get())
                compose.onNode(previewAction).performClick()
                compose.onNodeWithContentDescription(label(R.string.close)).assertIsDisplayed()
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun missingAppCacheImageCanBeRetriedWhenItArrives() {
        val cache = File(compose.activity.cacheDir, "message-images").apply { mkdirs() }
        val file = File(cache, "${UUID.randomUUID()}.png")
        try {
            showMarkdown("![Generated image](${Uri.fromFile(file)})")
            waitFor(retryAction)
            file.writeBytes(pngBytes())
            compose.onNode(retryAction).performClick()
            waitFor(previewAction)
            compose.onNode(previewAction).performClick()
            compose.onNodeWithContentDescription(label(R.string.close)).assertIsDisplayed()
        } finally {
            file.delete()
        }
    }

    @Test fun existingImageOutsideAppImageCacheIsNotOpenedOrRetried() {
        val file = File.createTempFile("unrelated", ".png", compose.activity.cacheDir)
        try {
            file.writeBytes(pngBytes())
            showMarkdown("![Unrelated file](${Uri.fromFile(file)})")
            val failedImage = hasContentDescription(label(R.string.chat_image)) and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, unavailable)
            waitFor(failedImage)
            compose.onNode(failedImage).assertIsDisplayed().assert(!hasClickAction())
        } finally {
            file.delete()
        }
    }

    @Test fun webOnlyMarkdownDoesNotExposeAFileRetryOrPreview() {
        val cache = File(compose.activity.cacheDir, "message-images").apply { mkdirs() }
        val file = File(cache, "${UUID.randomUUID()}.png")
        val allowFiles = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                MarkdownContent("![A file](${Uri.fromFile(file)})", Color.Black, false, allowServerFileLinks = allowFiles.value)
            }
        }
        waitFor(retryAction)
        compose.runOnIdle { allowFiles.value = false }
        compose.onNodeWithContentDescription(label(R.string.chat_image)).assertDoesNotExist()
    }

    private val unavailable get() = label(R.string.workspace_preview_unavailable)
    private val retryAction: SemanticsMatcher get() {
        val retry = label(R.string.retry)
        return SemanticsMatcher("has a localized retry action") {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == retry
        }
    }
    private val previewAction get() = hasContentDescription(label(R.string.chat_image)) and hasClickAction() and !retryAction

    private fun label(id: Int) = compose.activity.getString(id)

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(5_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun showMarkdown(markdown: String) {
        compose.setContent {
            MaterialTheme { MarkdownContent(markdown, Color.Black, false) }
        }
    }

    private fun pngBytes(): ByteArray {
        val image = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
        return try {
            image.eraseColor(android.graphics.Color.RED)
            ByteArrayOutputStream().apply { check(image.compress(Bitmap.CompressFormat.PNG, 100, this)) }.toByteArray()
        } finally {
            image.recycle()
        }
    }
}

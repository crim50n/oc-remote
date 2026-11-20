package dev.minios.ocremote.voice

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.view.WindowManager
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.minios.ocremote.data.voice.VoiceScreenshotImage
import dev.minios.ocremote.data.voice.VoiceScreenshotPhase
import dev.minios.ocremote.data.voice.VoiceScreenshotRequest
import dev.minios.ocremote.ui.screens.server.VoiceScreenshotCaptureFailure
import dev.minios.ocremote.ui.screens.server.VoiceScreenshotDialog
import dev.minios.ocremote.ui.screens.server.captureVoiceAppWindow
import dev.minios.ocremote.ui.screens.server.maskVoiceScreenshot
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

class VoiceScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun image(): VoiceScreenshotImage {
        val bitmap = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        val bytes = ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }
        bitmap.recycle()
        return VoiceScreenshotImage(bytes, 10, 10)
    }

    @Test fun consentAndExactPreviewNeedSeparateUserActions() {
        val image = image()
        val state = mutableStateOf(VoiceScreenshotRequest("id", "server", "session", "Selected session", "Please inspect this status"))
        var captures = 0
        var attachments = 0
        var cancellations = 0
        compose.setContent {
            OpenCodeTheme {
                VoiceScreenshotDialog(state.value,
                    onCapture = { captures++; state.value = state.value.copy(phase = VoiceScreenshotPhase.PREVIEW, image = image) },
                    onAttach = { attachments++ },
                    onCancel = { cancellations++ })
            }
        }
        compose.onNodeWithTag("voiceScreenshotConsent").assertIsDisplayed()
        assertEquals(0, captures)
        assertEquals(0, attachments)
        compose.onNodeWithTag("voiceScreenshotCapture").performClick()
        compose.onNodeWithTag("voiceScreenshotPreview").assertIsDisplayed()
        compose.onNodeWithTag("voiceScreenshotImage").assertIsDisplayed()
        assertEquals(1, captures)
        assertEquals(0, attachments)
        compose.onNodeWithTag("voiceScreenshotAttach").performClick()
        compose.runOnIdle { assertEquals(1, attachments); assertEquals(0, cancellations) }
        image.close()
    }

    @Test fun cancellingPreviewNeverInvokesAttachment() {
        val image = image()
        var attachments = 0
        var cancellations = 0
        val request = VoiceScreenshotRequest("id", "server", "session", "Selected session",
            "Please inspect this status", VoiceScreenshotPhase.PREVIEW, image)
        compose.setContent {
            OpenCodeTheme {
                VoiceScreenshotDialog(request, {}, { attachments++ }, { cancellations++ })
            }
        }
        compose.onNodeWithTag("voiceScreenshotCancel").performClick()
        compose.runOnIdle { assertEquals(0, attachments); assertEquals(1, cancellations) }
        image.close()
    }

    @Test fun redactionMapsWindowCoordinatesIntoScaledImageAndKeepsOtherPixels() {
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            maskVoiceScreenshot(bitmap, Rect(50, 100, 450, 300),
                listOf(Rect(150, 150, 250, 250), Rect(0, 0, 20, 20)))
            assertEquals(Color.BLACK, bitmap.getPixel(50, 25))
            assertEquals(Color.BLACK, bitmap.getPixel(99, 74))
            assertEquals(Color.WHITE, bitmap.getPixel(49, 24))
            assertEquals(Color.WHITE, bitmap.getPixel(100, 75))
        } finally { bitmap.recycle() }
    }

    @Test fun ownWindowCaptureMasksNativeEditableTextAndRefusesSecureWindow() {
        lateinit var field: EditText
        compose.setContent {
            OpenCodeTheme {
                AndroidView(factory = { context ->
                    EditText(context).apply { setText("PRIVATE_INPUT_MUST_BE_MASKED"); field = this }
                }, modifier = Modifier.fillMaxWidth().height(80.dp))
            }
        }
        compose.waitForIdle()
        val captured = runBlocking { captureVoiceAppWindow(compose.activity) { true } }
        try {
            val bitmap = BitmapFactory.decodeByteArray(captured.png, 0, captured.png.size)
            try {
                val sample = IntArray(2)
                compose.runOnUiThread {
                    val source = compose.activity.findViewById<android.view.View>(android.R.id.content)
                    val origin = IntArray(2).also(source::getLocationInWindow)
                    val editor = IntArray(2).also(field::getLocationInWindow)
                    sample[0] = ((editor[0] - origin[0] + field.width / 2) * bitmap.width.toFloat() / source.width).toInt()
                    sample[1] = ((editor[1] - origin[1] + field.height / 2) * bitmap.height.toFloat() / source.height).toInt()
                }
                assertEquals(Color.BLACK, bitmap.getPixel(sample[0], sample[1]))
            } finally { bitmap.recycle() }
        } finally { captured.close() }
        compose.runOnUiThread { compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        try {
            runBlocking { captureVoiceAppWindow(compose.activity) { true } }
            fail("Secure app window must not be captured")
        } catch (expected: VoiceScreenshotCaptureFailure) {
            assertEquals("screen_not_supported", expected.reason)
        } finally {
            compose.runOnUiThread { compose.activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
    }
}

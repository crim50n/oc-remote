package dev.minios.ocremote.ui.screens.chat

import android.content.Intent
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCameraOutputTest {
    @Test
    fun cameraReceivesWritablePrivateOutputThatCanBeReleased() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val uri = createChatCameraOutput(context)
        val resolver = context.contentResolver
        try {
            val intent = ChatTakePicture().createIntent(context, uri)
            assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intent.action)
            assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
            assertTrue(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
            assertEquals("image/jpeg", resolver.getType(uri))
            val sample = byteArrayOf(1, 2, 3)
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(sample) }
            assertTrue(checkNotNull(resolver.openInputStream(uri)).use { it.readBytes().contentEquals(sample) })
        } finally {
            releaseChatCameraOutput(context, uri)
        }
        assertFalse(runCatching { resolver.openInputStream(uri)?.use { true } == true }.getOrDefault(false))
    }
}

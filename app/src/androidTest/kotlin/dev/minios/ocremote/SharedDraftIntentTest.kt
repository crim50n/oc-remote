package dev.minios.ocremote

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedDraftIntentTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun textShareKeepsUrlButNotItsChooserThumbnail() {
        val thumbnail = Uri.parse("content://share-fixture/thumbnail")
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, " https://example.com/share \n")
        intent.clipData = ClipData.newRawUri("Preview", thumbnail)

        val share = requireNotNull(intent.sharedDraft(context, "share"))
        assertEquals("share", share.deliveryId)
        assertEquals("https://example.com/share", share.text)
        assertTrue(share.uris.isEmpty())

        // A text file shared without inline text still uses the URI import path.
        intent.removeExtra(Intent.EXTRA_TEXT)
        val file = requireNotNull(intent.sharedDraft(context, "file"))
        assertEquals(listOf(thumbnail), file.uris)
        assertNull(file.text)
    }

    @Test
    fun photosCanComeFromClipDataAlongsideACaption() {
        val first = Uri.parse("content://share-fixture/photo1")
        val second = Uri.parse("content://share-fixture/photo2")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
            .putExtra(Intent.EXTRA_TEXT, "Both photos")
        intent.clipData = ClipData.newRawUri("Photos", first).apply {
            addItem(ClipData.Item(second))
            addItem(ClipData.Item(first))
        }

        val clipped = requireNotNull(intent.sharedDraft(context, "photos"))
        assertEquals(listOf(first, second), clipped.uris)
        assertEquals("Both photos", clipped.text)

        // Real explicit streams take priority over any additional ClipData preview.
        intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(second, second))
        val explicit = requireNotNull(intent.sharedDraft(context, "explicit"))
        assertEquals(listOf(second), explicit.uris)
        assertEquals("Both photos", explicit.text)
    }

    @Test
    fun textPrefersExplicitPartsThenStandaloneClipItemsThenSubject() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain")
            .putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, arrayListOf(" First ", "Second", "First"))
            .putExtra(Intent.EXTRA_SUBJECT, "Subject")
        intent.clipData = ClipData.newPlainText("Share", "Clip text")
        fun text() = requireNotNull(intent.sharedDraft(context, "text")).text

        assertEquals("First\n\nSecond", text())
        intent.removeExtra(Intent.EXTRA_TEXT)
        assertEquals("Clip text", text())
        intent.clipData = null
        assertEquals("Subject", text())
    }

    @Test
    fun ignoresOwnAndNonContentUrisWithoutDroppingAValidCaption() {
        val foreign = Uri.parse("content://share-fixture/attachment")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putParcelableArrayListExtra(
                Intent.EXTRA_STREAM,
                arrayListOf(
                    Uri.parse("file:///data/local/private.txt"),
                    Uri.parse("https://example.com/image.jpg"),
                    Uri.parse("content:///missing-authority"),
                    Uri.parse("content://0@${context.packageName}.fileprovider/workspace/private.txt"),
                    Uri.parse("content://${context.packageName}.chatcamera/capture.png"),
                    foreign,
                ),
            )
            .putExtra(Intent.EXTRA_TEXT, "Valid caption")
        val share = requireNotNull(intent.sharedDraft(context, "screen"))
        assertEquals(listOf(foreign), share.uris)
        assertEquals("Valid caption", share.text)
    }

    @Test
    fun limitsPendingShareSizeWithoutSplittingEmoji() {
        val text = "a".repeat(MAX_SHARED_TEXT_CHARS - 1)
        val streams = (1..MAX_SHARED_STREAMS + 2).mapTo(ArrayList()) {
            Uri.parse("content://share-fixture/image-$it")
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams)
            .putExtra(Intent.EXTRA_TEXT, "$text😀")

        val share = requireNotNull(intent.sharedDraft(context, "bounded"))
        assertEquals(text, share.text)
        assertEquals(streams.take(MAX_SHARED_STREAMS), share.uris)
    }

    @Test
    fun ignoresWrongActionsAndEmptyOrMalformedShares() {
        assertNull(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_TEXT, "Not a share").sharedDraft(context, "view"))
        assertNull(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, " \n ")
            .sharedDraft(context, "blank"))
        assertNull(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, 42)
            .sharedDraft(context, "invalid"))
    }
}

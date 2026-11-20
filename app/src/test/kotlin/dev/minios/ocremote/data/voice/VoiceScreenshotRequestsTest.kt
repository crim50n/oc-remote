package dev.minios.ocremote.data.voice

import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceScreenshotRequestsTest {
    private class Harness {
        var current = true
        var location = VoiceAppLocation(VoiceAppPage.CHAT,
            VoiceViewedSession("server", "ses_viewed", "/project", "Viewed session"), revision = 1)
        val requests = VoiceScreenshotRequests(location = { location }, timeoutMs = 1000)
        init {
            requests.attachUi("activity", true)
            requests.developerEnabled("activity", true)
        }
        suspend fun request() = requests.request("server", "ses_feedback", "Feedback session",
            "The displayed status is wrong") { current }
        fun id() = requireNotNull(requests.pending.value).id
        fun image() = VoiceScreenshotImage(Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aLCsAAAAASUVORK5CYII="), 1, 1)
        fun preview(image: VoiceScreenshotImage = image()): VoiceScreenshotImage {
            requests.approveCapture(id())
            requests.present(id(), image)
            return image
        }
    }

    @Test fun developerOptInAndForegroundUiAreBothRequired() = runTest {
        val h = Harness()
        h.requests.developerEnabled("activity", false)
        assertFalse(h.requests.available.value)
        assertEquals("developer_mode_required", (h.request() as VoiceScreenshotResult.Failed).reason)
        h.requests.developerEnabled("activity", true)
        h.requests.foreground("activity", false)
        assertEquals("not_foreground", (h.request() as VoiceScreenshotResult.Failed).reason)
        assertNull(h.requests.pending.value)
    }

    @Test fun credentialsSettingsAndOtherNonChatScreensAreNeverOfferedForCapture() = runTest {
        val h = Harness()
        for (page in listOf(VoiceAppPage.HOME, VoiceAppPage.VOICE, VoiceAppPage.OTHER)) {
            h.location = VoiceAppLocation(page, revision = 2)
            assertEquals("screen_not_supported", (h.request() as VoiceScreenshotResult.Failed).reason)
            assertNull(h.requests.pending.value)
        }
    }

    @Test fun onlyTwoExplicitNativeDecisionsCanReturnThePreviewedImage() = runTest {
        val h = Harness()
        val result = async { h.request() }
        runCurrent()
        val request = requireNotNull(h.requests.pending.value)
        assertEquals("server", request.serverId)
        assertEquals("ses_feedback", request.sessionId)
        assertEquals(VoiceScreenshotPhase.CONSENT, request.phase)
        assertFalse(h.requests.captureCurrent(request.id))
        h.requests.approveAttachment(request.id)
        runCurrent()
        assertFalse(result.isCompleted)
        val image = h.preview()
        val expected = image.png.copyOf()
        assertEquals(VoiceScreenshotPhase.PREVIEW, h.requests.pending.value?.phase)
        assertFalse(result.isCompleted)
        h.requests.approveAttachment(request.id)
        val ready = result.await() as VoiceScreenshotResult.Ready
        assertEquals("file", ready.part.type)
        assertEquals("image/png", ready.part.mime)
        assertEquals("oc-remote-screenshot.png", ready.part.filename)
        assertArrayEquals(expected, Base64.getDecoder().decode(ready.part.url!!.substringAfter(',')))
        assertFalse(ready.toString().contains(ready.part.url!!))
        assertTrue(image.png.all { it == 0.toByte() })
        assertNull(h.requests.pending.value)
    }

    @Test fun imageProvidedBeforeCaptureConsentIsDiscardedAndCannotBeAttached() = runTest {
        val h = Harness()
        val result = async { h.request() }
        runCurrent()
        val image = h.image()
        h.requests.present(h.id(), image)
        assertTrue(image.png.all { it == 0.toByte() })
        assertEquals("screen_changed", (result.await() as VoiceScreenshotResult.Failed).reason)
        assertNull(h.requests.pending.value)
    }

    @Test fun onlyOneRequestCanOwnUiAndForeignDecisionIdsHaveNoEffect() = runTest {
        val h = Harness()
        val first = async { h.request() }
        runCurrent()
        val id = h.id()
        assertEquals("capture_busy", (h.request() as VoiceScreenshotResult.Failed).reason)
        h.requests.approveCapture("wrong")
        h.requests.approveAttachment("wrong")
        h.requests.reject("wrong")
        assertEquals(VoiceScreenshotPhase.CONSENT, h.requests.pending.value?.phase)
        assertFalse(first.isCompleted)
        h.requests.reject(id)
        assertEquals("user_declined", (first.await() as VoiceScreenshotResult.Failed).reason)
    }

    @Test fun backgroundingErasesPreviewAndNeverReturnsAnAttachment() = runTest {
        val h = Harness()
        val result = async { h.request() }
        runCurrent()
        val image = h.preview()
        h.requests.foreground("activity", false)
        assertEquals("not_foreground", (result.await() as VoiceScreenshotResult.Failed).reason)
        assertTrue(image.png.all { it == 0.toByte() })
        assertNull(h.requests.pending.value)
    }

    @Test fun navigationChangeOrClosedCallInvalidatesTheExactPreview() = runTest {
        for (navigate in listOf(true, false)) {
            val h = Harness()
            val result = async { h.request() }
            runCurrent()
            val image = h.preview()
            if (navigate) h.location = h.location.copy(revision = h.location.revision + 1)
            else h.current = false
            h.requests.approveAttachment(h.id())
            assertEquals("screen_changed", (result.await() as VoiceScreenshotResult.Failed).reason)
            assertTrue(image.png.all { it == 0.toByte() })
        }
    }

    @Test fun developerOptOutInvalidatesAnExistingPreview() = runTest {
        val h = Harness()
        val result = async { h.request() }
        runCurrent()
        val image = h.preview()
        h.requests.developerEnabled("activity", false)
        assertEquals("developer_mode_required", (result.await() as VoiceScreenshotResult.Failed).reason)
        assertTrue(image.png.all { it == 0.toByte() })
    }

    @Test fun cancellationAndLateCaptureCannotAffectANewerRequest() = runTest {
        val h = Harness()
        val first = async { h.request() }
        runCurrent()
        val old = h.id()
        h.requests.approveCapture(old)
        first.cancel()
        runCurrent()
        assertNull(h.requests.pending.value)
        val second = async { h.request() }
        runCurrent()
        val current = h.id()
        val late = h.image()
        h.requests.present(old, late)
        h.requests.approveAttachment(old)
        assertTrue(late.png.all { it == 0.toByte() })
        assertEquals(current, h.id())
        assertEquals(VoiceScreenshotPhase.CONSENT, h.requests.pending.value?.phase)
        h.requests.reject(current)
        second.await()
    }

    @Test fun timeoutAndActivityReplacementEraseAnyUnsentPreview() = runTest {
        val h = Harness()
        val timed = async { h.request() }
        runCurrent()
        val image = h.preview()
        advanceTimeBy(1001)
        runCurrent()
        assertEquals("confirmation_timeout", (timed.await() as VoiceScreenshotResult.Failed).reason)
        assertTrue(image.png.all { it == 0.toByte() })
        val replaced = async { h.request() }
        runCurrent()
        h.requests.attachUi("replacement", true)
        assertEquals("screen_changed", (replaced.await() as VoiceScreenshotResult.Failed).reason)
        h.requests.detachUi("activity") // A stale Activity cannot detach the replacement.
        assertTrue(h.requests.available.value)
    }

    @Test fun malformedOrOversizedImagesAndInvalidTargetsAreRejected() = runTest {
        assertThrows(IllegalArgumentException::class.java) { VoiceScreenshotImage(ByteArray(8), 1, 1) }
        assertThrows(IllegalArgumentException::class.java) {
            VoiceScreenshotImage(ByteArray(VOICE_SCREENSHOT_MAX_BYTES + 1), 1, 1)
        }
        val h = Harness()
        assertEquals("invalid_arguments", (h.requests.request("server", "", "target", "feedback") { true }
            as VoiceScreenshotResult.Failed).reason)
        assertNull(h.requests.pending.value)
    }
}

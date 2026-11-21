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
        fun capture(image: VoiceScreenshotImage = image()): VoiceScreenshotImage {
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

    @Test fun requestedCaptureReturnsItsExactImageWithoutExtraApproval() = runTest {
        val h = Harness()
        val result = async { h.request() }
        runCurrent()
        val request = requireNotNull(h.requests.pending.value)
        assertEquals("server", request.serverId)
        assertEquals("ses_feedback", request.sessionId)
        assertEquals(VoiceScreenshotPhase.CAPTURING, request.phase)
        assertTrue(h.requests.captureCurrent(request.id))
        val image = h.capture()
        val expected = image.png.copyOf()
        assertEquals(VoiceScreenshotPhase.READY, h.requests.pending.value?.phase)
        assertFalse(h.requests.captureCurrent(request.id))
        val ready = result.await() as VoiceScreenshotResult.Ready
        assertEquals("file", ready.part.type)
        assertEquals("image/png", ready.part.mime)
        assertEquals("oc-remote-screenshot.png", ready.part.filename)
        assertArrayEquals(expected, Base64.getDecoder().decode(ready.part.url!!.substringAfter(',')))
        assertFalse(ready.toString().contains(ready.part.url!!))
        assertTrue(image.png.all { it == 0.toByte() })
        assertNull(h.requests.pending.value)
    }

    @Test fun unsolicitedImageIsDiscardedWithoutCreatingARequest() = runTest {
        val h = Harness()
        val image = h.image()
        h.requests.present("unsolicited", image)
        assertTrue(image.png.all { it == 0.toByte() })
        assertNull(h.requests.pending.value)
    }

    @Test fun duplicateImageCannotReplaceTheFirstCompletedCapture() = runTest {
        val h = Harness()
        val result = async { h.request() }
        runCurrent()
        val first = h.capture()
        val expected = first.png.copyOf()
        val duplicate = h.image()
        h.requests.present(h.id(), duplicate)
        assertTrue(duplicate.png.all { it == 0.toByte() })
        val ready = result.await() as VoiceScreenshotResult.Ready
        assertArrayEquals(expected, Base64.getDecoder().decode(ready.part.url!!.substringAfter(',')))
        assertTrue(first.png.all { it == 0.toByte() })
    }

    @Test fun onlyOneRequestCanOwnCaptureAndForeignResultIdsHaveNoEffect() = runTest {
        val h = Harness()
        val first = async { h.request() }
        runCurrent()
        val id = h.id()
        assertEquals("capture_busy", (h.request() as VoiceScreenshotResult.Failed).reason)
        val foreign = h.image()
        h.requests.present("wrong", foreign)
        assertTrue(foreign.png.all { it == 0.toByte() })
        h.requests.reject("wrong")
        assertEquals(VoiceScreenshotPhase.CAPTURING, h.requests.pending.value?.phase)
        assertFalse(first.isCompleted)
        h.requests.reject(id)
        assertEquals("capture_failed", (first.await() as VoiceScreenshotResult.Failed).reason)
    }

    @Test fun backgroundingErasesCapturedImageAndNeverReturnsAnAttachment() = runTest {
        val h = Harness()
        val result = async { h.request() }
        runCurrent()
        val image = h.capture()
        h.requests.foreground("activity", false)
        assertEquals("not_foreground", (result.await() as VoiceScreenshotResult.Failed).reason)
        assertTrue(image.png.all { it == 0.toByte() })
        assertNull(h.requests.pending.value)
    }

    @Test fun navigationChangeOrClosedCallInvalidatesTheExactCapture() = runTest {
        for (navigate in listOf(true, false)) {
            val h = Harness()
            val result = async { h.request() }
            runCurrent()
            val image = h.capture()
            if (navigate) h.location = h.location.copy(revision = h.location.revision + 1)
            else h.current = false
            assertEquals("screen_changed", (result.await() as VoiceScreenshotResult.Failed).reason)
            assertTrue(image.png.all { it == 0.toByte() })
        }
    }

    @Test fun developerOptOutInvalidatesAnExistingCapture() = runTest {
        val h = Harness()
        val result = async { h.request() }
        runCurrent()
        val image = h.capture()
        h.requests.developerEnabled("activity", false)
        assertEquals("developer_mode_required", (result.await() as VoiceScreenshotResult.Failed).reason)
        assertTrue(image.png.all { it == 0.toByte() })
    }

    @Test fun cancellationAndLateCaptureCannotAffectANewerRequest() = runTest {
        val h = Harness()
        val first = async { h.request() }
        runCurrent()
        val old = h.id()
        first.cancel()
        runCurrent()
        assertNull(h.requests.pending.value)
        val second = async { h.request() }
        runCurrent()
        val current = h.id()
        val late = h.image()
        h.requests.present(old, late)
        assertTrue(late.png.all { it == 0.toByte() })
        assertEquals(current, h.id())
        assertEquals(VoiceScreenshotPhase.CAPTURING, h.requests.pending.value?.phase)
        h.requests.reject(current)
        second.await()
    }

    @Test fun timeoutAndActivityReplacementDropPendingCaptures() = runTest {
        val h = Harness()
        val timed = async { h.request() }
        runCurrent()
        val old = h.id()
        advanceTimeBy(1001)
        runCurrent()
        assertEquals("capture_timeout", (timed.await() as VoiceScreenshotResult.Failed).reason)
        val late = h.image()
        h.requests.present(old, late)
        assertTrue(late.png.all { it == 0.toByte() })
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

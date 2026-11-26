package dev.minios.ocremote.ui.screens.server

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceForegroundInitializationTest {
    @Test fun observerReplayDoesNotRepeatAnAlreadyForegroundInitialization() = runTest {
        var initialized = 0
        val initialization = VoiceForegroundInitialization(this, {}, { initialized++ })
        initialization.open(); runCurrent()
        initialization.start(); runCurrent()
        assertEquals(1, initialized)

        initialization.stop()
        initialization.start(); runCurrent()
        assertEquals(2, initialized)
        initialization.close()
    }

    @Test fun delayedPreferenceHydrationStopStartResumesCatalogWithoutStartingCallOrChangingSelection() = runTest {
        val hydrated = CompletableDeferred<Unit>()
        var calls = 0
        val controller = VoiceController(this, { phoneModels() },
            { _, _, _, _, _, _, _ -> calls++ }, { true }, { 1 }).apply { credentialReady(true) }
        val initialization = VoiceForegroundInitialization(this, { hydrated.await() }, {
            controller.credentialSource(dev.minios.ocremote.data.voice.VoiceCredentialSource.PHONE_OPENAI_KEY,
                "gpt-realtime-mini")
            controller.open()
        })
        initialization.open(); runCurrent()
        initialization.stop(); controller.stop()
        hydrated.complete(Unit); runCurrent()
        assertFalse(controller.state.value.visible)
        initialization.start(); runCurrent()
        assertTrue(controller.state.value.visible)
        assertTrue(controller.state.value.loaded)
        assertEquals("gpt-realtime-mini", controller.state.value.selected)
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertEquals(0, calls)
        initialization.close(); controller.close()
    }

    @Test fun noncancellableLateHydrationCannotInitializeWhileStoppedOrAfterClose() = runTest {
        for (close in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            var initialized = 0
            val initialization = VoiceForegroundInitialization(this,
                { withContext(NonCancellable) { gate.await() } }, { initialized++ })
            initialization.open(); runCurrent()
            if (close) initialization.close() else initialization.stop()
            gate.complete(Unit); runCurrent()
            assertEquals(0, initialized)
            initialization.start(); runCurrent()
            assertEquals(if (close) 0 else 1, initialized)
            initialization.close()
        }
    }
}

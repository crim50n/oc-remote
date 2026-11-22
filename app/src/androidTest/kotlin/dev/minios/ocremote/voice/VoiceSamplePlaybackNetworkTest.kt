package dev.minios.ocremote.voice

import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.minios.ocremote.data.voice.VoiceOptions
import dev.minios.ocremote.ui.screens.server.VoiceSamplePlayer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A public OpenAI WAV, without a Live session, credential, microphone or paid API call. */
@RunWith(AndroidJUnit4::class)
class VoiceSamplePlaybackNetworkTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun officialWavPreparesOnTheRealAndroidMediaPlayer() = runBlocking {
        // Explicit opt-in: ordinary CI/device suites must not require public internet access.
        assumeTrue("Public OpenAI CDN playback requires an opt-in integration run",
            InstrumentationRegistry.getArguments().getString("voiceSampleOnlineTest") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val voice = VoiceOptions.SUPPORTED_VOICES.single { it.id == "gleam" }
        val player = withContext(Dispatchers.Main) { VoiceSamplePlayer(context) }
        val outcome = CompletableDeferred<Boolean>()
        val watcher = launch(Dispatchers.Main.immediate) {
            player.status.collect { state ->
                if (state.error) outcome.complete(false)
                if (state.voiceId == voice.id && !state.loading && !state.error)
                    outcome.complete(true)
            }
        }
        try {
            withContext(Dispatchers.Main) { player.toggle(voice) }
            assertTrue("Official WAV could not be prepared by Android",
                withTimeout(25_000) { outcome.await() })
        } finally {
            withContext(Dispatchers.Main) { player.close() }
            watcher.cancelAndJoin()
        }
    }
}

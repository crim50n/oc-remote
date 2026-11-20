package dev.minios.ocremote.data.voice

import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceCallRuntimeTest {
    private val target = VoiceSessionLaunch("server", "session", "/project", null, 3, 7, "process", 10, "project")

    private class Foreground : VoiceCallForeground {
        val gate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        override fun start(id: String) { events += "start:$id" }
        override suspend fun awaitReady(id: String) { gate.await() }
        override fun finished(id: String) { events += "finish:$id" }
    }

    @Test fun mediaCannotStartUntilMicrophoneForegroundPromotionIsAcknowledged() = runTest {
        val foreground = Foreground()
        val runtime = VoiceCallRuntime(foreground, backgroundScope, { "call" })
        val status = MutableStateFlow(VoiceCallStatus())
        var media = 0
        val result = async {
            runtime.run(target, status, {}, { it }) {
                assertTrue(it())
                media++
                awaitCancellation()
            }
        }
        runCurrent()
        assertEquals(listOf("start:call"), foreground.events)
        assertEquals(0, media)
        assertFalse(runtime.hasForegroundLease)
        foreground.gate.complete(Unit); runCurrent()
        assertEquals(1, media)
        assertTrue(runtime.hasForegroundLease)
        assertEquals(target, runtime.launch("call"))
        runtime.end("call"); runCurrent()
        assertTrue(result.isCancelled)
        assertEquals(listOf("start:call", "finish:call"), foreground.events)
        assertNull(runtime.state.value)
        assertFalse(runtime.hasForegroundLease)
    }

    @Test fun promotionFailureAndTimeoutNeverOpenMediaOrRetry() = runTest {
        val foreground = Foreground()
        // Match the production runtime's SupervisorJob. A plain child async failure also
        // cancels runTest.backgroundScope even when run() correctly delivers it to the caller.
        val owner = SupervisorJob(backgroundScope.coroutineContext[Job])
        val runtimeScope = CoroutineScope(backgroundScope.coroutineContext + owner)
        val runtime = VoiceCallRuntime(foreground, runtimeScope, { "call" })
        var media = 0
        var failed = false
        val result = launch {
            try {
                runtime.run(target, MutableStateFlow(VoiceCallStatus()), {}, { it }) { media++ }
            } catch (error: VoiceCallStartFailure) {
                failed = error.reason == VoiceCallStartFailure.Reason.FOREGROUND_REJECTED
            }
        }
        runCurrent()
        advanceTimeBy(5_001); runCurrent()
        assertTrue(result.isCompleted)
        assertFalse(result.isCancelled)
        assertTrue(owner.isActive)
        assertTrue(failed)
        assertEquals(0, media)
        assertNull(runtime.state.value)
        assertFalse(runtime.hasForegroundLease)
        assertEquals(listOf("start:call", "finish:call"), foreground.events)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(0, media)
        owner.cancel()
    }

    @Test fun staleActionsCannotAffectAnotherCallAndMuteReflectsAcceptedActualState() = runTest {
        val foreground = Foreground().also { it.gate.complete(Unit) }
        val runtime = VoiceCallRuntime(foreground, backgroundScope, { "new-call" })
        val status = MutableStateFlow(VoiceCallStatus(VoiceCallPhase.ACTIVE))
        var endCount = 0
        var muteCount = 0
        val result = async {
            runtime.run(target, status, { endCount++ }, { desired ->
                muteCount++
                status.value = VoiceCallStatus(VoiceCallPhase.ACTIVE, desired)
                desired
            }) { awaitCancellation() }
        }
        runCurrent()
        assertFalse(runtime.end("old-call"))
        assertFalse(runtime.toggleMute("old-call"))
        assertNull(runtime.launch("old-call"))
        assertTrue(runtime.toggleMute("new-call", expectedMuted = false))
        assertTrue(runtime.state.value!!.status.muted)
        // A second delivery of the old unmuted notification is not an accidental unmute.
        assertFalse(runtime.toggleMute("new-call", expectedMuted = false))
        assertEquals(1, muteCount)
        runCurrent()
        assertTrue(runtime.toggleMute("new-call", expectedMuted = true))
        assertFalse(runtime.state.value!!.status.muted)
        runtime.end("new-call"); runCurrent()
        assertEquals(1, endCount)
        assertTrue(result.isCancelled)
    }

    @Test fun cleanupRetainsSingleCallSlotAndForegroundUntilResourcesAreActuallyReleased() = runTest {
        val foreground = Foreground().also { it.gate.complete(Unit) }
        val runtime = VoiceCallRuntime(foreground, backgroundScope, { "call" })
        val release = CompletableDeferred<Unit>()
        var closed = false
        val result = async {
            runtime.run(target, MutableStateFlow(VoiceCallStatus()), {}, { it }) {
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { release.await(); closed = true } }
            }
        }
        runCurrent()
        runtime.end("call"); runCurrent()
        assertFalse(closed)
        assertTrue(runtime.hasForegroundLease)
        assertNotNull(runtime.state.value)
        assertEquals(VoiceCallPhase.STOPPING, runtime.state.value!!.status.phase)
        assertEquals(listOf("start:call"), foreground.events)
        var rejected = false
        try {
            runtime.run(target.copy(sessionId = "other"), MutableStateFlow(VoiceCallStatus()), {}, { it }) {}
        } catch (error: VoiceCallStartFailure) {
            rejected = error.reason == VoiceCallStartFailure.Reason.ALREADY_ACTIVE
        }
        assertTrue(rejected)
        release.complete(Unit); runCurrent()
        assertTrue(closed)
        assertTrue(result.isCancelled)
        assertNull(runtime.state.value)
        assertFalse(runtime.hasForegroundLease)
        assertEquals(listOf("start:call", "finish:call"), foreground.events)
    }

    @Test fun callerLossCancelsMediaButOrdinaryUiDetachmentHasNoRuntimeCommand() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val foreground = Foreground().also { it.gate.complete(Unit) }
        val runtime = VoiceCallRuntime(foreground, backgroundScope, { "call" })
        var released = false
        val result = owner.launch {
            runtime.run(target, MutableStateFlow(VoiceCallStatus()), {}, { it }) {
                try { awaitCancellation() } finally { released = true }
            }
        }
        runCurrent()
        // Disposing an unrelated UI collector cannot own or cancel this coroutine.
        val ui = launch { runtime.state.collect {} }
        runCurrent(); ui.cancel(); runCurrent()
        assertTrue(runtime.isCurrent("call"))
        assertFalse(released)
        owner.cancel(); runCurrent()
        assertTrue(result.isCancelled)
        assertTrue(released)
        assertNull(runtime.state.value)
        assertFalse(runtime.hasForegroundLease)
    }

    @Test fun serviceLossProducesSafeTerminalFailureInsteadOfSilentlyRestarting() = runTest {
        val foreground = Foreground().also { it.gate.complete(Unit) }
        val runtime = VoiceCallRuntime(foreground, backgroundScope, { "call" })
        var failure: VoiceCallStartFailure.Reason? = null
        var endedExplicitly = false
        var released = false
        val result = launch {
            try {
                runtime.run(target, MutableStateFlow(VoiceCallStatus()), { endedExplicitly = true }, { it }) {
                    try { awaitCancellation() } finally { released = true }
                }
            } catch (error: VoiceCallStartFailure) { failure = error.reason }
        }
        runCurrent()
        runtime.serviceStopped("call"); runCurrent()
        assertTrue(result.isCompleted)
        assertTrue(released)
        assertFalse(endedExplicitly)
        assertEquals(VoiceCallStartFailure.Reason.SERVICE_STOPPED, failure)
        assertNull(runtime.state.value)
        assertFalse(runtime.hasForegroundLease)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf("start:call", "finish:call"), foreground.events)
    }

    @Test fun globalCallOwnsForegroundLeaseWithoutSessionAndStaleNotificationsCannotControlItsSuccessor() = runTest {
        val foreground = Foreground()
        var generation = 0
        val runtime = VoiceCallRuntime(foreground, backgroundScope, { "global-" + (++generation) })
        val status = MutableStateFlow(VoiceCallStatus())
        var media = 0
        val first = async {
            runtime.run(null, status, {}, { it }, ownerCallId = "controller-first") {
                media++
                awaitCancellation()
            }
        }
        runCurrent()
        assertTrue(runtime.isCurrent("global-1"))
        assertFalse(runtime.isAdmitted("global-1"))
        assertNull(runtime.state.value?.launch)
        assertEquals("controller-first", runtime.state.value?.ownerCallId)
        assertEquals(0, media)
        foreground.gate.complete(Unit); runCurrent()
        assertEquals(1, media)
        assertTrue(runtime.isAdmitted("global-1"))
        assertTrue(runtime.end("global-1")); runCurrent()
        assertTrue(first.isCancelled)

        var ended = 0
        val second = async {
            runtime.run(null, status, { ended++ }, { it }, ownerCallId = "controller-second") {
                media++
                awaitCancellation()
            }
        }
        runCurrent()
        assertTrue(runtime.isAdmitted("global-2"))
        assertEquals("controller-second", runtime.state.value?.ownerCallId)
        assertFalse(runtime.end("global-1"))
        assertFalse(runtime.toggleMute("global-1"))
        assertTrue(runtime.isCurrent("global-2"))
        assertEquals(0, ended)
        assertEquals(2, media)
        assertTrue(runtime.end("global-2")); runCurrent()
        assertTrue(second.isCancelled)
        assertEquals(1, ended)
        assertNull(runtime.state.value)
    }
}

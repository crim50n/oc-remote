package dev.minios.ocremote.ui.screens.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class ComposerDictationTest {
    private class Backend : DictationBackend {
        lateinit var listener: DictationBackend.Listener
        var stopped = 0
        var closed = 0
        var listenImmediately = true
        var onClose: (() -> Unit)? = null
        override fun start(listener: DictationBackend.Listener) {
            this.listener = listener
            if (listenImmediately) listener.listening()
        }
        override fun stop() { stopped++ }
        override fun close() { closed++; onClose?.invoke() }
    }

    private class Fixture {
        var session = "server:session"
        var enabled = true
        var available = true
        var listenImmediately = true
        var draft = TextFieldValue("before after", TextRange(7))
        val backends = mutableListOf<Backend>()
        val delivered = mutableListOf<String>()
        val exceptions = mutableListOf<Exception>()
        val controller = ComposerDictation(
            sessionKey = session,
            available = { available },
            createBackend = { Backend().also { it.listenImmediately = listenImmediately; backends += it } },
            canDeliver = { enabled && it == session },
            onFinal = { delivered += it; draft = insertDictation(draft, it) },
            onException = { exceptions += it },
        )
        fun start(): Backend {
            val ticket = controller.requestPermission()!!
            controller.permissionResult(ticket, true)
            return backends.last()
        }
    }

    @Test fun partialIsPreviewOnlyAndFinalIsInsertedExactlyOnceIntoLatestDraft() {
        val f = Fixture()
        val backend = f.start()
        backend.listener.partial("hello")
        assertEquals("before after", f.draft.text)
        assertEquals("hello", f.controller.state.value.preview)
        // The user can edit and move the selection while listening; no original snapshot is restored.
        f.draft = TextFieldValue("new before after!", TextRange(4, 10))
        backend.listener.final(" spoken ")
        backend.listener.final("duplicate")
        backend.listener.partial("late")
        backend.listener.failure(DictationFailure.SERVICE)
        assertEquals("new spoken after!", f.draft.text)
        assertEquals(TextRange(10), f.draft.selection)
        assertEquals(listOf("spoken"), f.delivered)
        assertEquals(1, backend.closed)
        assertEquals(DictationState(generation = 2), f.controller.state.value)
    }

    @Test fun stopRequestsFinalButCancelDiscardsItAndInvalidatesCleanupCallbacks() {
        val f = Fixture()
        val first = f.start()
        f.controller.stop()
        f.controller.stop()
        assertEquals(1, first.stopped)
        assertEquals(DictationPhase.FINISHING, f.controller.state.value.phase)
        first.listener.final("kept")
        assertEquals(listOf("kept"), f.delivered)
        val second = f.start()
        second.onClose = { second.listener.final("cleanup callback") }
        f.controller.cancel()
        second.listener.final("cancelled")
        assertEquals(listOf("kept"), f.delivered)
        assertEquals(1, second.closed)
    }

    @Test fun modeOrEditorExitCancelsToggleAtEveryCapturePhaseAndPreservesLatestSelection() {
        for (phase in listOf(
            DictationPhase.PREPARING, DictationPhase.MODEL_PREPARING,
            DictationPhase.LISTENING, DictationPhase.FINISHING,
        )) {
            val f = Fixture().also { it.listenImmediately = false }
            val backend = f.start()
            when (phase) {
                DictationPhase.MODEL_PREPARING -> backend.listener.waitingForModel()
                DictationPhase.LISTENING -> backend.listener.listening()
                DictationPhase.FINISHING -> {
                    backend.listener.listening()
                    f.controller.stop()
                }
                else -> Unit
            }
            f.draft = TextFieldValue("edited selection", TextRange(2, 9))
            // ForegroundDictation's mode/enablement boundary and editor expansion both cancel.
            f.controller.cancel()
            f.controller.cancel()
            backend.listener.preparing()
            backend.listener.listening()
            backend.listener.final("late after exit")
            assertEquals(TextFieldValue("edited selection", TextRange(2, 9)), f.draft)
            assertEquals(1, backend.closed)
            assertEquals(if (phase == DictationPhase.FINISHING) 1 else 0, backend.stopped)
            assertTrue(f.delivered.isEmpty())
            assertEquals(DictationPhase.IDLE, f.controller.state.value.phase)
        }
    }

    @Test fun oldGenerationAndDifferentSessionOrForegroundCannotDeliver() {
        val f = Fixture()
        val first = f.start()
        f.controller.cancel()
        val second = f.start()
        first.listener.final("old")
        first.listener.failure(DictationFailure.SERVICE)
        assertEquals(DictationPhase.LISTENING, f.controller.state.value.phase)
        f.session = "server:another-session"
        second.listener.final("wrong session")
        f.session = "server:session"
        f.enabled = false
        second.listener.final("background")
        f.controller.cancel()
        f.enabled = true
        second.listener.final("after resume")
        assertTrue(f.delivered.isEmpty())
    }

    @Test fun permissionDenialCancellationAndDuplicatePermissionResultsDoNotStartBackend() {
        val f = Fixture()
        val denied = f.controller.requestPermission()!!
        f.controller.permissionResult(denied, false)
        assertEquals(DictationFailure.PERMISSION, f.controller.state.value.failure)
        f.controller.permissionResult(denied, true)
        assertTrue(f.backends.isEmpty())
        val cancelled = f.controller.requestPermission()!!
        f.controller.cancel()
        val current = f.controller.requestPermission()!!
        f.controller.permissionResult(cancelled, true)
        assertTrue(f.backends.isEmpty())
        f.controller.permissionResult(current, true)
        f.controller.permissionResult(current, true)
        assertEquals(1, f.backends.size)
    }

    @Test fun unavailableEmptyServiceErrorAndTimeoutPreserveDraftAndAllowRetry() {
        val f = Fixture()
        f.available = false
        assertNull(f.controller.requestPermission())
        assertEquals(DictationFailure.UNAVAILABLE, f.controller.state.value.failure)
        f.available = true
        f.start().listener.final(" \n ")
        assertEquals(DictationFailure.NO_MATCH, f.controller.state.value.failure)
        f.start().listener.failure(DictationFailure.SERVICE)
        assertEquals(DictationFailure.SERVICE, f.controller.state.value.failure)
        val backend = f.start()
        f.controller.fail(f.controller.state.value.generation, DictationFailure.TIMEOUT)
        backend.listener.final("late after timeout")
        assertEquals(DictationFailure.TIMEOUT, f.controller.state.value.failure)
        assertEquals("before after", f.draft.text)
        assertTrue(f.delivered.isEmpty())
        f.start().listener.final("retry")
        assertEquals(listOf("retry"), f.delivered)
    }

    @Test fun insertionPreservesUnselectedTextSupportsReversedSelectionAndDoesNotInventSpacing() {
        assertEquals(TextFieldValue("onetwothree", TextRange(6)),
            insertDictation(TextFieldValue("onethree", TextRange(3)), "two"))
        assertEquals(TextFieldValue("hello world!", TextRange(11)),
            insertDictation(TextFieldValue("hello old!", TextRange(9, 6)), "world"))
        assertEquals(TextFieldValue("你好", TextRange(2)), insertDictation(TextFieldValue(""), "你好"))
        val original = TextFieldValue("draft", TextRange(1, 3))
        assertEquals(original, insertDictation(original, "  "))
    }

    @Test fun backendStartAndCleanupExceptionsAreRecoverableAndRetireTicket() {
        val delivered = mutableListOf<String>()
        val errors = mutableListOf<Exception>()
        var listener: DictationBackend.Listener? = null
        val controller = ComposerDictation("session", { true }, {
            object : DictationBackend {
                override fun start(callback: DictationBackend.Listener) {
                    listener = callback
                    throw IllegalStateException("service start")
                }
                override fun stop() = Unit
                override fun close() { throw IllegalStateException("cleanup") }
            }
        }, { true }, { delivered += it }, { errors += it })
        controller.permissionResult(controller.requestPermission()!!, true)
        listener!!.final("late")
        assertEquals(2, errors.size)
        assertTrue(delivered.isEmpty())
        assertEquals(DictationPhase.IDLE, controller.state.value.phase)
        assertEquals(DictationFailure.SERVICE, controller.state.value.failure)
    }

    @Test fun cancellationDuringSupportProbeInvalidatesLateReadinessAndFinal() {
        lateinit var callbacks: DictationBackend.Listener
        var closed = false
        var delivered = false
        val controller = ComposerDictation("session", { true }, {
            object : DictationBackend {
                override fun start(listener: DictationBackend.Listener) { callbacks = listener }
                override fun stop() = Unit
                override fun close() { closed = true }
            }
        }, { true }, { delivered = true }, { throw AssertionError(it) })
        controller.permissionResult(controller.requestPermission()!!, true)
        assertEquals(DictationPhase.PREPARING, controller.state.value.phase)
        controller.cancel()
        callbacks.listening()
        callbacks.partial("retired")
        callbacks.final("retired")
        assertTrue(closed)
        assertFalse(delivered)
        assertEquals(DictationPhase.IDLE, controller.state.value.phase)
    }

    @Test fun releasedHoldDuringPreparationClosesProbeAndCannotStartLater() {
        val f = Fixture().also { it.listenImmediately = false }
        val preparing = f.start()
        assertEquals(DictationPhase.PREPARING, f.controller.state.value.phase)
        f.controller.stop()
        assertEquals(1, preparing.closed)
        assertEquals(0, preparing.stopped)
        preparing.listener.listening()
        preparing.listener.final("late support callback")
        assertEquals(DictationPhase.IDLE, f.controller.state.value.phase)
        assertTrue(f.delivered.isEmpty())
        f.listenImmediately = true
        f.start().listener.final("next deliberate hold")
        assertEquals(listOf("next deliberate hold"), f.delivered)
    }

    @Test fun modelReadinessReturnsToPreparationThenGracefulFinalIsStillInsertedExactlyOnce() {
        val f = Fixture().also { it.listenImmediately = false }
        val backend = f.start()
        backend.listener.waitingForModel()
        assertEquals(DictationPhase.MODEL_PREPARING, f.controller.state.value.phase)
        backend.listener.preparing()
        assertEquals(DictationPhase.PREPARING, f.controller.state.value.phase)
        backend.listener.listening()
        assertEquals(DictationPhase.LISTENING, f.controller.state.value.phase)
        f.controller.stop()
        assertEquals(1, backend.stopped)
        backend.listener.final("prepared model")
        backend.listener.final("duplicate")
        assertEquals(listOf("prepared model"), f.delivered)
        assertEquals("before prepared modelafter", f.draft.text)
    }

    @Test fun modelWaitDeadlineClosesOwnerAndLateReadinessCannotOpenRecording() {
        val f = Fixture().also { it.listenImmediately = false }
        val backend = f.start()
        backend.listener.waitingForModel()
        f.controller.deadline(f.controller.state.value.generation, DictationPhase.MODEL_PREPARING)
        backend.listener.preparing()
        backend.listener.listening()
        backend.listener.final("late installed model")
        assertEquals(DictationFailure.LANGUAGE_UNAVAILABLE, f.controller.state.value.failure)
        assertEquals(DictationPhase.IDLE, f.controller.state.value.phase)
        assertEquals(1, backend.closed)
        assertTrue(f.delivered.isEmpty())
    }

    @Test fun releasedPermissionTicketAndInterruptedDialogNeverAuthorizeLateGrant() {
        val f = Fixture()
        val released = f.controller.requestPermission()!!
        f.controller.stop()
        f.controller.permissionResult(released, true)
        assertTrue(f.backends.isEmpty())
        // ForegroundDictation also retires immediately BEFORE showing the OS dialog,
        // including when that dialog returns a grant before a pointer-up is delivered.
        val interrupted = f.controller.requestPermission()!!
        f.controller.cancel()
        f.controller.permissionResult(interrupted, true)
        assertTrue(f.backends.isEmpty())
        val freshHold = f.controller.requestPermission()!!
        f.controller.permissionResult(freshHold, true)
        assertEquals(1, f.backends.size)
    }

    @Test fun quickReholdCannotReplaceFinalizingBackendAndOnlyNextGenerationCanRestart() {
        val f = Fixture()
        val first = f.start()
        f.controller.stop()
        assertNull(f.controller.requestPermission())
        f.controller.stop()
        assertEquals(1, f.backends.size)
        assertEquals(1, first.stopped)
        first.listener.final("first")
        val second = f.start()
        first.listener.listening()
        first.listener.final("duplicate first")
        f.controller.stop()
        second.listener.final("second")
        assertEquals(listOf("first", "second"), f.delivered)
        assertEquals(1, second.stopped)
    }

    @Test fun finalizationDeadlineStillRetiresUnresponsiveBackendAndDiscardsLateFinal() {
        val f = Fixture()
        val backend = f.start()
        val generation = f.controller.state.value.generation
        f.controller.deadline(generation, DictationPhase.LISTENING)
        assertEquals(1, backend.stopped)
        assertEquals(DictationPhase.FINISHING, f.controller.state.value.phase)
        // A delayed/repeated old listening deadline cannot abort ongoing finalization.
        f.controller.deadline(generation, DictationPhase.LISTENING)
        assertNull(f.controller.state.value.failure)
        f.controller.deadline(generation, DictationPhase.FINISHING)
        backend.listener.final("too late")
        assertEquals(DictationFailure.TIMEOUT, f.controller.state.value.failure)
        assertTrue(f.delivered.isEmpty())
        assertEquals(1, backend.closed)
    }

    @Test fun recordingLimitFinalizesRealSegmentAccumulatorAndInsertsRecognizedTextOnce() {
        val transcript = DictationTranscript()
        lateinit var listener: DictationBackend.Listener
        var draft = TextFieldValue("before after", TextRange(7))
        var commits = 0
        val controller = ComposerDictation("session", { true }, {
            object : DictationBackend {
                override fun start(callback: DictationBackend.Listener) {
                    listener = callback
                    callback.listening()
                    transcript.segment("first segment")
                    callback.partial(transcript.preview("revised partial"))
                    transcript.segment("second segment")
                    callback.partial(transcript.preview(""))
                }
                override fun stop() { listener.final(transcript.final()) }
                override fun close() = Unit
            }
        }, { true }, { commits++; draft = insertDictation(draft, it) }, { throw AssertionError(it) })
        controller.permissionResult(controller.requestPermission()!!, true)
        assertEquals("before after", draft.text)
        controller.deadline(controller.state.value.generation, DictationPhase.LISTENING)
        listener.final(transcript.final())
        assertEquals("before first segment second segmentafter", draft.text)
        assertEquals(1, commits)
        assertNull(controller.state.value.failure)
    }
    @Test fun levelsOnlyBelongToCurrentListeningGenerationAndNeverSendText() {
        val f = Fixture().also { it.listenImmediately = false }
        val first = f.start()
        first.listener.level(1f)
        assertEquals(0f, f.controller.state.value.audioLevel)
        first.listener.listening(); first.listener.level(0.7f)
        assertEquals(0.7f, f.controller.state.value.audioLevel)
        first.listener.level(Float.NaN); assertEquals(0f,f.controller.state.value.audioLevel)
        first.listener.level(0.8f); f.controller.stop()
        assertEquals(0f,f.controller.state.value.audioLevel)
        first.listener.level(1f); assertEquals(0f,f.controller.state.value.audioLevel)
        f.controller.cancel()
        val second = f.start(); second.listener.listening(); second.listener.level(0.2f)
        first.listener.level(1f)
        assertEquals(0.2f,f.controller.state.value.audioLevel)
        assertTrue(f.delivered.isEmpty())
        assertEquals("before after",f.draft.text)
        f.controller.cancel()
    }

}

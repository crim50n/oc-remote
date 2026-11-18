package dev.minios.ocremote.ui.screens.chat

import org.junit.Assert.*
import org.junit.Test

class DictationTapGestureTest {
    private class Fixture {
        var state = DictationState()
        var starts = 0
        var stops = 0
        val gesture = DictationTapGesture({ state }) {
            when (state.phase) {
                DictationPhase.IDLE -> {
                    starts++
                    state = DictationState(state.generation + 1, DictationPhase.LISTENING)
                    true
                }
                DictationPhase.FINISHING -> false
                else -> {
                    stops++
                    state = state.copy(phase = DictationPhase.FINISHING)
                    true
                }
            }
        }
        fun tap() {
            gesture.down()
            gesture.up()
        }
    }

    @Test fun firstCompletedTapStartsAndSecondCompletedTapStopsExactlyOnce() {
        val f = Fixture()
        f.gesture.down()
        f.gesture.down()
        assertEquals(0, f.starts)
        f.gesture.up()
        f.gesture.up()
        f.gesture.cancel()
        assertEquals(1, f.starts)
        assertEquals(0, f.stops)
        assertEquals(DictationPhase.LISTENING, f.state.phase)
        f.tap()
        f.gesture.up()
        assertEquals(1, f.starts)
        assertEquals(1, f.stops)
        assertEquals(DictationPhase.FINISHING, f.state.phase)
    }

    @Test fun cancelledInitialTouchDoesNotOpenMicrophone() {
        val f = Fixture()
        f.gesture.down()
        f.gesture.cancel()
        f.gesture.up()
        assertEquals(0, f.starts)
        assertEquals(0, f.stops)
    }

    @Test fun cancelledTouchDuringDeliberateRecordingDoesNotStopIt() {
        val f = Fixture()
        f.tap()
        f.gesture.down()
        f.gesture.cancel()
        f.gesture.up()
        assertEquals(DictationPhase.LISTENING, f.state.phase)
        assertEquals(0, f.stops)
        f.tap()
        assertEquals(1, f.stops)
    }

    @Test fun repeatedTapsDuringFinishingCannotRestartOrStopAgain() {
        val f = Fixture()
        f.tap()
        f.tap()
        repeat(3) { f.tap() }
        assertEquals(1, f.starts)
        assertEquals(1, f.stops)
    }

    @Test fun finalBetweenStopDownAndUpCannotTurnStopIntoNewStart() {
        val f = Fixture()
        f.tap()
        f.gesture.down()
        f.state = DictationState(f.state.generation + 1)
        f.gesture.up()
        assertEquals(1, f.starts)
        assertEquals(0, f.stops)
        f.tap()
        assertEquals(2, f.starts)
    }

    @Test fun finalBetweenFinishingDownAndUpCannotStartNewCapture() {
        val f = Fixture()
        f.tap()
        f.tap()
        f.gesture.down()
        f.state = DictationState(f.state.generation + 1)
        f.gesture.up()
        assertEquals(1, f.starts)
        assertEquals(1, f.stops)
    }

    @Test fun retiredGenerationCannotActivateNewSessionOrModeOwner() {
        val f = Fixture()
        f.gesture.down()
        f.state = DictationState(10)
        f.gesture.up()
        assertEquals(0, f.starts)
        f.tap()
        f.gesture.down()
        f.state = DictationState(20, DictationPhase.LISTENING)
        f.gesture.up()
        assertEquals(0, f.stops)
    }

    @Test fun preparingCanProgressToListeningBeforeTheSameStopTapCompletes() {
        for (phase in listOf(
            DictationPhase.PERMISSION, DictationPhase.PREPARING, DictationPhase.MODEL_PREPARING,
        )) {
            val f = Fixture()
            f.state = DictationState(1, phase)
            f.gesture.down()
            f.state = f.state.copy(phase = DictationPhase.LISTENING)
            f.gesture.up()
            assertEquals(0, f.starts)
            assertEquals(1, f.stops)
        }
    }

    @Test fun automaticFinishingBetweenDownAndUpDoesNotIssueAnotherStop() {
        val f = Fixture()
        f.tap()
        f.gesture.down()
        f.state = f.state.copy(phase = DictationPhase.FINISHING)
        f.gesture.up()
        assertEquals(0, f.stops)
    }
}

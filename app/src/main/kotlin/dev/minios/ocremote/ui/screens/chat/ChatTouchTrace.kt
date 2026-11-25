package dev.minios.ocremote.ui.screens.chat

import android.view.MotionEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.logging.AppLogger

/** Main-thread count: kept chat tabs can attach/detach independently. */
internal object ChatTouchTraceWindow {
    private var timelines = 0

    fun attach() { timelines++ }
    fun detach() { timelines-- }

    fun record(event: MotionEvent) {
        if (!BuildConfig.DEBUG || timelines == 0) return
        val phase = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> "down"
            MotionEvent.ACTION_UP -> "up"
            MotionEvent.ACTION_CANCEL -> "cancel"
            else -> return
        }
        chatTouchTraceLog("window $phase")
    }
}

/** Temporary debug probe. No coordinates, message data, or event consumption. */
internal fun Modifier.chatTouchTrace(stage: String): Modifier {
    if (!BuildConfig.DEBUG) return this
    return pointerInput(stage) {
        awaitPointerEventScope {
            while (true) {
                val initial = awaitPointerEvent(PointerEventPass.Initial)
                val phase = when (initial.type) {
                    PointerEventType.Press -> "down"
                    PointerEventType.Release -> "up"
                    else -> continue
                }
                chatTouchTraceLog("$stage $phase initial consumed=${initial.changes.any { it.isConsumed }}")
                val final = awaitPointerEvent(PointerEventPass.Final)
                chatTouchTraceLog("$stage $phase final consumed=${final.changes.any { it.isConsumed }}")
            }
        }
    }
}

internal fun chatTouchTraceLog(event: String) {
    if (BuildConfig.DEBUG) AppLogger.d("ChatTouchTrace", event)
}

package dev.minios.ocremote.ui.screens.chat

import androidx.compose.ui.unit.dp

internal val ComposerActionTouchSize = 48.dp
internal val ComposerActionCircleSize = 36.dp

internal enum class ComposerAction {
    SEND,
    STOP,
    DISABLED,
}

internal fun composerAction(
    isBusy: Boolean,
    isSending: Boolean,
    hasDraft: Boolean,
    isShellMode: Boolean,
): ComposerAction {
    if (isSending) return ComposerAction.DISABLED
    if (isBusy && !hasDraft) return ComposerAction.STOP
    if (hasDraft && (!isShellMode || !isBusy)) return ComposerAction.SEND
    return ComposerAction.DISABLED
}

/** Keep the primary action from sending incomplete dictation or a partially imported draft. */
internal fun composerSendEnabled(
    action: ComposerAction,
    dictationPhase: DictationPhase,
    holdActive: Boolean,
    importingImage: Boolean = false,
): Boolean = action == ComposerAction.SEND &&
    dictationPhase == DictationPhase.IDLE && !holdActive && !importingImage

package dev.minios.ocremote.ui.screens.chat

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

/** Mic replaces only the empty idle Send slot. Any admitted capture owns it through finalization. */
internal fun composerUsesDictationAction(
    action: ComposerAction,
    text: String,
    hasAttachments: Boolean,
    isSending: Boolean,
    isShellMode: Boolean,
    dictationPhase: DictationPhase,
    holdActive: Boolean,
): Boolean {
    if (isShellMode) return false
    if (holdActive || dictationPhase != DictationPhase.IDLE) return true
    return action == ComposerAction.DISABLED && text.isEmpty() && !hasAttachments && !isSending
}

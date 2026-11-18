package dev.minios.ocremote.service

/** A live voice FGS supplies the CPU lease independently of the general SSE battery setting. */
internal fun recoverConnectionOnWake(backgroundWakeLockEnabled: Boolean, voiceForegroundLease: Boolean): Boolean =
    !backgroundWakeLockEnabled && !voiceForegroundLease

package dev.minios.ocremote.service

import org.junit.Assert.*
import org.junit.Test

class VoiceWakeRecoveryTest {
    @Test fun voiceCpuLeasePreventsScreenUnlockFromReplacingHealthyServerEpochs() {
        assertFalse(recoverConnectionOnWake(backgroundWakeLockEnabled = false, voiceForegroundLease = true))
        assertFalse(recoverConnectionOnWake(backgroundWakeLockEnabled = true, voiceForegroundLease = true))
        assertFalse(recoverConnectionOnWake(backgroundWakeLockEnabled = true, voiceForegroundLease = false))
        assertTrue(recoverConnectionOnWake(backgroundWakeLockEnabled = false, voiceForegroundLease = false))
    }
}

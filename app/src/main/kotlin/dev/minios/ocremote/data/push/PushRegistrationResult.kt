package dev.minios.ocremote.data.push

/** An enrollment outcome; only [RETRY] warrants a scheduled retry of this attempt. */
internal enum class PushRegistrationResult {
    ACTIVE,
    INACTIVE,
    RETRY,
}

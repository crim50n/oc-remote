package dev.minios.ocremote.data.voice

/** Wire-compatible model examples for JVM tests only. Not shipped model choices. */
internal val testPhoneRealtimeModels = listOf(
    "gpt-realtime",
    "gpt-realtime-1.5",
    "gpt-realtime-2",
    "gpt-realtime-2.1",
    "gpt-realtime-2.1-mini",
    "gpt-realtime-mini",
    "gpt-realtime-mini-2025-12-15",
    "gpt-realtime-sample-future",
)
internal val testPhoneVoiceModels = testPhoneRealtimeModels.toSet() + "gpt-live-1"

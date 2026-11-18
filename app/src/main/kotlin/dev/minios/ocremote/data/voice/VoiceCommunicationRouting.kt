package dev.minios.ocremote.data.voice

internal enum class VoiceCommunicationKind { EARPIECE, SPEAKER, WIRED, USB, BLUETOOTH, HEARING_AID, OTHER }
internal data class VoiceCommunicationDevice(val id: Int, val kind: VoiceCommunicationKind) {
    val headset get() = kind in setOf(VoiceCommunicationKind.WIRED, VoiceCommunicationKind.USB,
        VoiceCommunicationKind.BLUETOOTH, VoiceCommunicationKind.HEARING_AID)
}
internal data class VoiceCommunicationSnapshot(val devices: List<VoiceCommunicationDevice>, val activeId: Int?)

/** Stable automatic selection. Existing headset routes win; unplugged/unknown devices cannot win. */
internal fun preferredVoiceCommunicationDevice(snapshot: VoiceCommunicationSnapshot, speaker: Boolean): VoiceCommunicationDevice? {
    if (speaker) return snapshot.devices.firstOrNull { it.kind == VoiceCommunicationKind.SPEAKER }
    snapshot.devices.firstOrNull { it.id == snapshot.activeId && it.headset }?.let { return it }
    for (kind in listOf(VoiceCommunicationKind.WIRED, VoiceCommunicationKind.USB,
        VoiceCommunicationKind.HEARING_AID, VoiceCommunicationKind.BLUETOOTH, VoiceCommunicationKind.EARPIECE,
        VoiceCommunicationKind.SPEAKER)) {
        snapshot.devices.firstOrNull { it.kind == kind }?.let { return it }
    }
    return null
}

/** Requests are separate from observations; callbacks never fabricate a successful route. */
internal class VoiceCommunicationRouting(
    private val snapshot: () -> VoiceCommunicationSnapshot,
    private val request: (Int) -> Boolean,
) {
    private var topology: Set<VoiceCommunicationDevice>? = null
    private var speakerOverride = false
    val usesSpeakerOverride: Boolean get() = speakerOverride
    var requestedId: Int? = null
        private set

    fun start(speaker: Boolean): Boolean = select(speaker)
    fun select(speaker: Boolean): Boolean {
        val actual = snapshot()
        topology = actual.devices.toSet()
        val target = preferredVoiceCommunicationDevice(actual, speaker) ?: return false
        // Explicitly pin a selection, even if it already happens to be active. Otherwise a
        // queued older request could take over after a quick Speaker -> Auto tap sequence.
        if (!request(target.id)) return false
        speakerOverride = speaker
        requestedId = target.id
        return true
    }

    fun devicesChanged() {
        val actual = snapshot()
        val next = actual.devices.toSet()
        if (topology == null || topology == next) return
        topology = next
        // A manually selected speaker remains selected when a headset arrives. Ordinary
        // route observations (including another app/system choice) never enter this method.
        if (speakerOverride) return
        val target = preferredVoiceCommunicationDevice(actual, false) ?: return
        if (target.id == actual.activeId) return
        if (request(target.id)) requestedId = target.id
    }
}

package dev.minios.ocremote.data.repository

/** Explicit commands for one exact saved profile ID, never an endpoint or credentials. */
interface ServerConnectionCommands {
    /** Called when this command's admission finishes, including rejection; not an SSE success signal. */
    fun connect(serverId: String, onAdmissionFinished: (() -> Unit)? = null)

    /** Attach only the verified saved revision. The callback describes admission, not SSE readiness. */
    fun connectRevision(serverId: String, revision: String, onAdmissionFinished: (Boolean) -> Unit) {
        onAdmissionFinished(false) // Adapters without revision support must not fall back to an ID-only connect.
    }

    /** Called once this command has retired the profile's pending starts and stream. */
    fun disconnect(serverId: String, onProcessed: (() -> Unit)? = null)
}

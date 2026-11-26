package dev.minios.ocremote.domain.model

/** Immutable authorization for a single session and connection identity; contains no credentials. */
data class VoiceSessionLaunch(
    val serverId: String,
    val sessionId: String,
    val directory: String,
    val workspaceId: String?,
    val configurationRevision: Long,
    val locationRevision: Long,
    val processIdentity: String = VoiceLaunchProcess.identity,
    val sessionCreatedAt: Long? = null,
    val sessionProjectId: String? = null,
)

/** A restored route with old process-local revisions must not resume a live call. */
internal object VoiceLaunchProcess {
    val identity: String = java.util.UUID.randomUUID().toString()
}

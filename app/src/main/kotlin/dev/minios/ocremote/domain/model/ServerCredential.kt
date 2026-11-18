package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Display metadata only. Secret credential values are discarded by the response projection. */
@Serializable
data class ServerCredential(
    val id: String,
    @SerialName("integrationID") val integrationId: String,
    val label: String,
    val active: Boolean,
    val value: Kind,
) {
    @Serializable data class Kind(val type: String)
}

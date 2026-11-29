package dev.minios.ocremote.ui.navigation

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import java.util.UUID

/** Tracks a share until an exact chat can import it into its draft. Only URI references are saved. */
internal class SharedDraftNavigation private constructor(saved: Delivery? = null) {
    internal data class Delivery(
        val id: String,
        val uris: List<Uri>,
        val serverId: String? = null,
        val sessionId: String? = null,
        val creationEntryId: String? = null,
    )

    var delivery by mutableStateOf(saved)
        private set

    fun receive(uris: List<Uri>, id: String = UUID.randomUUID().toString()) {
        val readableSchemes = uris.filter { it.scheme == "content" }.distinct()
        if (readableSchemes.isNotEmpty() && delivery?.id != id) delivery = Delivery(id, readableSchemes)
    }

    fun select(serverId: String, sessionId: String? = null, creationEntryId: String? = null) {
        if (serverId.isNotBlank() && sessionId?.isBlank() != true) {
            delivery = delivery?.copy(serverId = serverId, sessionId = sessionId, creationEntryId = creationEntryId)
        }
    }

    fun creationDeliveryId(serverId: String, entryId: String): String? =
        delivery?.takeIf { it.serverId == serverId && it.sessionId == null && it.creationEntryId == entryId }?.id

    fun sessionCreated(serverId: String, sessionId: String, entryId: String? = null, deliveryId: String? = null) {
        val current = delivery
        if (current?.serverId == serverId && current.sessionId == null && current.creationEntryId == entryId &&
            (if (entryId == null) deliveryId == null else current.id == deliveryId)
        ) {
            select(serverId, sessionId)
        }
    }

    fun forSession(serverId: String, sessionId: String): Delivery? =
        delivery?.takeIf { it.serverId == serverId && it.sessionId == sessionId }

    fun handled(expectedId: String, uri: Uri) {
        val current = delivery?.takeIf { it.id == expectedId } ?: return
        delivery = current.copy(uris = current.uris - uri)
    }

    fun clear(expectedId: String? = delivery?.id) {
        if (delivery?.id == expectedId) delivery = null
    }

    companion object {
        private val saver: Saver<SharedDraftNavigation, Any> = listSaver(
            save = { state ->
                state.delivery?.let {
                    listOf(it.id, ArrayList(it.uris), it.serverId, it.sessionId, it.creationEntryId)
                } ?: emptyList()
            },
            restore = { values ->
                @Suppress("UNCHECKED_CAST")
                SharedDraftNavigation(
                    values.takeIf { it.size == 5 }?.let {
                        Delivery(it[0] as String, it[1] as List<Uri>, it[2] as String?, it[3] as String?, it[4] as String?)
                    },
                )
            },
        )

        @Composable
        fun remember(): SharedDraftNavigation = rememberSaveable(saver = saver) { SharedDraftNavigation() }
    }
}

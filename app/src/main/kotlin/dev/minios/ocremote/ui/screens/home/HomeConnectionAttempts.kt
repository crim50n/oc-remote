package dev.minios.ocremote.ui.screens.home

/** Main-thread owner of provisional spinners, from health check through foreground admission. */
internal class HomeConnectionAttempts {
    data class Ticket(val serverId: String, val generation: Long)

    private var nextGeneration = 0L
    private val pending = mutableMapOf<String, Ticket>()

    fun begin(serverId: String): Ticket =
        Ticket(serverId, ++nextGeneration).also { pending[serverId] = it }

    fun isCurrent(ticket: Ticket): Boolean = pending[ticket.serverId] == ticket

    fun finish(ticket: Ticket): Boolean = pending.remove(ticket.serverId, ticket)

    fun retire(serverId: String) {
        pending.remove(serverId)
    }

    fun connectingIds(serviceConnecting: Set<String>, serviceConnected: Set<String>): Set<String> =
        (pending.keys + serviceConnecting) - serviceConnected
}

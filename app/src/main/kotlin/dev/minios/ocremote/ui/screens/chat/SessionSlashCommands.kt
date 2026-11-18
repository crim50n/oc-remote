package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.CommandInfo
import dev.minios.ocremote.data.api.isObsoleteSessionSharingCommand

/** Filter both sides so an old client snapshot or a server catalog cannot restore retired actions. */
internal fun sessionSlashCommands(clientCommands: List<SlashCommand>, commands: List<CommandInfo>): List<SlashCommand> {
    val client = clientCommands.filterNot { isObsoleteSessionSharingCommand(it.name) }
    val clientNames = client.map { it.name }.toSet()
    val server = commands.filter {
        it.source != "skill" && it.name !in clientNames && !it.name.equals("btw", ignoreCase = true) &&
            !isObsoleteSessionSharingCommand(it.name)
    }.map { SlashCommand(it.name, it.description, "server") }
    return client + server
}

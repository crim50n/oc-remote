package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.BackgroundCommandsApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.currentBackgroundCommandRun
import dev.minios.ocremote.data.api.matchesBackgroundCommandCancellation
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.BackgroundSubagentRow
import dev.minios.ocremote.domain.model.ServerShellJob

internal data class BackgroundCommandKey(val id: String, val sessionId: String, val shellId: String, val started: Long) {
    val saveableKey get() = "${id.length}:$id${sessionId.length}:$sessionId${shellId.length}:$shellId:$started"
}
internal val BackgroundCommand.key get() = BackgroundCommandKey(id, sessionId, shellId, started)

internal enum class BackgroundCommandStatus { RUNNING, COMPLETED, SUCCEEDED, FAILED, CANCELLED, UNKNOWN }

internal data class BackgroundCommandItem(
    val job: BackgroundCommand,
    val observed: Boolean = true,
    val shell: ServerShellJob? = null,
    val ownerDirectory: String? = null,
    val ambiguousObservation: Boolean = false,
) {
    val status: BackgroundCommandStatus get() = when {
        // The list can drop a consumed job, but an explicitly observed cancellation is terminal.
        job.status == "cancelled" -> BackgroundCommandStatus.CANCELLED
        shell?.status == "exited" -> when {
            shell.exit == null -> BackgroundCommandStatus.COMPLETED
            shell.exit == 0.0 -> BackgroundCommandStatus.SUCCEEDED
            else -> BackgroundCommandStatus.FAILED
        }
        shell?.status == "timeout" -> BackgroundCommandStatus.FAILED
        shell?.status == "killed" -> BackgroundCommandStatus.CANCELLED
        job.status == "completed" -> BackgroundCommandStatus.COMPLETED
        job.status == "error" -> BackgroundCommandStatus.FAILED
        observed && !ambiguousObservation && job.isRunning -> BackgroundCommandStatus.RUNNING
        else -> BackgroundCommandStatus.UNKNOWN
    }
}

internal data class BackgroundCommandsBinding(
    val serverId: String,
    val parentSessionId: String,
    val connection: ServerConnection,
    val configurationRevision: Long,
    val directory: String,
    val connectionRevision: Long = 0L,
    val locationRevision: Long = 0L,
    val screenRevision: Long = 0L,
)

internal enum class BackgroundCommandCancellationStatus {
    SUBMITTING, REQUESTED, NOT_VERIFIED, UNCONFIRMED, UNSUPPORTED, REJECTED,
}

internal class BackgroundCommandCancellationTarget(
    val job: BackgroundCommand,
    val ownerDirectory: String,
    val ownerLocationRevision: Long,
)

internal data class BackgroundCommandsState(
    val items: List<BackgroundCommandItem> = emptyList(),
    val supported: Boolean? = null,
    val connected: Boolean = false,
    val refreshing: Boolean = false,
    val refreshFailed: Boolean = false,
    val open: Boolean = false,
    val selected: BackgroundCommandKey? = null,
    val detailLoading: Boolean = false,
    val outputUnavailable: Boolean = false,
    val output: ServerShellJob.Output? = null,
    val outputStart: Long = 0,
    val previousCursors: List<Long> = emptyList(),
    val cancellationSupported: Boolean? = null,
    val cancelConfirmation: BackgroundCommandCancellationTarget? = null,
    val cancellationStatuses: Map<BackgroundCommandKey, BackgroundCommandCancellationStatus> = emptyMap(),
) {
    // The popover has one row slot per job ID. Use the exact active generation when proven,
    // otherwise keep the most recent observation and the existing explicit history.
    val overviewItems get() = items.groupBy { it.job.id }.values.mapNotNull { runs ->
        runs.currentItem() ?: runs.maxWithOrNull(
            compareBy<BackgroundCommandItem> { it.observed }
                .thenBy { it.job.started }.thenBy { !it.job.isRunning },
        )
    }.sortedByDescending { it.job.started }

    val runningItems get() = if (connected && supported == true) items.groupBy { it.job.id }.values
        .mapNotNull { it.currentItem() }.sortedByDescending { it.job.started } else emptyList()

    val runningCount get() = runningItems.size

    fun verifiedRunning(key: BackgroundCommandKey): BackgroundCommandItem? {
        val observed = items.filter { it.observed && it.job.id == key.id }
        val item = observed.currentItem() ?: return null
        return item.takeIf {
            it.job.key == key && it.shell?.status == "running" && !it.ownerDirectory.isNullOrBlank() &&
                observed.map { it.job }.matchesBackgroundCommandCancellation(it.job)
        }
    }

    private fun List<BackgroundCommandItem>.currentItem(): BackgroundCommandItem? {
        // A repeated UI item is one row. Ambiguity recorded at API ingress still wins,
        // and cancellation checks every original observation independently.
        val observed = filter { it.observed }.distinct()
        if (observed.any { it.ambiguousObservation }) return null
        val active = observed.map { it.job }.currentBackgroundCommandRun() ?: return null
        return observed.singleOrNull { it.job === active && it.status == BackgroundCommandStatus.RUNNING }
    }

    fun canCancel(key: BackgroundCommandKey): Boolean =
        open && selected == key && connected && supported == true && cancellationSupported == true &&
            BackgroundCommandCancellationStatus.SUBMITTING !in cancellationStatuses.values &&
            cancellationStatuses[key] !in setOf(BackgroundCommandCancellationStatus.REQUESTED,
                BackgroundCommandCancellationStatus.UNCONFIRMED) && verifiedRunning(key) != null
}

internal fun showBackgroundCommandActivity(sessionLoaded: Boolean, terminalMode: Boolean,
    state: BackgroundCommandsState): Boolean =
    sessionLoaded && !terminalMode && state.runningCount > 0

internal fun backgroundCommandOwnerLabels(
    state: BackgroundCommandsState,
    agents: List<BackgroundSubagentRow>,
    sessionId: String,
    currentSession: String,
): Map<String, String> {
    val agentTitles = agents.associate { it.sessionId to it.title?.trim()?.takeIf(String::isNotEmpty) }
    val titles = state.overviewItems.groupBy { it.job.sessionId }.mapValues { (id, items) ->
        if (id == sessionId) currentSession
        else agentTitles[id] ?: items.firstNotNullOfOrNull { it.job.ownerTitle?.trim()?.takeIf(String::isNotEmpty) }
    }
    val duplicates = titles.values.filterNotNull().groupingBy { it }.eachCount()
    val shortIds = titles.keys.groupingBy { it.takeLast(8) }.eachCount()
    return titles.mapValues { (id, title) ->
        val short = id.takeLast(8).takeIf { shortIds[it] == 1 } ?: id
        when {
            id == sessionId -> currentSession
            title == null -> short
            duplicates[title] == 1 -> title
            else -> "$title · $short"
        }
    }
}

/** Keep bounded recent history; absence never invents completion. */
internal fun mergeBackgroundCommands(previous: List<BackgroundCommandItem>, jobs: List<BackgroundCommand>) =
    jobs.groupBy { it.key }.values.map { observations ->
        val job = observations.firstOrNull { !it.isRunning } ?: observations.first()
        val old = previous.firstOrNull { it.job.sameRunAs(job) }
        BackgroundCommandItem(job, shell = old?.shell, ownerDirectory = old?.ownerDirectory,
            ambiguousObservation = observations.size > 1 && observations.any { it.isRunning })
    } + previous.filter { old -> jobs.none { it.key == old.job.key } }
        .sortedByDescending { it.job.started }.take(64).map { it.copy(observed = false) }

internal interface BackgroundCommandsBackend {
    suspend fun list(binding: BackgroundCommandsBinding): List<BackgroundCommand>?
    suspend fun retainedOwners(binding: BackgroundCommandsBinding, candidates: Set<String>): Set<String> = candidates
    suspend fun resolve(binding: BackgroundCommandsBinding, job: BackgroundCommand): BackgroundCommandsApi.Target
    suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target,
        cursor: Long): ServerShellJob.Output
    suspend fun supportsCancellation(binding: BackgroundCommandsBinding): Boolean = false
    suspend fun cancel(
        binding: BackgroundCommandsBinding, target: BackgroundCommandCancellationTarget, admit: () -> Boolean,
    ): BackgroundCommandsApi.CancelResult = BackgroundCommandsApi.CancelResult.UNSUPPORTED
}

internal class ServerBackgroundCommandsBackend(private val api: BackgroundCommandsApi) : BackgroundCommandsBackend {
    override suspend fun list(binding: BackgroundCommandsBinding) =
        api.list(binding.connection, binding.parentSessionId)
    override suspend fun retainedOwners(binding: BackgroundCommandsBinding, candidates: Set<String>) =
        api.retainedOwners(binding.connection, binding.parentSessionId, candidates)
    override suspend fun resolve(binding: BackgroundCommandsBinding, job: BackgroundCommand) =
        api.resolve(binding.connection, binding.parentSessionId, job)
    override suspend fun output(binding: BackgroundCommandsBinding, target: BackgroundCommandsApi.Target, cursor: Long) =
        api.output(binding.connection, target, cursor)
    override suspend fun supportsCancellation(binding: BackgroundCommandsBinding) =
        api.supportsCancellation(binding.connection)
    override suspend fun cancel(
        binding: BackgroundCommandsBinding, target: BackgroundCommandCancellationTarget, admit: () -> Boolean,
    ) = api.cancel(binding.connection, binding.parentSessionId, binding.directory, target.job, target.ownerDirectory, admit)
}

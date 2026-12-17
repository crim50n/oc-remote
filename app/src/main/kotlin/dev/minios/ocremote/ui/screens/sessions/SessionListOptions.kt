package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem

internal enum class SessionSort(val label: Int) {
    UPDATED(R.string.sessions_sort_updated),
    UNREAD(R.string.sessions_sort_unread),
    CREATED(R.string.sessions_sort_created),
    TITLE(R.string.sessions_sort_title),
}

internal enum class SessionFilter(val label: Int) {
    ALL(R.string.sessions_filter_all),
    UNREAD(R.string.sessions_filter_unread),
    RUNNING(R.string.sessions_filter_running),
}

internal fun sessionOrder(sort: SessionSort, unread: Set<String>): Comparator<SessionItem> {
    val pinned = compareBy<SessionItem> { it.favoriteIndex ?: Int.MAX_VALUE }
    return when (sort) {
        SessionSort.UPDATED -> pinned
        SessionSort.UNREAD -> pinned.thenByDescending { it.session.id in unread }
        SessionSort.CREATED -> pinned.thenByDescending { it.session.time.created }
        SessionSort.TITLE -> pinned.thenBy { it.session.title.isNullOrBlank() }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.session.title.orEmpty().trim() }
    }.thenByDescending { it.session.time.updated }.thenBy { it.session.id }
}

internal fun visibleSessionGroups(
    groups: List<ProjectSessionGroup>,
    search: String,
    sort: SessionSort,
    filter: SessionFilter,
    unread: Set<String>,
    grouped: Boolean = true,
): List<ProjectSessionGroup> {
    val query = search.trim()
    if (query.isEmpty() && filter == SessionFilter.ALL && (!grouped || sort == SessionSort.UPDATED)) return groups
    val order = sessionOrder(sort, unread)
    val result = groups.mapNotNull { group ->
        val projectMatches = query.isEmpty() || group.projectName.contains(query, true) ||
            group.directory.contains(query, true) || group.branch?.contains(query, true) == true
        val items = group.sessions.filter { item ->
            val include = when (filter) {
                SessionFilter.ALL -> true
                SessionFilter.UNREAD -> item.session.id in unread
                SessionFilter.RUNNING -> item.status != SessionStatus.Idle
            }
            include && (projectMatches || item.session.title?.contains(query, true) == true ||
                item.session.id.contains(query, true) || item.session.directory.contains(query, true) ||
                item.category?.name?.contains(query, true) == true)
        }
        if (items.isEmpty()) null else group.copy(sessions = if (grouped) items.sortedWith(order) else items)
    }
    if (!grouped) return result
    val pinned = compareBy<ProjectSessionGroup> { it.sessions.first().favoriteIndex ?: Int.MAX_VALUE }
    return when (sort) {
        SessionSort.TITLE -> result.sortedWith(pinned.thenBy(String.CASE_INSENSITIVE_ORDER) { it.projectName })
        SessionSort.CREATED -> result.sortedWith(pinned.thenByDescending { it.sessions.first().session.time.created })
        SessionSort.UNREAD -> result.sortedWith(pinned.thenByDescending { it.sessions.first().session.id in unread }
            .thenByDescending { it.sessions.first().session.time.updated })
        SessionSort.UPDATED -> result.sortedWith(pinned.thenByDescending { it.sessions.first().session.time.updated })
    }
}

@Composable
internal fun UnreadSessionCount(count: Int) {
    if (count <= 0) return
    val description = stringResource(R.string.sessions_unread_count, count)
    Badge(
        modifier = Modifier.semantics { contentDescription = description },
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) { Text(count.toString()) }
}

@Composable
internal fun SessionOptions(
    sort: SessionSort,
    filter: SessionFilter,
    unreadCount: Int,
    onSort: (SessionSort) -> Unit,
    onFilter: (SessionFilter) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            BadgedBox(badge = { UnreadSessionCount(unreadCount) }) {
                Icon(Lucide.ListFilter, stringResource(R.string.sessions_sort_filter),
                    tint = if (sort != SessionSort.UPDATED || filter != SessionFilter.ALL)
                        MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AppDropdownMenu(expanded, { expanded = false }) {
            SessionFilter.entries.forEach { option ->
                ListOption(option.label, option == filter) { expanded = false; onFilter(option) }
            }
            HorizontalDivider()
            SessionSort.entries.forEach { option ->
                ListOption(option.label, option == sort) { expanded = false; onSort(option) }
            }
        }
    }
}

@Composable
private fun ListOption(label: Int, checked: Boolean, onClick: () -> Unit) {
    AppDropdownMenuItem(
        text = { Text(stringResource(label)) },
        modifier = Modifier.semantics { selected = checked },
        trailingIcon = {
            if (checked) Icon(Lucide.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        },
        onClick = onClick,
    )
}

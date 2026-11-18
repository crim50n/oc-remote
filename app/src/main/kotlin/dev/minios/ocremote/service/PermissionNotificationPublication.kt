package dev.minios.ocremote.service

/**
 * All notification publication takes the session visibility lock before the ledger monitor.
 * Retirement takes only the ledger monitor. No path holds the ledger while acquiring visibility.
 * PermissionNotificationStore's reads/removals use this same monitor, including answer completion.
 */
internal class PermissionNotificationPublication(
    private val store: PermissionActionStore,
    private val postUnlessActive: (String, String, () -> Unit) -> Boolean,
) {
    fun postIfRetained(record: PermissionNotificationRecord, publish: () -> Unit): Boolean {
        var posted = false
        postUnlessActive(record.serverId, record.sessionId) {
            synchronized(store) {
                if (store.get(record.token) == record) {
                    publish()
                    posted = true
                }
            }
        }
        return posted
    }

    fun retire(record: PermissionNotificationRecord, cancel: () -> Unit) {
        synchronized(store) {
            store.remove(record.token)
            cancel()
        }
    }
}

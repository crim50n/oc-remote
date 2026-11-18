package dev.minios.ocremote.service

import android.content.Context
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Small no-backup ledger, written before posting a PendingIntent. Contains no server credentials. */
@Singleton
internal class PermissionNotificationStore @Inject constructor(
    @ApplicationContext context: Context,
    private val json: Json,
) : PermissionActionStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "permission-notifications.json"))
    private var cached: List<PermissionNotificationRecord>? = null

    @Synchronized
    fun all(): List<PermissionNotificationRecord> {
        cached?.let { return it }
        val records = if (file.baseFile.exists()) {
            file.openRead().bufferedReader().use { json.decodeFromString<List<PermissionNotificationRecord>>(it.readText()) }
        } else emptyList()
        cached = records
        return records
    }

    @Synchronized
    override fun get(token: String): PermissionNotificationRecord? = all().firstOrNull { it.token == token }

    @Synchronized
    fun put(record: PermissionNotificationRecord) {
        // Bound retained identities; old visible notifications then fail closed on their next tap.
        write((all().filterNot { it.token == record.token } + record).takeLast(128))
    }

    @Synchronized
    override fun remove(token: String) = write(all().filterNot { it.token == token })

    private fun write(records: List<PermissionNotificationRecord>) {
        val output = file.startWrite()
        try {
            output.write(json.encodeToString(records).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
            cached = records
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }
}

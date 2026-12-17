package dev.minios.ocremote.data.repository

import android.content.Context
import dev.minios.ocremote.logging.AppLogger as Log
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.api.ModelSelection
import dev.minios.ocremote.data.api.PromptPart
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val PENDING_PROMPTS_TAG = "PendingPromptRepository"
private const val PENDING_PROMPTS_FILE = "pending_prompts.json"

@Serializable
data class PendingPromptRecord(
    val messageId: String,
    val sessionId: String,
    val parts: List<PromptPart>,
    val model: ModelSelection? = null,
    val agent: String? = null,
    val variant: String? = null,
    val directory: String? = null,
    val createdAt: Long,
    val serverId: String = "",
    val uncertain: Boolean = false,
    val metadata: JsonObject? = null,
    val quotedDraft: Draft? = null,
)

@Singleton
class PendingPromptRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json,
) {
    private val file: File get() = File(context.filesDir, PENDING_PROMPTS_FILE)
    private var records: MutableMap<String, PendingPromptRecord>? = null
    private var loadFailure: Exception? = null

    @Synchronized
    fun getForSession(serverId: String, sessionId: String): List<PendingPromptRecord> =
        ensureLoaded().values.filter { it.serverId == serverId && it.sessionId == sessionId }.sortedBy { it.createdAt }

    @Synchronized
    fun save(record: PendingPromptRecord) {
        require(record.serverId.isNotBlank()) { "Pending prompt server is required" }
        persist(ensureLoaded() + ("${record.serverId}:${record.messageId}" to record))
    }

    @Synchronized
    fun remove(serverId: String, messageId: String): Boolean {
        return try {
            if ("$serverId:$messageId" in ensureLoaded()) persist(ensureLoaded() - "$serverId:$messageId")
            true
        } catch (e: Exception) {
            Log.e(PENDING_PROMPTS_TAG, "Failed to remove pending prompt", e)
            false
        }
    }

    private fun ensureLoaded(): MutableMap<String, PendingPromptRecord> {
        records?.let { return it }
        records = try {
            file.takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() }
                ?.let { json.decodeFromString<Map<String, PendingPromptRecord>>(it).toMutableMap() }
                ?: mutableMapOf()
        } catch (e: Exception) {
            Log.e(PENDING_PROMPTS_TAG, "Failed to load pending prompts", e)
            loadFailure = e
            mutableMapOf()
        }
        return records!!
    }

    private fun persist(updated: Map<String, PendingPromptRecord>) {
        loadFailure?.let { throw java.io.IOException("Pending prompt storage could not be read", it) }
        val temporary = File(file.parentFile, "${file.name}.tmp")
        try {
            java.io.FileOutputStream(temporary).use { output ->
                output.write(json.encodeToString(updated).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            java.nio.file.Files.move(temporary.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            records = updated.toMutableMap()
        } catch (e: Exception) {
            Log.e(PENDING_PROMPTS_TAG, "Failed to persist pending prompts", e)
            throw java.io.IOException("Unable to save pending prompt", e)
        } finally {
            temporary.delete()
        }
    }
}

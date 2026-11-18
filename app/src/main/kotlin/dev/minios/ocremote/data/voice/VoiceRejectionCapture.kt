package dev.minios.ocremote.data.voice

import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

/**
 * Potentially sensitive, untrusted LOCAL evidence, never a public diagnostic/export.
 * DEBUG only; one first-error record per voice start, retained after End for private inspection.
 * The caller supplies noBackupFilesDir. There is intentionally no read/export API.
 */
internal class VoiceRejectionCapture(
    private val noBackupDirectory: () -> File,
    private val json: Json,
    private val enabled: Boolean = BuildConfig.DEBUG,
    private val reportUnavailable: () -> Unit = {
        Log.e("Voice", "Private debug voice rejection evidence unavailable")
    },
) {
    constructor(
        noBackupDirectory: File,
        json: Json,
        enabled: Boolean = BuildConfig.DEBUG,
        reportUnavailable: () -> Unit = { Log.e("Voice", "Private debug voice rejection evidence unavailable") },
    ) : this({ noBackupDirectory }, json, enabled, reportUnavailable)

    internal class Session internal constructor(
        private val owner: VoiceRejectionCapture,
        internal val generation: Long?,
        internal val directory: File? = null,
    ) {
        internal var attempted = false

        fun capture(engine: VoiceEngine, root: JsonObject) = owner.capture(this, engine, root)
        override fun toString() = "VoiceRejectionCapture.Session(redacted)"
    }

    /** Starts even for other engines, so an earlier Live record never represents a new call. */
    fun start(): Session {
        if (!enabled) return Session(this, null)
        return synchronized(LOCK) {
            val token = ++generation
            try {
                val directory = noBackupDirectory()
                if (!directory.isDirectory && !directory.mkdirs())
                    throw IllegalStateException("Private diagnostic directory unavailable")
                Files.deleteIfExists(file(directory).toPath())
                Files.deleteIfExists(temporary(directory).toPath())
                Session(this, token, directory)
            } catch (_: Exception) {
                unavailable()
                Session(this, null) // Failed reset must never overwrite/append to an old record.
            }
        }
    }

    private fun capture(session: Session, engine: VoiceEngine, root: JsonObject) {
        if (!enabled || session.generation == null || engine != VoiceEngine.LIVE ||
            root["type"] != JsonPrimitive("error")) return
        val error = root["error"] as? JsonObject ?: return
        if (error["type"] != JsonPrimitive("invalid_request_error") &&
            error["code"] != JsonPrimitive("invalid_request_error")) return
        val directory = session.directory ?: return
        synchronized(LOCK) {
            if (session.generation != generation || session.attempted) return
            session.attempted = true // First matching error only, including a failed write.
            try {
                val record = buildJsonObject {
                    put("message", boundedString(error["message"] as? JsonPrimitive, MAX_MESSAGE_CHARS))
                    put("param", boundedString(error["param"] as? JsonPrimitive, MAX_PARAM_CHARS))
                }
                val bytes = json.encodeToString(JsonObject.serializer(), record).toByteArray(Charsets.UTF_8)
                require(bytes.size <= MAX_RECORD_BYTES)
                val pending = temporary(directory).toPath()
                // Both directory and final record are app-private; explicitly restrict the file too.
                Files.createFile(pending,
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(setOf(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                    )))
                Files.newOutputStream(pending).use { it.write(bytes) }
                Files.move(pending, file(directory).toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                // No exception messages/causes: these may contain paths or captured provider text.
                try { Files.deleteIfExists(temporary(directory).toPath()) } catch (_: Exception) { /* Best effort only. */ }
                unavailable()
            }
        }
    }

    private fun boundedString(value: JsonPrimitive?, limit: Int): JsonElement {
        if (value?.isString != true) return JsonNull
        val text = value.content
        var end = minOf(text.length, limit)
        if (end < text.length && end > 0 && Character.isHighSurrogate(text[end - 1]) &&
            Character.isLowSurrogate(text[end])) end--
        return JsonPrimitive(text.substring(0, end))
    }

    private fun file(directory: File) = File(directory, FILE_NAME)
    private fun temporary(directory: File) = File(directory, TEMP_NAME)
    private fun unavailable() {
        // Diagnostic infrastructure must not replace the provider/media failure either.
        try { reportUnavailable() } catch (_: Exception) { /* Evidence remains optional. */ }
    }

    companion object {
        internal const val FILE_NAME = "voice-live-rejection.json"
        private const val TEMP_NAME = ".voice-live-rejection.tmp"
        internal const val MAX_MESSAGE_CHARS = 4096
        internal const val MAX_PARAM_CHARS = 512
        internal const val MAX_RECORD_BYTES = 32 * 1024
        private val LOCK = Any()
        private var generation = 0L
    }
}

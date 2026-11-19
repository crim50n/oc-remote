package dev.minios.ocremote.data.api

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

internal data class GenerationAsset(val file: File, val mime: String, val name: String) {
    val bytes: Long get() = file.length()
}

/** Android-managed private cache. Individual assets are still bounded for safe decoding.
 * Only opaque local filenames are used, never provider filenames or URLs. */
@Singleton
class GenerationFiles @Inject constructor(@ApplicationContext private val context: Context) {
    private val cache = GenerationCache(File(context.cacheDir, "workspace/generation"))
    internal fun owner(): GenerationCache.Owner = cache.owner()

    internal suspend fun import(owner: GenerationCache.Owner, uri: Uri, imageOnly: Boolean): GenerationAsset {
        var owned: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val mime = resolver.getType(uri)?.take(256) ?: "application/octet-stream"
                val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0)?.take(256) else null
                } ?: "attachment"
                val file = owner.create().also { owned = it }
                resolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { copyGenerationBytes(input, it, GENERATION_FILE_LIMIT) }
                } ?: error("Cannot open attachment")
                if (imageOnly) validateImage(file, mime)
                coroutineContext.ensureActive()
                GenerationAsset(owner.finish(file).also { owned = it }, mime, name)
            }
        } catch (e: Exception) { owned?.let(owner::release); throw e }
    }

    internal suspend fun encode(asset: GenerationAsset): GenerationFile = withContext(Dispatchers.IO) {
        val output = ByteArrayOutputStream()
        asset.file.inputStream().use { copyGenerationBytes(it, output, GENERATION_FILE_LIMIT) }
        GenerationFile(Base64.getEncoder().encodeToString(output.toByteArray()), asset.mime, asset.name)
    }

    internal suspend fun cache(owner: GenerationCache.Owner, images: List<GenerationImage>): List<GenerationAsset> {
        val owned = mutableListOf<File>()
        try {
            return withContext(Dispatchers.IO) {
                val result = mutableListOf<GenerationAsset>()
                var total = 0L
                for (image in images) {
                    val file = owner.create().also { owned += it }
                    file.outputStream().use { decodeGenerationBase64(image.data, it) }
                    total += file.length()
                    require(total <= GENERATION_TOTAL_LIMIT)
                    validateImage(file, image.mime)
                    val extension = when (image.mime) {
                        "image/png" -> "png"
                        "image/jpeg" -> "jpg"
                        "image/webp" -> "webp"
                        "image/gif" -> "gif"
                        else -> error("Unsupported image")
                    }
                    val completed = owner.finish(file)
                    owned[owned.lastIndex] = completed
                    result += GenerationAsset(completed, image.mime, "generated-${result.size + 1}.$extension")
                }
                coroutineContext.ensureActive()
                result
            }
        } catch (e: Exception) { owned.forEach(owner::release); throw e }
    }

    internal suspend fun save(snapshot: GenerationExport, destination: Uri) = withContext(Dispatchers.IO) {
        writeGenerationExport(snapshot,
            openDestination = { context.contentResolver.openOutputStream(destination, "wt") ?: error("Cannot open destination") },
            cleanup = {
                try { android.provider.DocumentsContract.deleteDocument(context.contentResolver, destination) }
                catch (cleanup: Exception) {
                    dev.minios.ocremote.logging.AppLogger.d("GenerationFiles", "Partial document cleanup unavailable: ${cleanup.javaClass.simpleName}")
                }
            })
    }

    private fun validateImage(file: File, mime: String) {
        require(mime in setOf("image/png", "image/jpeg", "image/webp", "image/gif"))
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        require(options.outWidth in 1..16384 && options.outHeight in 1..16384)
        require(options.outWidth.toLong() * options.outHeight <= 64L * 1024 * 1024)
        require(options.outMimeType == mime)
    }
}

internal const val GENERATION_TEXT_EXPORT_LIMIT = 4 * 1024 * 1024
internal const val GENERATION_COPY_LIMIT = 64 * 1024

internal sealed class GenerationExport : Closeable {
    abstract val mime: String
    abstract val name: String
    class Image(val asset: GenerationAsset, private val pin: Closeable) : GenerationExport() {
        override val mime = asset.mime
        override val name = asset.name
        override fun close() = pin.close()
    }
    class Text(val text: String) : GenerationExport() {
        init { require(text.length <= 1024 * 1024 && text.toByteArray(Charsets.UTF_8).size <= GENERATION_TEXT_EXPORT_LIMIT) }
        override val mime = "text/plain"
        override val name = "generated-text.txt"
        override fun close() = Unit
    }
}

/** Source acquisition/size checks precede any destructive destination open. */
internal suspend fun writeGenerationExport(snapshot: GenerationExport, openDestination: () -> OutputStream, cleanup: () -> Unit = {}) {
    val limit: Int
    val source = when (snapshot) {
        is GenerationExport.Image -> {
            limit = GENERATION_FILE_LIMIT
            require(snapshot.asset.file.isFile && snapshot.asset.file.length() <= limit)
            snapshot.asset.file.inputStream().also {
                try { require(it.channel.size() <= limit) } catch (e: Exception) { it.close(); throw e }
            }
        }
        is GenerationExport.Text -> {
            limit = GENERATION_TEXT_EXPORT_LIMIT
            val bytes = snapshot.text.toByteArray(Charsets.UTF_8)
            require(bytes.size <= limit)
            ByteArrayInputStream(bytes)
        }
    }
    source.use { input ->
        coroutineContext.ensureActive()
        var opened = false
        try {
            val destination = openDestination()
            opened = true
            destination.use { copyGenerationBytes(input, it, limit) }
        } catch (e: Exception) { if (opened) cleanup(); throw e }
    }
}

internal fun generationCopyText(text: String): String {
    require(text.length <= GENERATION_COPY_LIMIT && text.toByteArray(Charsets.UTF_8).size <= GENERATION_COPY_LIMIT)
    return text
}

internal suspend fun copyGenerationBytes(input: InputStream, output: OutputStream, limit: Int) {
    val buffer = ByteArray(16_384)
    var total = 0
    while (true) {
        coroutineContext.ensureActive()
        val count = input.read(buffer, 0, minOf(buffer.size, limit - total + 1))
        if (count < 0) return
        total += count
        require(total <= limit) { "Generation attachment exceeds byte limit" }
        output.write(buffer, 0, count)
    }
}

internal suspend fun decodeGenerationBase64(data: String, output: OutputStream) {
    require(data.length <= ((GENERATION_FILE_LIMIT + 2) / 3) * 4 && data.length % 4 == 0)
    var offset = 0
    var total = 0
    while (offset < data.length) {
        coroutineContext.ensureActive()
        val end = minOf(offset + 8192, data.length)
        val chunk = data.substring(offset, end)
        require(end == data.length || '=' !in chunk)
        val bytes = Base64.getDecoder().decode(chunk)
        total += bytes.size
        require(total <= GENERATION_FILE_LIMIT)
        output.write(bytes)
        offset = end
    }
}

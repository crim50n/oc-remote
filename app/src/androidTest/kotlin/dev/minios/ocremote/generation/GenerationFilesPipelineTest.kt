package dev.minios.ocremote.generation

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.api.GENERATION_COPY_LIMIT
import dev.minios.ocremote.data.api.GENERATION_FILE_LIMIT
import dev.minios.ocremote.data.api.GenerationAsset
import dev.minios.ocremote.data.api.GenerationCache
import dev.minios.ocremote.data.api.GenerationExport
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.GenerationImage
import dev.minios.ocremote.data.api.generationCopyText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import java.util.UUID

/** Local Android Bitmap/ContentResolver/FD coverage. No model, account or HTTP fixture is used. */
@RunWith(AndroidJUnit4::class)
class GenerationFilesPipelineTest {
    @Test
    fun pngAndJpegImportEncodeCacheAndSavePreserveExactBytes() = runBlocking {
        Fixture().use { fixture ->
            for (format in FORMATS) {
                val source = fixture.image(format)
                val expected = source.readBytes()
                val uri = fixture.uri(source)
                assertEquals(format.mime, fixture.context.contentResolver.getType(uri))
                val owner = fixture.owner()
                val imported = fixture.files.import(owner, uri, imageOnly = true)
                assertEquals(source.name, imported.name)
                assertEquals(format.mime, imported.mime)
                fixture.assertAsset(expected, imported)

                val encoded = fixture.files.encode(imported)
                assertEquals(imported.name, encoded.name)
                assertEquals(format.mime, encoded.mime)
                assertArrayEquals(expected, Base64.getDecoder().decode(encoded.data))
                val cachedOwner = fixture.owner()
                val cached = fixture.files.cache(cachedOwner, listOf(
                    GenerationImage("image", encoded.data, encoded.mime, "../../untrusted.${format.extension}"),
                )).single()
                assertEquals("generated-1.${format.extension}", cached.name)
                fixture.assertAsset(expected, cached)
                // This is also the URI used by the app's Share path, resolved by its actual FileProvider.
                assertArrayEquals(expected, fixture.read(fixture.uri(cached.file)))

                val destination = fixture.document(ByteArray(expected.size + 137) { 0x5a })
                GenerationExport.Image(cached, cachedOwner.pin(cached.file)).use { snapshot ->
                    fixture.files.save(snapshot, destination)
                }
                assertArrayEquals(expected, fixture.read(destination))
                assertEquals(1, fixture.stats(destination).getInt("writes"))
                assertEquals(expected.size.toLong(), fixture.stats(destination).getLong("bytes"))
                fixture.assertNoParts()
            }
        }
    }

    @Test
    fun oversizedAndMalformedImageImportsLeaveNoPublishedOrPartialCacheFiles() = runBlocking {
        Fixture().use { fixture ->
            val png = fixture.image(FORMATS.first())
            val malformed = File(fixture.root, "malformed.png").apply { writeText("not an image\u0000🙂") }
            val empty = File(fixture.root, "empty.png").apply { writeBytes(byteArrayOf()) }
            val wrongMime = File(fixture.root, "png-disguised-as.jpeg").apply { writeBytes(png.readBytes()) }
            val tooWide = fixture.image(FORMATS.first(), width = 16_385, height = 1)
            val tooManyBytes = File(fixture.root, "oversized.png").apply {
                writeBytes(png.readBytes())
                RandomAccessFile(this, "rw").use { it.setLength(GENERATION_FILE_LIMIT.toLong() + 1) }
            }
            val owner = fixture.owner()
            val existing = fixture.files.import(owner, fixture.uri(png), imageOnly = true)
            val before = fixture.cacheEntries()
            for (source in listOf(malformed, empty, wrongMime, tooWide, tooManyBytes)) {
                expectRejected(source.name) {
                    fixture.files.import(owner, fixture.uri(source), imageOnly = true)
                }
                assertEquals("Rejected ${source.name} must not publish or leak a .part", before, fixture.cacheEntries())
                fixture.assertAsset(png.readBytes(), existing)
            }
            // The same owner remains usable after every failed import.
            fixture.assertAsset(png.readBytes(), fixture.files.import(owner, fixture.uri(png), imageOnly = true))
        }
    }

    @Test
    fun invalidGeneratedImageCacheRejectsAndroidBoundsAndMimeBeforePublishing() = runBlocking {
        Fixture().use { fixture ->
            val png = fixture.image(FORMATS.first()).readBytes()
            val tooWide = fixture.image(FORMATS.first(), width = 16_385, height = 1).readBytes()
            val owner = fixture.owner()
            val before = fixture.cacheEntries()
            val invalid = listOf(
                GenerationImage("image", Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)), "image/png"),
                GenerationImage("image", Base64.getEncoder().encodeToString(png), "image/jpeg"),
                GenerationImage("image", Base64.getEncoder().encodeToString(tooWide), "image/png"),
            )
            for (image in invalid) {
                expectRejected("invalid generated image") { fixture.files.cache(owner, listOf(image)) }
                assertEquals(before, fixture.cacheEntries())
            }
            fixture.assertAsset(png, fixture.files.cache(owner, listOf(
                GenerationImage("image", Base64.getEncoder().encodeToString(png), "image/png"),
            )).single())
            fixture.assertNoParts()
        }
    }

    @Test
    fun completeUnicodeTextLargerThanClipboardLimitExportsWithoutTruncation() = runBlocking {
        Fixture().use { fixture ->
            val text = "Начало\u0000\n" + "🙂漢字 café e\u0301\r\n".repeat(12_000) + "\nКонец 🚀"
            val expected = text.toByteArray(Charsets.UTF_8)
            assertTrue(text.length > GENERATION_COPY_LIMIT)
            assertTrue(expected.size > 64 * 1024)
            expectRejected("clipboard-sized export shortcut") { generationCopyText(text) }
            val destination = fixture.document()
            GenerationExport.Text(text).use { fixture.files.save(it, destination) }
            val actual = fixture.read(destination)
            assertArrayEquals(expected, actual)
            assertEquals(text, actual.toString(Charsets.UTF_8))
            assertEquals(expected.size.toLong(), fixture.stats(destination).getLong("bytes"))
            assertEquals(1, fixture.stats(destination).getInt("writes"))
        }
    }

    @Test
    fun missingAndOversizedImageSourcesFailBeforeProviderOpensExistingDestination() = runBlocking {
        Fixture().use { fixture ->
            val source = fixture.image(FORMATS.first())
            val owner = fixture.owner()
            val asset = fixture.files.import(owner, fixture.uri(source), imageOnly = true)
            val original = "Existing document: сохранить 🙂\u0000\n".toByteArray(Charsets.UTF_8)
            val destination = fixture.document(original)
            GenerationExport.Image(asset, owner.pin(asset.file)).use { snapshot ->
                assertTrue(asset.file.delete())
                expectRejected("missing source") { fixture.files.save(snapshot, destination) }
                assertEquals(0, fixture.stats(destination).getInt("writes"))
                assertTrue(fixture.stats(destination).getBoolean("exists"))
                assertArrayEquals(original, fixture.read(destination))

                RandomAccessFile(asset.file, "rw").use { it.setLength(GENERATION_FILE_LIMIT.toLong() + 1) }
                expectRejected("oversized source") { fixture.files.save(snapshot, destination) }
                assertEquals(0, fixture.stats(destination).getInt("writes"))
                assertTrue(fixture.stats(destination).getBoolean("exists"))
                assertArrayEquals(original, fixture.read(destination))
            }
        }
    }

    @Test
    fun exportAndSharePinsSurviveOwnerCleanupAndPruningWithoutDeletingOtherOwners() = runBlocking {
        Fixture().use { fixture ->
            val png = fixture.image(FORMATS.first())
            val jpeg = fixture.image(FORMATS.last())
            val owner = fixture.owner()
            val otherFiles = GenerationFiles(fixture.context)
            val otherOwner = fixture.owner(otherFiles)
            val exporting = fixture.files.import(owner, fixture.uri(png), imageOnly = true)
            val shared = fixture.files.import(owner, fixture.uri(jpeg), imageOnly = true)
            val abandoned = fixture.files.import(owner, fixture.uri(png), imageOnly = true)
            val other = otherFiles.import(otherOwner, fixture.uri(jpeg), imageOnly = true)
            val partial = owner.create().apply { writeText("unfinished import") }
            val otherPartial = otherOwner.create().apply {
                writeText("another owner's unfinished import")
                assertTrue(setLastModified(1L))
            }
            owner.retainForSharing(shared.file)
            listOf(exporting, shared, abandoned, other).forEach { assertTrue(it.file.setLastModified(1L)) }

            GenerationExport.Image(exporting, owner.pin(exporting.file)).use { snapshot ->
                // Replacement releases the owner's reference; the pending export has its own lease.
                owner.release(exporting.file)
                owner.close()
                owner.close()
                assertFalse("Only this owner's unfinished work is deleted on close", partial.exists())
                assertTrue(other.file.isFile)
                assertTrue(otherPartial.isFile)
                // Production keeps completed cache copies until storage pressure. Leave space for
                // the existing partial reservation, one new slot and exactly the protected assets.
                fixture.applyCachePressure(exporting.bytes + shared.bytes + other.bytes)
                assertFalse("Unpinned old completed files must actually be pruned", abandoned.file.exists())
                fixture.assertAsset(png.readBytes(), exporting)
                fixture.assertAsset(jpeg.readBytes(), shared)
                fixture.assertAsset(jpeg.readBytes(), other)
                assertEquals("another owner's unfinished import", otherPartial.readText())

                val destination = fixture.document()
                fixture.files.save(snapshot, destination)
                assertArrayEquals(png.readBytes(), fixture.read(destination))
                assertArrayEquals(jpeg.readBytes(), fixture.read(fixture.uri(shared.file)))
                snapshot.close() // close() is idempotent, including the use{} close below.
            }
            fixture.applyCachePressure(shared.bytes + other.bytes)
            assertFalse("Released export lease must no longer prevent old-file pruning", exporting.file.exists())
            fixture.assertAsset(jpeg.readBytes(), shared)
            fixture.assertAsset(jpeg.readBytes(), other)
            assertTrue(otherPartial.isFile)
            otherOwner.release(otherPartial)
            assertFalse(otherPartial.exists())
            fixture.assertNoParts()
        }
    }

    private suspend fun expectRejected(description: String, action: suspend () -> Unit) {
        try {
            action()
            fail("Accepted $description")
        } catch (_: IllegalArgumentException) {
            // Assert the validation failure type, not a provider, codec or permission exception.
        }
    }

    private data class ImageFormat(val format: Bitmap.CompressFormat, val mime: String, val extension: String)

    private class Fixture : Closeable {
        private val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(target.cacheDir, "workspace/generation-pipeline-${UUID.randomUUID()}").apply {
            check(mkdirs())
        }
        // Isolate only disk storage; ContentResolver/package identity remain the real target app's.
        val context: Context = object : ContextWrapper(target) {
            override fun getCacheDir(): File = root
        }
        val files = GenerationFiles(context)
        private val owners = mutableListOf<GenerationCache.Owner>()
        private val documents = mutableListOf<Uri>()
        private val cacheDirectory = File(root, "workspace/generation")

        fun owner(files: GenerationFiles = this.files): GenerationCache.Owner = files.owner().also { owners += it }

        fun applyCachePressure(protectedBytes: Long) {
            val limit = 2L * GENERATION_FILE_LIMIT + protectedBytes
            GenerationCache(cacheDirectory, limit = limit).owner().use { it.create() }
        }

        fun image(format: ImageFormat, width: Int = 257, height: Int = 193): File {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val pixels = IntArray(width * height) { index ->
                    val value = index * 1_664_525 + 1_013_904_223
                    0xff000000.toInt() or (value and 0x00ffffff)
                }
                bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
                val bytes = ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(format.format, 93, output))
                    output.toByteArray()
                }
                val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                try {
                    assertEquals(width, decoded.width)
                    assertEquals(height, decoded.height)
                } finally {
                    decoded.recycle()
                }
                return File(root, "fixture-${UUID.randomUUID()}.${format.extension}").apply { writeBytes(bytes) }
            } finally {
                bitmap.recycle()
            }
        }

        fun uri(file: File): Uri = FileProvider.getUriForFile(
            target, "${BuildConfig.APPLICATION_ID}.fileprovider", file,
        ).also {
            assertEquals("content", it.scheme)
            assertEquals("${BuildConfig.APPLICATION_ID}.fileprovider", it.authority)
        }

        fun document(seed: ByteArray = byteArrayOf()): Uri {
            val token = UUID.randomUUID().toString()
            val uri = Uri.parse("content://${GenerationDocumentProvider.AUTHORITY}/$token")
            checkNotNull(context.contentResolver.call(uri, "create", token, Bundle().apply {
                putByteArray("seed", seed)
            }))
            documents += uri
            assertEquals(0, stats(uri).getInt("writes"))
            return uri
        }

        fun stats(uri: Uri): Bundle = checkNotNull(context.contentResolver.call(uri, "stats", uri.lastPathSegment, null))

        fun read(uri: Uri): ByteArray = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }

        fun cacheEntries(): Set<String> = cacheDirectory.listFiles().orEmpty().map { it.name }.toSet()

        fun assertNoParts() {
            assertTrue("Unfinished cache files: ${cacheEntries()}", cacheEntries().none { it.endsWith(".part") })
        }

        fun assertAsset(expected: ByteArray, asset: GenerationAsset) {
            assertEquals(cacheDirectory.canonicalFile, asset.file.parentFile!!.canonicalFile)
            assertTrue(asset.file.name.startsWith("generation-"))
            assertTrue(asset.file.name.endsWith(".bin"))
            assertEquals(expected.size.toLong(), asset.bytes)
            assertArrayEquals(expected, asset.file.readBytes())
        }

        override fun close() {
            try {
                documents.forEach { uri ->
                    checkNotNull(context.contentResolver.call(uri, "remove", uri.lastPathSegment, null))
                }
            } finally {
                owners.asReversed().forEach { it.close() }
                check(root.deleteRecursively()) { "Cannot remove isolated generation fixture" }
            }
        }
    }

    private companion object {
        val FORMATS = listOf(
            ImageFormat(Bitmap.CompressFormat.PNG, "image/png", "png"),
            ImageFormat(Bitmap.CompressFormat.JPEG, "image/jpeg", "jpg"),
        )
    }
}

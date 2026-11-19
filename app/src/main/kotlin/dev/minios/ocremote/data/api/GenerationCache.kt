package dev.minios.ocremote.data.api

import java.io.Closeable
import java.io.File

/** Shared by cache root, including independently constructed GenerationFiles instances. */
internal class GenerationCache(
    directory: File,
    // Android cacheDir is the storage budget. An explicit limit is only for test fixtures.
    private val limit: Long = Long.MAX_VALUE,
    private val slot: Long = GENERATION_FILE_LIMIT.toLong(),
    private val now: () -> Long = System::currentTimeMillis,
    private val freeReserveBytes: Long = 256L * 1024 * 1024,
) {
    private val directory = directory.canonicalFile
    init { require(limit > 0 && slot > 0 && freeReserveBytes >= 0) }
    private class State {
        val pins = mutableMapOf<File, Int>()
        val reservations = mutableMapOf<File, Long>()
        val sharedUntil = mutableMapOf<File, Long>()
    }
    private val state = synchronized(states) { states.getOrPut(directory.canonicalPath) { State() } }

    inner class Owner internal constructor() : Closeable {
        private val files = mutableSetOf<File>()
        private var closed = false

        fun create(): File = synchronized(state) {
            check(!closed)
            check(directory.isDirectory || directory.mkdirs())
            prune(slot)
            File.createTempFile("generation-", ".part", directory).also {
                files += it
                state.pins[it] = 1
                state.reservations[it] = slot
            }
        }

        fun finish(file: File): File = synchronized(state) {
            check(!closed && file in files && file in state.reservations)
            check(file.length() <= state.reservations.getValue(file))
            val target = File(directory, file.name.removeSuffix(".part") + ".bin")
            check(file.renameTo(target))
            state.reservations.remove(file)
            state.pins[target] = state.pins.remove(file)!!
            files.remove(file)
            files += target
            target
        }

        fun release(file: File) = synchronized(state) {
            if (files.remove(file)) {
                unpin(file)
                if (state.reservations.remove(file) != null) file.delete()
            }
        }

        fun pin(file: File): Closeable = synchronized(state) {
            check(!closed && file in files && file !in state.reservations && file.isFile)
            state.pins[file] = state.pins.getValue(file) + 1
            var released = false
            Closeable { synchronized(state) { if (!released) { released = true; unpin(file) } } }
        }

        fun retainForSharing(file: File) = synchronized(state) {
            check(!closed && file in files && file.isFile)
            state.sharedUntil[file] = now() + RETENTION_MS
        }

        override fun close() = synchronized(state) {
            if (!closed) {
                files.toList().forEach(::release)
                closed = true
            }
        }
    }

    fun owner(): Owner = Owner()

    private fun unpin(file: File) {
        val count = state.pins.getValue(file)
        if (count == 1) state.pins.remove(file) else state.pins[file] = count - 1
    }

    private fun prune(required: Long) {
        val time = now()
        state.sharedUntil.entries.removeAll { it.value <= time }
        val entries = directory.listFiles().orEmpty().filter { it.name.startsWith("generation-") }
            .sortedBy(File::lastModified)
        var used = entries.sumOf { state.reservations[it] ?: it.length() }
        for (file in entries) {
            if (file in state.pins || file in state.sharedUntil) continue
            // Do not expire completed cache copies after an arbitrary 24-hour age.
            // Android's Clear cache and low-space reclamation own their lifecycle.
            if (used > limit - required || !hasDiskReserve(required)) {
                val size = state.reservations[file] ?: file.length()
                if (file.delete()) used -= size
            }
        }
        check(used <= limit - required && hasDiskReserve(required)) {
            "Generation cache has insufficient device free space or all files are pinned"
        }
    }

    /** Outstanding reservations for pinned/in-flight files must not overcommit device space. */
    private fun hasDiskReserve(required: Long): Boolean {
        val free = directory.usableSpace - freeReserveBytes
        if (free < required) return false
        val outstanding = state.reservations.entries.sumOf { (file, size) ->
            (size - file.length()).coerceAtLeast(0)
        }
        return free - required >= outstanding
    }

    private companion object {
        const val RETENTION_MS = 24 * 60 * 60 * 1000L
        val states = mutableMapOf<String, State>()
    }
}

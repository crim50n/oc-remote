package dev.minios.ocremote.data.repository

import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Only the owned provider's exact writable edit descriptors participate. Not a remote lock. */
internal class EditWriteHandles {
    data class Version(val active: Int = 0, val generation: Long = 0,
        val saveFailed: Boolean = false, val failureGeneration: Long = 0)
    private val versions = mutableMapOf<String, Version>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    @Synchronized fun version(id: String): Version = versions[id] ?: Version()
    class Lease internal constructor(private val release: (Boolean) -> Unit) : Closeable {
        private val closed = AtomicBoolean()
        override fun close() = finish(false)
        fun closeWithError() = finish(true)
        private fun finish(failed: Boolean) {
            if (closed.compareAndSet(false, true)) release(failed)
        }
    }

    fun begin(id: String): Lease {
        val opened = synchronized(this) {
            val old = version(id)
            (old.generation + 1).also { versions[id] = old.copy(active = old.active + 1, generation = it) }
        }
        return Lease { failed ->
            synchronized(this) {
                val old = version(id)
                val generation = old.generation + 1
                versions[id] = Version((old.active - 1).coerceAtLeast(0), generation,
                    saveFailed = failed || (old.saveFailed && opened <= old.failureGeneration),
                    failureGeneration = if (failed) generation else old.failureGeneration)
            }
            listeners.forEach { it(id) }
        }
    }

    @Synchronized fun restoreFailure(id: String) {
        val old = version(id)
        if (!old.saveFailed) versions[id] = old.copy(saveFailed = true, generation = old.generation + 1)
    }

    @Synchronized fun clearFailureForExplicitRetry(id: String): Boolean {
        val old = version(id)
        if (old.active != 0) return false
        versions[id] = old.copy(saveFailed = false, generation = old.generation + 1)
        return true
    }

    @Synchronized fun <T> ifStable(id: String, captured: Version, action: () -> T): T? {
        val current = version(id)
        return if (captured.active == 0 && current.active == 0 && !current.saveFailed &&
            current.generation == captured.generation) action() else null
    }

    fun onClose(listener: (String) -> Unit): Closeable {
        listeners += listener
        return Closeable { listeners -= listener }
    }

    companion object { val shared = EditWriteHandles() }
}

internal data class StableEditSnapshot(val id: String, val file: File, val hash: String, val version: EditWriteHandles.Version)

/** Reject an open writer or any save crossing the copy. An empty, closed file is still valid. */
internal class StableEditSnapshots(
    private val handles: EditWriteHandles,
    private val copy: (File, File) -> Unit = { source, target -> source.copyTo(target) },
) {
    fun capture(id: String, source: File, target: File): StableEditSnapshot? {
        val version = handles.version(id)
        if (version.active != 0 || version.saveFailed || !source.isFile) return null
        var retained = false
        try {
            copy(source, target)
            val hash = ExternalEditStore.hash(target)
            if (ExternalEditStore.hash(source) != hash) return null
            return handles.ifStable(id, version) {
                retained = true
                StableEditSnapshot(id, target, hash, version)
            }
        } finally { if (!retained) target.delete() }
    }

    fun <T> admit(snapshot: StableEditSnapshot, action: () -> T): T? =
        handles.ifStable(snapshot.id, snapshot.version, action)
}

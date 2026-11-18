package dev.minios.ocremote.data.voice

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Bounded PCM ownership with cancellable producer backpressure, including partially written chunks. */
internal class VoicePlaybackBuffer(
    private val maxBytes: Int = 1024 * 1024,
    private val maxChunks: Int = 64,
) : AutoCloseable {
    internal class Chunk(val bytes: ByteArray, val item: String?, val index: Int, val epoch: Long,
        val response: String? = null) {
        internal var remaining = bytes.size
    }
    private val lock = Any()
    private val revision = MutableStateFlow(0L)
    private val queue = ArrayDeque<Chunk>()
    private val owned = linkedSetOf<Chunk>()
    private var epoch = 0L
    private var closed = false
    private var bytes = 0
    internal val pendingBytes get() = synchronized(lock) { bytes }
    internal fun pendingItems() = synchronized(lock) {
        owned.mapNotNull { chunk -> chunk.item?.let { VoicePlaybackItem(chunk.response, it, chunk.index) } }.distinct()
    }

    init { require(maxBytes > 0 && maxChunks > 0) }

    /** Production socket dispatch must never wait for playback capacity. */
    fun tryEnqueue(data: ByteArray, item: String?, index: Int, response: String?, current: () -> Boolean): Boolean =
        synchronized(lock) {
            require(data.size <= maxBytes && data.size % 2 == 0)
            if (closed || !current()) return@synchronized false
            if (data.isEmpty()) return@synchronized true
            if (bytes + data.size > maxBytes || owned.size >= maxChunks) return@synchronized false
            val chunk = Chunk(data, item, index, epoch, response)
            queue.addLast(chunk)
            owned += chunk
            bytes += data.size
            revision.value++
            true
        }

    suspend fun enqueue(data: ByteArray, item: String?, index: Int, current: () -> Boolean): Boolean {
        require(data.size <= maxBytes && data.size % 2 == 0)
        if (data.isEmpty()) return true
        val generation = synchronized(lock) { epoch }
        while (true) {
            currentCoroutineContext().ensureActive()
            val observed = synchronized(lock) {
                if (closed || epoch != generation || !current()) return false
                if (bytes + data.size <= maxBytes && owned.size < maxChunks) {
                    val chunk = Chunk(data, item, index, epoch)
                    queue.addLast(chunk)
                    owned += chunk
                    bytes += data.size
                    revision.value++
                    return true
                }
                revision.value
            }
            revision.first { it != observed }
        }
    }

    suspend fun receive(): Chunk? {
        while (true) {
            currentCoroutineContext().ensureActive()
            val observed = synchronized(lock) {
                if (closed) return null
                if (queue.isNotEmpty()) return queue.removeFirst()
                revision.value
            }
            revision.first { it != observed }
        }
    }

    fun isCurrent(chunk: Chunk) = synchronized(lock) { !closed && chunk.epoch == epoch && chunk in owned }

    /** Credit only actual writes, not a dequeue or a zero-byte hardware write. */
    fun consumed(chunk: Chunk, count: Int) = synchronized(lock) {
        if (chunk.epoch != epoch || chunk !in owned) return@synchronized
        require(count in 0..chunk.remaining && count % 2 == 0)
        chunk.remaining -= count
        bytes -= count
        if (chunk.remaining == 0) owned -= chunk
        if (count > 0) revision.value++
    }

    fun interrupt() = synchronized(lock) { reset() }

    private fun reset() {
        epoch++
        queue.clear()
        owned.clear()
        bytes = 0
        revision.value++
    }

    override fun close() = synchronized(lock) {
        closed = true
        reset()
    }
}

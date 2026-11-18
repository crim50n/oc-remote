package dev.minios.ocremote.data.voice

/** Caller holds the audio write/flush lock. Durations are capped by written AND actually played frames. */
internal class VoicePlaybackTimeline {
    private data class Boundary(val item: VoicePlaybackItem, val start: Long, var end: Long)
    private val boundaries = ArrayDeque<Boundary>()
    private var submitted = 0L

    fun written(item: VoicePlaybackItem?, frames: Int, head: Long) {
        require(frames >= 0)
        if (item != null && boundaries.lastOrNull()?.item != item)
            boundaries.addLast(Boundary(item, submitted, submitted))
        submitted += frames
        if (item != null) boundaries.lastOrNull()?.end = submitted
        while (boundaries.size > 1 && boundaries.elementAt(1).start <= head) boundaries.removeFirst()
    }

    fun snapshot(pending: List<VoicePlaybackItem>, head: Long): VoicePlaybackDrain {
        fun cut(item: VoicePlaybackItem): VoicePlaybackCut {
            val boundary = boundaries.lastOrNull { it.item == item }
            val frames = boundary?.let { (minOf(head, it.end) - it.start).coerceAtLeast(0) } ?: 0
            return VoicePlaybackCut(item, frames * 1000 / 24000)
        }
        val cuts = (pending + boundaries.filter { head < it.end }.map { it.item }).distinct().map(::cut)
        val heard = boundaries.lastOrNull { it.start <= head }?.item?.let(::cut)
        return VoicePlaybackDrain(cuts, heard)
    }

    fun clear() { boundaries.clear(); submitted = 0 }
}

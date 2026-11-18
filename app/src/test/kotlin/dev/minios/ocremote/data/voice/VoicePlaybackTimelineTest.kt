package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test

class VoicePlaybackTimelineTest {
    @Test fun drainTruncatesAtHeardPositionNotQueuedOrSubmittedAudio() {
        val timeline = VoicePlaybackTimeline()
        val first = VoicePlaybackItem("response-1", "item-1", 0)
        val second = VoicePlaybackItem("response-2", "item-2", 1)
        timeline.written(first, 24_000, 12_000)
        val drain = timeline.snapshot(listOf(first, second), 12_000)
        assertEquals(listOf(VoicePlaybackCut(first, 500), VoicePlaybackCut(second, 0)), drain.cuts)
        assertEquals(VoicePlaybackCut(first, 500), drain.heard)
    }

    @Test fun partialAndZeroWritesHaveCorrectFrameCreditAndContentIdentity() {
        val timeline = VoicePlaybackTimeline()
        val item = VoicePlaybackItem("response", "item", 2)
        timeline.written(item, 0, 0)
        timeline.written(item, 4800, 2400)
        timeline.written(item, 0, 2400)
        assertEquals(100L, timeline.snapshot(listOf(item), 2400).cuts.single().milliseconds)
        assertEquals(200L, timeline.snapshot(listOf(item), 24_000).cuts.single().milliseconds)
        timeline.clear()
        assertEquals(0L, timeline.snapshot(listOf(item), 0).cuts.single().milliseconds)
    }

    @Test fun finishedHeardItemIsNotDiscardedAgainWhenAnotherResponseIsBuffered() {
        val timeline = VoicePlaybackTimeline()
        val heard = VoicePlaybackItem("old", "heard", 0)
        val pending = VoicePlaybackItem("new", "pending", 0)
        timeline.written(heard, 24_000, 24_000)
        val drain = timeline.snapshot(listOf(pending), 24_000)
        assertEquals(listOf(VoicePlaybackCut(pending, 0)), drain.cuts)
        assertEquals(VoicePlaybackCut(heard, 1000), drain.heard)
    }
}

package com.gromozeka.server

import com.gromozeka.domain.service.RealtimeTranscriptionEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionTranscriptEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RealtimeTranscriptTimelineTest {
    @Test
    fun `partial text is visible before commit and final text replaces it`() {
        val timeline = RealtimeTranscriptTimeline("session")
        val partial = assertIs<RealtimeTranscriptionTranscriptEvent>(timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "שלום", false)).single())
        assertEquals(null, partial.sequenceNumber)
        assertFalse(partial.isFinal)
        val committed = assertIs<RealtimeTranscriptionTranscriptEvent>(timeline.accept(RealtimeTranscriptionEvent.Committed("a", null)).single())
        assertEquals(0, committed.sequenceNumber)
        val final = assertIs<RealtimeTranscriptionTranscriptEvent>(timeline.accept(RealtimeTranscriptionEvent.Transcript(
            "a", "שלום world", true, speakerId = "2", language = "he", startMillis = 100, endMillis = 900,
        )).single())
        assertTrue(final.isFinal)
        assertEquals("שלום world", final.text)
        assertEquals("2", final.speakerId)
        assertEquals("he", final.language)
        assertEquals(100L, final.startMillis)
        assertEquals(900L, final.endMillis)
        timeline.requireDrained()
    }

    @Test
    fun `completion order does not change committed turn positions`() {
        val timeline = RealtimeTranscriptTimeline("session")
        timeline.accept(RealtimeTranscriptionEvent.Committed("a", null))
        timeline.accept(RealtimeTranscriptionEvent.Committed("b", "a"))
        val second = assertIs<RealtimeTranscriptionTranscriptEvent>(timeline.accept(RealtimeTranscriptionEvent.Transcript("b", "second", true)).single())
        val first = assertIs<RealtimeTranscriptionTranscriptEvent>(timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "first", true)).single())
        assertEquals(1, second.sequenceNumber)
        assertEquals(0, first.sequenceNumber)
        timeline.requireDrained()
        assertEquals("first second", timeline.completeTranscript())
    }

    @Test
    fun `final received before its commit is held until position is known`() {
        val timeline = RealtimeTranscriptTimeline("session")
        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "original", true)).isEmpty())
        val event = assertIs<RealtimeTranscriptionTranscriptEvent>(timeline.accept(RealtimeTranscriptionEvent.Committed("a", null)).single())
        assertEquals(0, event.sequenceNumber)
        assertTrue(event.isFinal)
        timeline.requireDrained()
    }

    @Test
    fun `committed item requires a final transcript while an empty final remains valid`() {
        val timeline = RealtimeTranscriptTimeline("session")
        timeline.accept(RealtimeTranscriptionEvent.Committed("a", null))

        assertFailsWith<IllegalStateException> { timeline.requireDrained() }
        assertFailsWith<IllegalStateException> { timeline.completeTranscript() }

        timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "", true))
        timeline.requireDrained()
        assertEquals("", timeline.completeTranscript())
    }

    @Test
    fun `complete transcript does not invent spaces between CJK segments`() {
        val timeline = RealtimeTranscriptTimeline("session")
        timeline.accept(RealtimeTranscriptionEvent.Committed("a", null))
        timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "你好。", true))
        timeline.accept(RealtimeTranscriptionEvent.Committed("b", "a"))
        timeline.accept(RealtimeTranscriptionEvent.Transcript("b", "世界。", true))

        assertEquals("你好。世界。", timeline.completeTranscript())
    }

    @Test
    fun `broken predecessor and mutation of a final are explicit errors`() {
        val timeline = RealtimeTranscriptTimeline("session")
        assertFailsWith<IllegalStateException> { timeline.accept(RealtimeTranscriptionEvent.Committed("a", "missing")) }
        timeline.accept(RealtimeTranscriptionEvent.Committed("a", null))
        timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "original", true))
        assertFailsWith<IllegalStateException> { timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "rewritten", false)) }
    }

    @Test
    fun `unfinished original is not silently accepted as complete`() {
        val timeline = RealtimeTranscriptTimeline("session")
        timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "unfinished", false))
        assertFailsWith<IllegalStateException> { timeline.requireDrained() }
    }
}

class LiveAudioTurnDetectorTest {
    @Test
    fun `turn ends after speech followed by silence without any overlapping audio`() {
        val detector = LiveAudioTurnDetector()
        assertFalse(detector.accept(pcm(1_600, 16_000)))
        assertFalse(detector.accept(pcm(12_800, 0)))
        assertTrue(detector.accept(pcm(11_200, 0)))
        assertFalse(detector.accept(pcm(24_000, 0)))
    }

    @Test
    fun `short thinking pauses do not split a phrase and renewed speech resets silence`() {
        val detector = LiveAudioTurnDetector()
        assertFalse(detector.accept(pcm(1_600, 16_000)))
        assertFalse(detector.accept(pcm(16_000, 0)))
        assertFalse(detector.accept(pcm(1_600, 16_000)))
        assertFalse(detector.accept(pcm(16_000, 0)))
        assertTrue(detector.accept(pcm(8_000, 0)))
    }

    @Test
    fun `long monologue has bounded turns`() {
        val detector = LiveAudioTurnDetector(maximumTurnMillis = 1_000)
        repeat(9) { assertFalse(detector.accept(pcm(1_600, 16_000))) }
        assertTrue(detector.accept(pcm(1_600, 16_000)))
        assertFalse(detector.accept(pcm(1_600, 16_000)))
    }

    @Test
    fun `empty frames are harmless and incomplete PCM samples fail`() {
        val detector = LiveAudioTurnDetector()
        assertFalse(detector.accept(ByteArray(0)))
        assertFailsWith<IllegalArgumentException> { detector.accept(byteArrayOf(1)) }
    }

    private fun pcm(samples: Int, amplitude: Int): ByteArray = ByteArray(samples * 2).apply {
        for (index in indices step 2) {
            this[index] = (amplitude shr 8).toByte()
            this[index + 1] = amplitude.toByte()
        }
    }
}

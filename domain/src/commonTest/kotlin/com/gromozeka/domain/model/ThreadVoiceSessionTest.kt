package com.gromozeka.domain.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class ThreadVoiceSessionTest {
    @Test
    fun `session ids are bounded wire identifiers`() {
        ThreadVoiceSession.Id("voice.session:1")
        assertFailsWith<IllegalArgumentException> { ThreadVoiceSession.Id("") }
        assertFailsWith<IllegalArgumentException> { ThreadVoiceSession.Id("voice session") }
    }

    @Test
    fun `only terminal lifecycle states are terminal`() {
        val active = session(ThreadVoiceSession.Status.ACTIVE)
        assertFalse(active.isTerminal)
        assertTrue(session(ThreadVoiceSession.Status.STOPPED).isTerminal)
        assertTrue(session(ThreadVoiceSession.Status.CANCELED).isTerminal)
        assertTrue(
            session(
                ThreadVoiceSession.Status.FAILED,
                ThreadVoiceSession.Failure("provider unavailable", retryable = true),
            ).isTerminal,
        )
    }

    @Test
    fun `final segments validate diarization language and audio range`() {
        ThreadVoiceSession.Segment(
            sessionId = ThreadVoiceSession.Id("session-1"),
            segmentId = "soniox-1",
            sequenceNumber = 0,
            speakerId = "2",
            text = "שלום",
            language = "he",
            startMillis = 100,
            endMillis = 900,
        )
        assertFailsWith<IllegalArgumentException> {
            ThreadVoiceSession.Segment(
                ThreadVoiceSession.Id("session-1"), "soniox-1", 0, "", "text",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ThreadVoiceSession.Segment(
                ThreadVoiceSession.Id("session-1"), "soniox-1", 0, "1", "text",
                startMillis = 900, endMillis = 100,
            )
        }
    }

    @Test
    fun `message id is stable collision-resistant and independent of transcript corrections`() {
        val session = session(ThreadVoiceSession.Status.ACTIVE)
        val segment = ThreadVoiceSession.Segment(
            sessionId = session.id,
            segmentId = "soniox-1",
            sequenceNumber = 0,
            speakerId = "1",
            text = "first draft",
        )

        assertEquals(
            "voice-v1:83c119fa8bedd07387625ac150e52eb8502e6a23e18a83396a5f353e19dff703",
            session.messageIdFor(segment).value,
        )
        assertEquals(session.messageIdFor(segment), session.messageIdFor(segment.copy(text = "corrected", speakerId = "2")))
        assertTrue(session.messageIdFor(segment) != session.messageIdFor(segment.copy(segmentId = "soniox-2")))
        assertTrue(
            session.messageIdFor(segment) !=
                session.copy(conversationId = Conversation.Id("another-conversation")).messageIdFor(segment),
        )
        assertFailsWith<IllegalArgumentException> {
            session.messageIdFor(segment.copy(sessionId = ThreadVoiceSession.Id("another-session")))
        }
    }

    @Test
    fun `failure belongs only to failed state`() {
        assertFailsWith<IllegalArgumentException> {
            session(ThreadVoiceSession.Status.ACTIVE, ThreadVoiceSession.Failure("unexpected", false))
        }
        assertFailsWith<IllegalArgumentException> { session(ThreadVoiceSession.Status.FAILED) }
    }

    private fun session(
        status: ThreadVoiceSession.Status,
        failure: ThreadVoiceSession.Failure? = null,
    ): ThreadVoiceSession {
        val at = Instant.parse("2026-12-20T16:00:00Z")
        return ThreadVoiceSession(
            id = ThreadVoiceSession.Id("session-1"),
            conversationId = Conversation.Id("conversation-1"),
            threadId = Conversation.Thread.Id("thread-1"),
            agentDefinitionId = AgentDefinition.Id("agent-1"),
            ownerUserId = User.Id("user-1"),
            status = status,
            revision = 0,
            createdAt = at,
            updatedAt = at,
            failure = failure,
        )
    }
}

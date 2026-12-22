package com.gromozeka.presentation.ui.session

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ThreadVoiceSession
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class ThreadVoiceMessagePresentationTest {
    @Test
    fun `voice metadata exposes language and timeline without changing message text`() {
        val message = message(buildJsonObject {
            put(ThreadVoiceSession.METADATA_SESSION_ID, "voice-1")
            put(ThreadVoiceSession.METADATA_SPEAKER_ID, "2")
            put(ThreadVoiceSession.METADATA_LANGUAGE, "he")
            put(ThreadVoiceSession.METADATA_START_MILLIS, 61_200)
            put(ThreadVoiceSession.METADATA_END_MILLIS, 63_000)
        })

        val details = requireNotNull(message.threadVoiceDetailsOrNull())
        assertEquals("2", details.speakerId)
        assertEquals("he", details.language)
        assertEquals("1:01.2–1:03", details.timelineLabel())
        assertEquals("שלום", (message.content.single() as Conversation.Message.ContentItem.UserMessage).text)
    }

    @Test
    fun `malformed metadata remains an ordinary message without throwing`() {
        assertNull(message(buildJsonObject {
            put(ThreadVoiceSession.METADATA_SESSION_ID, buildJsonObject { put("unexpected", true) })
            put(ThreadVoiceSession.METADATA_SPEAKER_ID, "2")
        }).threadVoiceDetailsOrNull())
    }

    @Test
    fun `ordinary and incomplete metadata remain ordinary messages`() {
        assertNull(message(kotlinx.serialization.json.JsonObject(emptyMap())).threadVoiceDetailsOrNull())
        assertNull(message(buildJsonObject { put(ThreadVoiceSession.METADATA_SESSION_ID, "voice-1") }).threadVoiceDetailsOrNull())
    }

    private fun message(metadata: kotlinx.serialization.json.JsonObject) = Conversation.Message(
        id = Conversation.Message.Id("message"),
        conversationId = Conversation.Id("conversation"),
        role = Conversation.Message.Role.USER,
        content = listOf(Conversation.Message.ContentItem.UserMessage("שלום")),
        providerMetadata = metadata,
        createdAt = Instant.parse("2026-12-21T15:00:00Z"),
    )
}

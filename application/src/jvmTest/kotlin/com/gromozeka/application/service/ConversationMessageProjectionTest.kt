package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.repository.PositionedConversationMessage
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

class ConversationMessageProjectionTest {
    @Test
    fun runtimeMessagesUseTheOrdinaryHistoryProjection() {
        val original = message(emptyList()).copy(
            role = Conversation.Message.Role.RUNTIME,
            author = Conversation.Message.Author.Runtime(),
            content = listOf(Conversation.Message.ContentItem.RuntimeJson(JsonPrimitive("runtime-json"))),
        )

        val view = ConversationMessageProjection.project(PositionedConversationMessage(1, original))
        val event = ConversationMessageProjection.projectEvent(original)

        assertEquals(original, view.message)
        assertFalse(view.hasMoreContent)
        assertContains(Json.encodeToString(view), "runtime-json")
        assertEquals(original, event)
    }

    @Test
    fun oversizedRuntimeJsonKeepsItsContentTypeInTheBoundedPreview() {
        val original = message(emptyList()).copy(
            role = Conversation.Message.Role.RUNTIME,
            author = Conversation.Message.Author.Runtime(),
            content = listOf(Conversation.Message.ContentItem.RuntimeJson(JsonPrimitive("x".repeat(300_000)))),
        )

        val view = ConversationMessageProjection.project(PositionedConversationMessage(1, original))

        assertTrue(view.hasMoreContent)
        assertEquals(JsonNull, assertIs<Conversation.Message.ContentItem.RuntimeJson>(view.message.content.single()).json)
        assertTrue(Json.encodeToString(view).encodeToByteArray().size < 32 * 1024)
    }

    @Test
    fun providerReplayStateStaysOnTheServer() {
        val original = message(listOf(
            Conversation.Message.ContentItem.Thinking("Readable reasoning", "signature-secret"),
            Conversation.Message.ContentItem.ContextCompactionResult(
                payload = Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState(buildJsonObject { put("encrypted", "opaque-secret") }),
                origin = Conversation.Message.ContentItem.ContextCompactionResult.Origin.PROVIDER_AUTO,
                coverage = Conversation.Message.ContentItem.ContextCompactionResult.Coverage.ALL_PREVIOUS,
                sourceMessageIds = listOf(Conversation.Message.Id("source")),
            ),
        )).copy(providerMetadata = buildJsonObject {
            put("providerReplay", "replay-secret")
            put("compactionBoundary", buildJsonObject { put("trigger", "automatic") })
        })
        val view = ConversationMessageProjection.project(PositionedConversationMessage(7, original))
        val encoded = Json.encodeToString(view)
        assertFalse(encoded.contains("signature-secret"))
        assertFalse(encoded.contains("opaque-secret"))
        assertFalse(encoded.contains("replay-secret"))
        assertTrue(encoded.contains("Readable reasoning"))
        assertTrue(encoded.contains("automatic"))
        assertFalse(view.hasMoreContent)
        val checkpoint = view.message.content.filterIsInstance<Conversation.Message.ContentItem.ContextCompactionResult>().single()
        assertTrue(checkpoint.coversAllPrevious)
        assertEquals(listOf(Conversation.Message.Id("source")), checkpoint.sourceMessageIds)
        assertEquals("signature-secret", (original.content.first() as Conversation.Message.ContentItem.Thinking).signature)
    }

    @Test
    fun visiblePreviewsAreBoundedAndExplicitlyMarkedIncomplete() {
        val original = message(listOf(Conversation.Message.ContentItem.UserMessage("z".repeat(300_000))))
        val view = ConversationMessageProjection.project(PositionedConversationMessage(5, original))
        assertTrue(view.hasMoreContent)
        assertTrue(Json.encodeToString(view).encodeToByteArray().size < 32 * 1024)
        assertEquals(300_000, (original.content.single() as Conversation.Message.ContentItem.UserMessage).text.length)
    }

    @Test
    fun embeddedImagesAreNotIncludedInTimelineEvents() {
        val original = message(listOf(Conversation.Message.ContentItem.ImageItem(Conversation.Message.ImageSource.Base64ImageSource("a".repeat(500_000), "image/png"))))
        val view = ConversationMessageProjection.project(PositionedConversationMessage(3, original))
        assertTrue(view.hasMoreContent)
        assertTrue(Json.encodeToString(view).length < 2_000)
        assertEquals(500_000, ((original.content.single() as Conversation.Message.ContentItem.ImageItem).source as Conversation.Message.ImageSource.Base64ImageSource).data.length)
    }

    @Test
    fun collaborationReceiptFlagSurvivesBothNormalAndOversizedTimelineProjection() {
        val original = message(listOf(Conversation.Message.ContentItem.System(
            Conversation.Message.ContentItem.System.SystemLevel.INFO, "Routing receipt",
        ))).copy(role = Conversation.Message.Role.SYSTEM, providerMetadata = buildJsonObject {
            put("collaborationReceipt", true)
            put("gromozekaCollaborationOriginalContent", "private-original-response")
            put("providerReplay", "private-replay")
        })
        for (candidate in listOf(original, original.copy(originalIds = List(2_000) { Conversation.Message.Id("large-original-id-$it") }))) {
            val view = ConversationMessageProjection.project(PositionedConversationMessage(9, candidate))
            assertEquals(JsonPrimitive(true), view.message.providerMetadata["collaborationReceipt"])
            assertFalse(Json.encodeToString(view).contains("private-"))
            assertTrue(Json.encodeToString(view).encodeToByteArray().size <= ConversationMessageProjection.MAX_MESSAGE_BYTES)
        }
        val assistant = ConversationMessageProjection.project(PositionedConversationMessage(9, original.copy(role = Conversation.Message.Role.ASSISTANT)))
        assertFalse(assistant.message.providerMetadata.containsKey("collaborationReceipt"))
    }

    @Test
    fun threadVoiceMetadataSurvivesNormalAndOversizedTimelineProjection() {
        val identity = UserIdentity.VoiceSpeaker("voice-session", "speaker-1")
        val voiceMetadata = buildJsonObject {
            put(ThreadVoiceSession.METADATA_SESSION_ID, identity.voiceSessionId)
            put(ThreadVoiceSession.METADATA_SEGMENT_ID, "segment-1")
            put(ThreadVoiceSession.METADATA_SPEAKER_ID, identity.speakerId)
            put(ThreadVoiceSession.METADATA_SEQUENCE_NUMBER, 7)
            put(ThreadVoiceSession.METADATA_LANGUAGE, "en")
            put(ThreadVoiceSession.METADATA_START_MILLIS, 1_200)
            put(ThreadVoiceSession.METADATA_END_MILLIS, 2_400)
            put("providerReplay", "private-replay")
        }
        val original = message(listOf(Conversation.Message.ContentItem.UserMessage("Spoken message"))).copy(
            role = Conversation.Message.Role.USER,
            author = Conversation.Message.Author.User(User.Id("speaker-user"), "Speaker 1", identity.key),
            providerMetadata = voiceMetadata,
        )
        val expectedKeys = setOf(
            ThreadVoiceSession.METADATA_SESSION_ID,
            ThreadVoiceSession.METADATA_SEGMENT_ID,
            ThreadVoiceSession.METADATA_SPEAKER_ID,
            ThreadVoiceSession.METADATA_SEQUENCE_NUMBER,
            ThreadVoiceSession.METADATA_LANGUAGE,
            ThreadVoiceSession.METADATA_START_MILLIS,
            ThreadVoiceSession.METADATA_END_MILLIS,
        )

        for (candidate in listOf(
            original,
            original.copy(originalIds = List(2_000) { Conversation.Message.Id("large-original-id-$it") }),
        )) {
            val view = ConversationMessageProjection.project(PositionedConversationMessage(11, candidate))
            assertEquals(expectedKeys, view.message.providerMetadata.keys)
            assertFalse(Json.encodeToString(view).contains("private-replay"))
            assertTrue(Json.encodeToString(view).encodeToByteArray().size <= ConversationMessageProjection.MAX_MESSAGE_BYTES)
        }
    }

    @Test
    fun untrustedVoiceMetadataDoesNotBecomePresentationData() {
        val original = message(listOf(Conversation.Message.ContentItem.UserMessage("Ordinary message"))).copy(
            role = Conversation.Message.Role.USER,
            author = Conversation.Message.Author.User(User.Id("user"), "User", identityKey = null),
            providerMetadata = buildJsonObject {
                put(ThreadVoiceSession.METADATA_SESSION_ID, "voice-session")
                put(ThreadVoiceSession.METADATA_SPEAKER_ID, "speaker-1")
            },
        )

        val view = ConversationMessageProjection.project(PositionedConversationMessage(12, original))

        assertTrue(view.message.providerMetadata.isEmpty())
    }

    @Test
    fun modelOnlyAuthorMetadataStaysOnTheServer() {
        val original = message(listOf(Conversation.Message.ContentItem.UserMessage("Hello"))).copy(
            role = Conversation.Message.Role.USER,
            instructions = listOf(Conversation.Message.Instruction.MessageAuthorRuntimeContext(
                userId = com.gromozeka.domain.model.User.Id("user"),
                displayName = "User",
                identityKey = "voice:identity",
            )),
        )

        val view = ConversationMessageProjection.project(PositionedConversationMessage(10, original))

        assertTrue(view.message.instructions.isEmpty())
        assertTrue(original.instructions.isNotEmpty())
    }

    private fun message(content: List<Conversation.Message.ContentItem>) = Conversation.Message(
        id = Conversation.Message.Id("message"), conversationId = Conversation.Id("conversation"),
        role = Conversation.Message.Role.ASSISTANT, content = content,
        createdAt = Instant.parse("2026-09-16T00:00:00Z"),
    )
}

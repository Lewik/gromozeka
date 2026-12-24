package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationHistoryMessage
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.repository.PositionedConversationMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

object ConversationMessageProjection {
    fun projectEvent(message: Conversation.Message): Conversation.Message = message

    fun project(entry: PositionedConversationMessage, textBudget: Int = 16_384): ConversationHistoryMessage {
        var remaining = textBudget
        var deferred = entry.message.content.size > MAX_CONTENT_BLOCKS
        fun preview(text: String): String {
            val value = text.take(remaining)
            remaining -= value.length
            if (value.length < text.length) deferred = true
            return value
        }
        val content = entry.message.content.take(MAX_CONTENT_BLOCKS).map { item ->
            when (item) {
                is Conversation.Message.ContentItem.Thinking -> item.copy(thinking = preview(item.thinking), signature = null)
                is Conversation.Message.ContentItem.ContextCompactionResult -> item.copy(payload = when (val payload = item.payload) {
                    is Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState -> payload.copy(state = JsonObject(emptyMap()))
                    is Conversation.Message.ContentItem.ContextCompactionResult.Payload.ReadableSummary -> payload.copy(text = preview(payload.text))
                })
                is Conversation.Message.ContentItem.UserMessage -> item.copy(text = preview(item.text))
                is Conversation.Message.ContentItem.RuntimeJson -> if (item.json.toString().length > remaining) {
                    deferred = true
                    item.copy(json = JsonNull)
                } else {
                    remaining -= item.json.toString().length
                    item
                }
                is Conversation.Message.ContentItem.AssistantMessage -> item.copy(structured = item.structured.copy(fullText = preview(item.structured.fullText), ttsText = null))
                is Conversation.Message.ContentItem.System -> item.copy(content = preview(item.content))
                is Conversation.Message.ContentItem.ToolResult -> item.copy(result = item.result.map { data -> when (data) {
                    is Conversation.Message.ContentItem.ToolResult.Data.Text -> data.copy(content = preview(data.content))
                    is Conversation.Message.ContentItem.ToolResult.Data.Base64Data -> {
                        deferred = true
                        Conversation.Message.ContentItem.ToolResult.Data.Text(data.fileName ?: data.mediaType.value)
                    }
                    else -> data
                } })
                is Conversation.Message.ContentItem.ToolCall -> if (item.call.input.toString().length > remaining) {
                    deferred = true
                    item.copy(call = item.call.copy(input = JsonNull))
                } else { remaining -= item.call.input.toString().length; item }
                is Conversation.Message.ContentItem.ImageItem -> if (item.source is Conversation.Message.ImageSource.Base64ImageSource) {
                    deferred = true
                    Conversation.Message.ContentItem.System(Conversation.Message.ContentItem.System.SystemLevel.INFO, "Image")
                } else item
                is Conversation.Message.ContentItem.DocumentItem -> if (item.source is Conversation.Message.DocumentSource.Base64DocumentSource) {
                    deferred = true
                    Conversation.Message.ContentItem.System(Conversation.Message.ContentItem.System.SystemLevel.INFO, "Document")
                } else item
                is Conversation.Message.ContentItem.VisualInteraction,
                is Conversation.Message.ContentItem.ArtifactItem,
                is Conversation.Message.ContentItem.UnknownJson,
                -> item
            }
        }
        // Keep only validated presentation data, never the original provider response/replay state.
        val presentationMetadata = buildMap {
            putAll(entry.message.voicePresentationMetadata())
            if (entry.message.role == Conversation.Message.Role.SYSTEM &&
                entry.message.providerMetadata["collaborationReceipt"] == JsonPrimitive(true)
            ) put("collaborationReceipt", JsonPrimitive(true))
        }
        var projected = entry.message.copy(
            content = content,
            instructions = entry.message.instructions.filterNot {
                it is Conversation.Message.Instruction.RuntimeObservation ||
                    it is Conversation.Message.Instruction.MessageAuthorRuntimeContext
            },
            providerMetadata = JsonObject(entry.message.providerMetadata.filterKeys { it == "compactionBoundary" } + presentationMetadata),
        )
        if (Json.encodeToString(projected).encodeToByteArray().size > MAX_MESSAGE_BYTES) {
            deferred = true
            projected = projected.copy(
                instructions = emptyList(),
                originalIds = emptyList(),
                providerMetadata = JsonObject(presentationMetadata),
                author = when (val author = projected.author) {
                    is Conversation.Message.Author.User -> author.copy(displayName = author.displayName.take(256), identityKey = null)
                    is Conversation.Message.Author.Agent -> author.copy(displayName = author.displayName.take(256))
                    is Conversation.Message.Author.Runtime -> author.copy(displayName = author.displayName.take(256))
                    null -> null
                },
                error = projected.error?.let { it.copy(message = it.message.take(1_024), type = it.type?.take(128)) },
                content = projected.content.map { block ->
                    if (Json.encodeToString<Conversation.Message.ContentItem>(block).encodeToByteArray().size <= MAX_MESSAGE_BYTES / 2) block
                    else if (block is Conversation.Message.ContentItem.RuntimeJson) block.copy(json = JsonNull)
                    else Conversation.Message.ContentItem.System(Conversation.Message.ContentItem.System.SystemLevel.INFO, "Content available on demand")
                },
            )
            while (Json.encodeToString(projected).encodeToByteArray().size > MAX_MESSAGE_BYTES && projected.content.size > 1) {
                projected = projected.copy(content = projected.content.take(projected.content.size / 2))
            }
        }
        return ConversationHistoryMessage(entry.position, projected, deferred)
    }

    private fun Conversation.Message.voicePresentationMetadata(): Map<String, JsonElement> {
        if (role != Conversation.Message.Role.USER) return emptyMap()
        val sessionId = providerMetadata[ThreadVoiceSession.METADATA_SESSION_ID].presentationString()
            ?: return emptyMap()
        val speakerId = providerMetadata[ThreadVoiceSession.METADATA_SPEAKER_ID].presentationString()
            ?: return emptyMap()
        val validatedSessionId = runCatching { ThreadVoiceSession.Id(sessionId) }.getOrNull()
            ?: return emptyMap()
        val identity = runCatching { UserIdentity.VoiceSpeaker(validatedSessionId.value, speakerId) }.getOrNull()
            ?: return emptyMap()
        val userAuthor = author as? Conversation.Message.Author.User ?: return emptyMap()
        if (userAuthor.identityKey != identity.key) return emptyMap()

        return buildMap {
            put(ThreadVoiceSession.METADATA_SESSION_ID, JsonPrimitive(sessionId))
            put(ThreadVoiceSession.METADATA_SPEAKER_ID, JsonPrimitive(speakerId))
            providerMetadata[ThreadVoiceSession.METADATA_SEGMENT_ID].presentationString()
                ?.takeIf { it.isNotBlank() && it.length <= ThreadVoiceSession.Segment.MAX_SEGMENT_ID_LENGTH }
                ?.let { put(ThreadVoiceSession.METADATA_SEGMENT_ID, JsonPrimitive(it)) }
            providerMetadata[ThreadVoiceSession.METADATA_SEQUENCE_NUMBER].presentationInt()
                ?.takeIf { it >= 0 }
                ?.let { put(ThreadVoiceSession.METADATA_SEQUENCE_NUMBER, JsonPrimitive(it)) }
            providerMetadata[ThreadVoiceSession.METADATA_LANGUAGE].presentationString()
                ?.takeIf(VOICE_LANGUAGE_PATTERN::matches)
                ?.let { put(ThreadVoiceSession.METADATA_LANGUAGE, JsonPrimitive(it)) }
            val start = providerMetadata[ThreadVoiceSession.METADATA_START_MILLIS].presentationLong()
            val end = providerMetadata[ThreadVoiceSession.METADATA_END_MILLIS].presentationLong()
            if (start != null && end != null && start >= 0 && end >= start) {
                put(ThreadVoiceSession.METADATA_START_MILLIS, JsonPrimitive(start))
                put(ThreadVoiceSession.METADATA_END_MILLIS, JsonPrimitive(end))
            }
        }
    }

    private fun JsonElement?.presentationString(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonElement?.presentationInt(): Int? =
        (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

    private fun JsonElement?.presentationLong(): Long? =
        (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    const val MAX_MESSAGE_BYTES = 32 * 1024
    private val VOICE_LANGUAGE_PATTERN = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")
    private const val MAX_CONTENT_BLOCKS = 32
}

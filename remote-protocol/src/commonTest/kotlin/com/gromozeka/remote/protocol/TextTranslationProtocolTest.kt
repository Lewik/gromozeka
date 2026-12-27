package com.gromozeka.remote.protocol

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiUsage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TextTranslationProtocolTest {
    @Test
    fun `conversation translation request retains its authorized context identity`() {
        val request = TranslateConversationMessageRequest(
            conversationId = Conversation.Id("conversation"),
            threadId = Conversation.Thread.Id("thread"),
            messageId = Conversation.Message.Id("message"),
            agentDefinitionId = AgentDefinition.Id("agent"),
            targetLanguage = "pt-br",
            knownValidator = VALIDATOR,
        )
        val envelope = GromozekaClientEnvelope("request-id", request)

        assertEquals(envelope, RemoteProtocolCodec.decodeClientBinary(RemoteProtocolCodec.encodeClientBinary(envelope)))
        assertEquals(envelope, RemoteProtocolCodec.decodeClientText(RemoteProtocolCodec.encodeClientText(envelope)))
        assertFailsWith<IllegalArgumentException> { request.copy(targetLanguage = "not a code") }
    }

    @Test
    fun `translation response retains target identity text and usage`() {
        val response = ConversationMessageTranslatedResponse(
            messageId = Conversation.Message.Id("message"),
            targetLanguage = "ru",
            text = "Перевод.",
            validator = VALIDATOR,
            usage = AiUsage(promptTokens = 20, completionTokens = 10, cacheReadTokens = 1_024),
        )
        val envelope = GromozekaServerEnvelope("request-id", response)

        assertEquals(envelope, RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(envelope)))
        assertEquals(envelope, RemoteProtocolCodec.decodeServerText(RemoteProtocolCodec.encodeServerText(envelope)))
        assertFailsWith<IllegalArgumentException> { response.copy(targetLanguage = "not a code") }
        assertFailsWith<IllegalArgumentException> { response.copy(text = " ") }
        val notModified = response.copy(text = null, usage = null, notModified = true)
        assertEquals(notModified, RemoteProtocolCodec.decodeServerText(
            RemoteProtocolCodec.encodeServerText(GromozekaServerEnvelope("request-id", notModified)),
        ).payload)
    }

    private companion object {
        val VALIDATOR = "a".repeat(64)
    }
}

package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.Conversation
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AiRequestTokenEstimateTest {
    @Test
    fun `portable projection delegates opaque provider state estimation`() {
        val checkpoint = Conversation.Message.ContentItem.ContextCompactionResult(
            payload = Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState(JsonObject(emptyMap())),
            origin = Conversation.Message.ContentItem.ContextCompactionResult.Origin.PROVIDER_AUTO,
            coverage = Conversation.Message.ContentItem.ContextCompactionResult.Coverage.ALL_PREVIOUS,
        )
        var calls = 0

        val tokens = AiRequestTokenEstimate.output(
            listOf(AiAssistantMessage(listOf(checkpoint))),
            providerStateTokens = {
                calls += 1
                123
            },
        )

        assertEquals(1, calls)
        assertEquals(128, tokens)
    }

    @Test
    fun `portable image estimation delegates known dimensions and rejects an unknown calculator`() {
        val dimensions = Conversation.Message.ImageDimensions(1920, 1080)
        val image = Conversation.Message.ContentItem.ImageItem(
            source = Conversation.Message.ImageSource.Base64ImageSource("AAAA", "image/png"),
            imageDimensions = dimensions,
        )
        val request = AiRuntimeRequest(
            systemPrompts = emptyList(),
            messages = listOf(Conversation.Message(
                id = Conversation.Message.Id("image"),
                conversationId = Conversation.Id("conversation"),
                role = Conversation.Message.Role.USER,
                content = listOf(image),
                createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            )),
        )
        var received: Conversation.Message.ImageDimensions? = null

        val estimated = AiRequestTokenEstimate.input(
            request,
            AiRequestTokenEstimate::providerStateTokens,
        ) { value ->
            received = value
            1234
        }

        assertEquals(dimensions, received)
        val baseline = AiRequestTokenEstimate.input(
            request,
            AiRequestTokenEstimate::providerStateTokens,
        ) { 0 }
        assertEquals(baseline + 1234, estimated)
        assertFailsWith<AiRequestTokenEstimationUnavailableException> { AiRequestTokenEstimate.input(request) }
    }
}

package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.Conversation
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class AiRequestTokenEstimateTest {
    @Test
    fun `portable projection delegates opaque provider state estimation`() {
        val checkpoint = Conversation.Message.ContentItem.ContextCompactionResult(
            payload = Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState(JsonObject(emptyMap())),
            origin = Conversation.Message.ContentItem.ContextCompactionResult.Origin.PROVIDER_AUTO,
            coverage = Conversation.Message.ContentItem.ContextCompactionResult.Coverage.ALL_PREVIOUS,
        )
        var calls = 0

        val tokens = AiRequestTokenEstimate.output(listOf(AiAssistantMessage(listOf(checkpoint)))) {
            calls += 1
            123
        }

        assertEquals(1, calls)
        assertEquals(128, tokens)
    }
}

package com.gromozeka.presentation.services

import com.gromozeka.client.TextTranslationClient
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.User
import com.gromozeka.remote.protocol.TextTranslatedResponse
import com.gromozeka.remote.protocol.TranslateTextRequest
import com.gromozeka.remote.protocol.TranslatedTextBlock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class MessageTranslationControllerTest {
    @Test
    fun `translation uses prior chat context and cache without mutating messages`() = runTest {
        val client = FakeClient()
        val cache = MessageTranslationCache(maxEntries = 4, maxCharacters = 100)
        val controller = MessageTranslationController(client, this, cache)
        val messages = listOf(
            message("one", Conversation.Message.ContentItem.UserMessage("Good morning")).copy(
                author = Conversation.Message.Author.User(User.Id("alice"), "Alice"),
            ),
            message("two", Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText("How can I help?"))).copy(
                author = Conversation.Message.Author.Agent(AgentDefinition.Id("agent"), "Gromozeka"),
            ),
            message("three", Conversation.Message.ContentItem.UserMessage("What did she decide?")).copy(
                author = Conversation.Message.Author.User(User.Id("bob"), "Bob"),
            ),
        )

        controller.request(messages, messages.last().id, "ru")
        advanceUntilIdle()

        assertEquals(1, client.requests.size)
        val request = client.requests.single()
        assertEquals(listOf("Good morning", "How can I help?"), request.context.map { it.text })
        assertEquals(listOf("Alice", "Gromozeka"), request.context.map { it.speaker })
        assertEquals(listOf("What did she decide?"), request.blocks.map { it.text })
        assertEquals("Bob", request.blocks.single().speaker)
        assertEquals("What did she decide?", messages.last().translatableText())
        assertEquals("Перевод", assertIs<MessageTranslationState.Ready>(controller.state.value.getValue(messages.last().id)).text)

        controller.clear(messages.last().id)
        advanceUntilIdle()
        controller.request(messages, messages.last().id, "ru")
        advanceUntilIdle()
        assertEquals(1, client.requests.size)
        assertEquals("Перевод", assertIs<MessageTranslationState.Ready>(controller.state.value.getValue(messages.last().id)).text)

        val renamed = messages.dropLast(1) + messages.last().copy(
            author = Conversation.Message.Author.User(User.Id("bob"), "Robert"),
        )
        controller.request(renamed, renamed.last().id, "ru")
        advanceUntilIdle()
        assertEquals(2, client.requests.size)
        assertEquals("Robert", client.requests.last().blocks.single().speaker)
    }

    @Test
    fun `translation presentation state remains bounded`() = runTest {
        val controller = MessageTranslationController(FakeClient(), this)
        val messages = (0..512).map { index ->
            message("message-$index", Conversation.Message.ContentItem.UserMessage("Text $index"))
        }

        messages.forEach { controller.request(listOf(it), it.id, "ru") }
        advanceUntilIdle()

        assertEquals(512, controller.state.value.size)
        assertEquals(null, controller.state.value[messages.first().id])
        assertIs<MessageTranslationState.Ready>(controller.state.value.getValue(messages.last().id))
    }

    @Test
    fun `cache is bounded by entries and characters`() {
        val cache = MessageTranslationCache(maxEntries = 2, maxCharacters = 5)
        val first = MessageTranslationKey(Conversation.Message.Id("1"), "en", "a")
        val second = MessageTranslationKey(Conversation.Message.Id("2"), "en", "b")
        val third = MessageTranslationKey(Conversation.Message.Id("3"), "en", "c")
        cache.put(first, "aa")
        cache.put(second, "bb")
        cache.get(first)
        cache.put(third, "cccc")

        assertEquals(1, cache.size)
        assertEquals(null, cache.get(first))
        assertEquals("cccc", cache.get(third))
    }

    private class FakeClient : TextTranslationClient {
        val requests = mutableListOf<TranslateTextRequest>()
        override suspend fun translate(request: TranslateTextRequest): TextTranslatedResponse {
            requests += request
            return TextTranslatedResponse(
                revision = request.revision,
                targetLanguage = request.targetLanguage,
                blocks = request.blocks.map { TranslatedTextBlock(it.id, "Перевод") },
            )
        }
    }

    private companion object {
        val NOW = Instant.parse("2026-12-21T15:00:00Z")
        fun message(id: String, content: Conversation.Message.ContentItem) = Conversation.Message(
            id = Conversation.Message.Id(id),
            conversationId = Conversation.Id("conversation"),
            role = if (content is Conversation.Message.ContentItem.UserMessage) Conversation.Message.Role.USER else Conversation.Message.Role.ASSISTANT,
            content = listOf(content),
            createdAt = NOW,
        )
    }
}

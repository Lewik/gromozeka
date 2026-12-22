package com.gromozeka.presentation.services

import com.gromozeka.client.TextTranslationClient
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import com.gromozeka.remote.protocol.ConversationMessageTranslatedResponse
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class MessageTranslationControllerTest {
    @Test
    fun `translation request is server owned and local context revision invalidates its cache`() = runTest {
        val client = FakeClient()
        val cache = MessageTranslationCache(maxEntries = 4, maxCharacters = 100)
        val controller = MessageTranslationController(client, this, cache)
        val message = message("target", "What did she decide?")
        val previous = message("previous", "Dana reviewed the proposal.")
        val firstContext = messageTranslationContextRevisions(listOf(previous, message)).getValue(message.id)

        controller.request(CONVERSATION, message, AGENT_ID, "ru", firstContext)
        advanceUntilIdle()

        assertEquals(1, client.requests.size)
        assertEquals(
            TranslateConversationMessageRequest(CONVERSATION.id, THREAD_ID, message.id, AGENT_ID, "ru"),
            client.requests.single(),
        )
        assertEquals("Перевод 1", assertIs<MessageTranslationState.Ready>(
            controller.state.value.getValue(message.id),
        ).text)

        controller.clear(message.id)
        advanceUntilIdle()
        controller.request(CONVERSATION, message, AGENT_ID, "ru", firstContext)
        advanceUntilIdle()
        assertEquals(1, client.requests.size)

        val changedContext = messageTranslationContextRevisions(listOf(
            message("previous", "Alex reviewed the proposal."),
            message,
        )).getValue(message.id)
        controller.request(CONVERSATION, message, AGENT_ID, "ru", changedContext)
        advanceUntilIdle()
        assertEquals(2, client.requests.size)

        val edited = message("target", "What did he decide?")
        controller.request(CONVERSATION, edited, AGENT_ID, "ru", changedContext)
        advanceUntilIdle()
        assertEquals(3, client.requests.size)
    }

    @Test
    fun `prefix revisions ignore later appends and invalidate on preceding changes`() {
        val first = message("first", "First")
        val second = message("second", "Second")
        val initial = messageTranslationContextRevisions(listOf(first, second))

        val appended = messageTranslationContextRevisions(listOf(first, second, message("third", "Third")))
        assertEquals(initial.getValue(first.id), appended.getValue(first.id))
        assertEquals(initial.getValue(second.id), appended.getValue(second.id))

        val prepended = messageTranslationContextRevisions(listOf(message("older", "Older"), first, second))
        assertNotEquals(initial.getValue(first.id), prepended.getValue(first.id))
        assertNotEquals(initial.getValue(second.id), prepended.getValue(second.id))

        val edited = messageTranslationContextRevisions(listOf(message("first", "Changed"), second))
        assertNotEquals(initial.getValue(first.id), edited.getValue(first.id))
        assertNotEquals(initial.getValue(second.id), edited.getValue(second.id))
    }

    @Test
    fun `translation presentation state remains bounded`() = runTest {
        val controller = MessageTranslationController(FakeClient(), this)
        val contextRevision = "context"
        val messages = (0..512).map { index -> message("message-$index", "Text $index") }

        messages.forEach { controller.request(CONVERSATION, it, AGENT_ID, "ru", contextRevision) }
        advanceUntilIdle()

        assertEquals(512, controller.state.value.size)
        assertEquals(null, controller.state.value[messages.first().id])
        assertIs<MessageTranslationState.Ready>(controller.state.value.getValue(messages.last().id))
    }

    @Test
    fun `cache is bounded by entries and characters`() {
        val cache = MessageTranslationCache(maxEntries = 2, maxCharacters = 5)
        val revision = "context"
        val first = key("1", "a", revision)
        val second = key("2", "b", revision)
        val third = key("3", "c", revision)
        cache.put(first, "aa")
        cache.put(second, "bb")
        cache.get(first)
        cache.put(third, "cccc")

        assertEquals(1, cache.size)
        assertEquals(null, cache.get(first))
        assertEquals("cccc", cache.get(third))
    }

    private class FakeClient : TextTranslationClient {
        val requests = mutableListOf<TranslateConversationMessageRequest>()

        override suspend fun translate(
            request: TranslateConversationMessageRequest,
        ): ConversationMessageTranslatedResponse {
            requests += request
            return ConversationMessageTranslatedResponse(
                messageId = request.messageId,
                targetLanguage = request.targetLanguage,
                text = "Перевод ${requests.size}",
            )
        }
    }

    private companion object {
        val NOW = Instant.parse("2026-12-21T15:00:00Z")
        val USER_ID = User.Id("user")
        val AGENT_ID = AgentDefinition.Id("agent")
        val THREAD_ID = Conversation.Thread.Id("thread")
        val CONVERSATION = Conversation(
            id = Conversation.Id("conversation"),
            projectId = Project.Id("project"),
            participants = setOf(
                Conversation.Participant.User(USER_ID),
                Conversation.Participant.Agent(AGENT_ID),
            ),
            currentThread = THREAD_ID,
            createdAt = NOW,
            updatedAt = NOW,
        )

        fun message(id: String, text: String) = Conversation.Message(
            id = Conversation.Message.Id(id),
            conversationId = CONVERSATION.id,
            role = Conversation.Message.Role.USER,
            author = Conversation.Message.Author.User(USER_ID, "User"),
            content = listOf(Conversation.Message.ContentItem.UserMessage(text)),
            createdAt = NOW,
        )

        fun key(id: String, source: String, revision: String) = MessageTranslationKey(
            conversationId = CONVERSATION.id,
            threadId = THREAD_ID,
            messageId = Conversation.Message.Id(id),
            agentDefinitionId = AGENT_ID,
            targetLanguage = "ru",
            sourceFingerprint = source,
            contextRevision = revision,
        )
    }
}

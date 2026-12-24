package com.gromozeka.presentation.services

import com.gromozeka.client.TextTranslationClient
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import com.gromozeka.remote.protocol.ConversationMessageTranslatedResponse
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import com.gromozeka.shared.utils.sha256
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class MessageTranslationControllerTest {
    @Test
    fun `returning shows the client cache immediately and revalidates after two minutes`() = runTest {
        val client = ImmediateClient()
        val controller = controller(client)
        val message = message("target", "What did she decide?")

        val first = backgroundScope.launch {
            controller.present(CONVERSATION.id, THREAD_ID, message, AGENT_ID, "ru", "context")
        }
        runCurrent()
        assertEquals(1, client.requests.size)
        assertEquals("Перевод 1", assertIs<MessageTranslationState.Ready>(
            controller.state.value.getValue(message.id),
        ).text)

        first.cancelAndJoin()
        assertNull(controller.state.value[message.id])

        val second = backgroundScope.launch {
            controller.present(CONVERSATION.id, THREAD_ID, message, AGENT_ID, "ru", "context")
        }
        runCurrent()
        assertEquals(1, client.requests.size)
        assertEquals("Перевод 1", assertIs<MessageTranslationState.Ready>(
            controller.state.value.getValue(message.id),
        ).text)

        advanceTimeBy(2.minutes.inWholeMilliseconds)
        runCurrent()
        assertEquals(2, client.requests.size)
        assertEquals(client.responses.first().validator, client.requests.last().knownValidator)
        assertEquals("Перевод 2", assertIs<MessageTranslationState.Ready>(
            controller.state.value.getValue(message.id),
        ).text)
        second.cancelAndJoin()
    }

    @Test
    fun `visible translations run one at a time and a hidden waiter never reaches the server`() = runTest {
        val client = ControlledClient()
        val controller = controller(client)
        val firstMessage = message("first", "First")
        val hiddenMessage = message("hidden", "Hidden")
        val lastMessage = message("last", "Last")

        val first = backgroundScope.launch {
            controller.present(CONVERSATION.id, THREAD_ID, firstMessage, AGENT_ID, "ru", "first-context")
        }
        runCurrent()
        assertEquals(listOf(firstMessage.id), client.requests.map { it.messageId })

        val hidden = backgroundScope.launch {
            controller.present(CONVERSATION.id, THREAD_ID, hiddenMessage, AGENT_ID, "ru", "hidden-context")
        }
        val last = backgroundScope.launch {
            controller.present(CONVERSATION.id, THREAD_ID, lastMessage, AGENT_ID, "ru", "last-context")
        }
        runCurrent()
        assertEquals(listOf(firstMessage.id), client.requests.map { it.messageId })

        hidden.cancelAndJoin()
        assertNull(controller.state.value[hiddenMessage.id])
        client.complete(firstMessage.id)
        runCurrent()

        assertEquals(listOf(firstMessage.id, lastMessage.id), client.requests.map { it.messageId })
        assertEquals(1, client.maximumConcurrentRequests)
        client.complete(lastMessage.id)
        runCurrent()
        assertIs<MessageTranslationState.Ready>(controller.state.value.getValue(lastMessage.id))

        first.cancelAndJoin()
        last.cancelAndJoin()
    }

    @Test
    fun `scrolling lets the sent translation finish and skips hidden queued messages`() = runTest {
        val client = ControlledClient()
        val controller = controller(client)
        val first = message("first", "First")
        val skipped = message("skipped", "Skipped")
        val next = message("next", "Next")
        fun show(message: Conversation.Message) = backgroundScope.launch {
            controller.present(CONVERSATION.id, THREAD_ID, message, AGENT_ID, "ru", message.id.value)
        }

        val firstView = show(first)
        runCurrent()
        assertEquals(listOf(first.id), client.requests.map { it.messageId })
        val skippedView = show(skipped)
        runCurrent()

        firstView.cancelAndJoin()
        skippedView.cancelAndJoin()
        val nextView = show(next)
        runCurrent()
        assertNull(controller.state.value[first.id])
        assertNull(controller.state.value[skipped.id])
        assertEquals(listOf(first.id), client.requests.map { it.messageId }, "Next must wait for the sent request")

        client.complete(first.id)
        runCurrent()
        assertNull(controller.state.value[first.id])
        assertEquals(listOf(first.id, next.id), client.requests.map { it.messageId })
        assertEquals(1, client.maximumConcurrentRequests)

        val reopened = show(first)
        runCurrent()
        assertEquals("Translated first", assertIs<MessageTranslationState.Ready>(controller.state.value.getValue(first.id)).text)
        assertEquals(listOf(first.id, next.id), client.requests.map { it.messageId })
        client.complete(next.id)
        runCurrent()
        assertIs<MessageTranslationState.Ready>(controller.state.value.getValue(next.id))
        reopened.cancelAndJoin()
        nextView.cancelAndJoin()
    }

    @Test
    fun `ending the translation scope cancels a sent request even after the message is hidden`() = runTest {
        val client = CancellableClient()
        val translationLifetime = Job(backgroundScope.coroutineContext[Job])
        val controller = controller(client, CoroutineScope(backgroundScope.coroutineContext + translationLifetime))
        val message = message("target", "Translate me")
        val view = backgroundScope.launch {
            controller.present(CONVERSATION.id, THREAD_ID, message, AGENT_ID, "ru", "context")
        }
        try {
            client.started.await()
            view.cancelAndJoin()
            assertFalse(client.cancelled.isCompleted)
        } finally {
            translationLifetime.cancelAndJoin()
        }
        assertTrue(client.cancelled.isCompleted)
    }

    @Test
    fun `request timeout remains a visible failure while lifecycle cancellation clears state`() = runTest {
        val controller = controller(object : TextTranslationClient {
            override suspend fun translate(request: TranslateConversationMessageRequest): ConversationMessageTranslatedResponse {
                throw kotlinx.coroutines.CancellationException("Translation timed out")
            }
        })
        val message = message("target", "Translate me")
        val job = backgroundScope.launch {
            controller.present(CONVERSATION.id, THREAD_ID, message, AGENT_ID, "ru", "context")
        }

        runCurrent()
        assertEquals(
            "Translation timed out",
            assertIs<MessageTranslationState.Failed>(controller.state.value.getValue(message.id)).message,
        )
        job.cancelAndJoin()
        assertNull(controller.state.value[message.id])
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

    private fun TestScope.controller(
        client: TextTranslationClient,
        translationScope: CoroutineScope = backgroundScope,
    ) = MessageTranslationController(
        client = client,
        userId = USER_ID,
        translationScope = translationScope,
        now = { NOW + testScheduler.currentTime.milliseconds },
    )

    private class ImmediateClient : TextTranslationClient {
        val requests = mutableListOf<TranslateConversationMessageRequest>()
        val responses = mutableListOf<ConversationMessageTranslatedResponse>()

        override suspend fun translate(request: TranslateConversationMessageRequest): ConversationMessageTranslatedResponse {
            requests += request
            return response(request, "Перевод ${requests.size}").also(responses::add)
        }
    }

    private class ControlledClient : TextTranslationClient {
        val requests = mutableListOf<TranslateConversationMessageRequest>()
        private val completions = mutableMapOf<Conversation.Message.Id, CompletableDeferred<Unit>>()
        private var concurrentRequests = 0
        var maximumConcurrentRequests = 0
            private set

        override suspend fun translate(request: TranslateConversationMessageRequest): ConversationMessageTranslatedResponse {
            requests += request
            concurrentRequests += 1
            maximumConcurrentRequests = maxOf(maximumConcurrentRequests, concurrentRequests)
            try {
                completions.getOrPut(request.messageId) { CompletableDeferred() }.await()
                return response(request, "Translated ${request.messageId.value}")
            } finally {
                concurrentRequests -= 1
            }
        }

        fun complete(messageId: Conversation.Message.Id) {
            completions.getOrPut(messageId) { CompletableDeferred() }.complete(Unit)
        }
    }

    private class CancellableClient : TextTranslationClient {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()

        override suspend fun translate(request: TranslateConversationMessageRequest): ConversationMessageTranslatedResponse {
            started.complete(Unit)
            try {
                CompletableDeferred<Nothing>().await()
            } finally {
                cancelled.complete(Unit)
            }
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

        fun response(
            request: TranslateConversationMessageRequest,
            text: String,
        ) = ConversationMessageTranslatedResponse(
            messageId = request.messageId,
            targetLanguage = request.targetLanguage,
            text = text,
            validator = text.sha256(),
        )
    }
}

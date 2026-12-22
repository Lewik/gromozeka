package com.gromozeka.presentation.services

import com.gromozeka.client.TextTranslationClient
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import com.gromozeka.shared.utils.sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

internal class MessageTranslationController(
    private val client: TextTranslationClient,
) {
    private val queue = Semaphore(1)
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<Map<Conversation.Message.Id, MessageTranslationState>>(emptyMap())
    internal val state: StateFlow<Map<Conversation.Message.Id, MessageTranslationState>> = mutableState.asStateFlow()
    private val visible = mutableMapOf<Conversation.Message.Id, MessageTranslationKey>()

    /** Owns one message's visible lifetime. Cancellation removes queued work, active I/O, and presentation state. */
    suspend fun present(
        conversationId: Conversation.Id,
        threadId: Conversation.Thread.Id,
        message: Conversation.Message,
        agentDefinitionId: AgentDefinition.Id,
        targetLanguage: String,
        contextRevision: String,
    ) {
        val source = message.translatableText().takeIf(String::isNotBlank) ?: return
        val key = MessageTranslationKey(
            conversationId = conversationId,
            threadId = threadId,
            messageId = message.id,
            agentDefinitionId = agentDefinitionId,
            targetLanguage = targetLanguage,
            sourceFingerprint = "${message.author}\u0000$source".sha256(),
            contextRevision = contextRevision,
        )
        mutex.withLock {
            visible[message.id] = key
            setState(message.id, MessageTranslationState.Loading)
        }
        try {
            try {
                queue.withPermit {
                    val response = client.translate(TranslateConversationMessageRequest(
                        conversationId = conversationId,
                        threadId = threadId,
                        messageId = message.id,
                        agentDefinitionId = agentDefinitionId,
                        targetLanguage = targetLanguage,
                    ))
                    check(response.messageId == message.id && response.targetLanguage == targetLanguage) {
                        "Translation response does not match its request"
                    }
                    mutex.withLock {
                        if (visible[message.id] == key) {
                            setState(message.id, MessageTranslationState.Ready(response.text))
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                publishFailure(message.id, key, cancelled)
            } catch (error: Throwable) {
                publishFailure(message.id, key, error)
            }
            awaitCancellation()
        } finally {
            mutex.withLock {
                if (visible[message.id] == key) {
                    visible.remove(message.id)
                    mutableState.value = mutableState.value - message.id
                }
            }
        }
    }

    private suspend fun publishFailure(
        messageId: Conversation.Message.Id,
        key: MessageTranslationKey,
        error: Throwable,
    ) = mutex.withLock {
        if (visible[messageId] == key) {
            setState(messageId, MessageTranslationState.Failed(error.message ?: "Translation failed"))
        }
    }

    private fun setState(messageId: Conversation.Message.Id, state: MessageTranslationState) {
        val next = LinkedHashMap(mutableState.value)
        next.remove(messageId)
        next[messageId] = state
        mutableState.value = next
    }
}

internal fun Conversation.Message.translatableText(): String = content.mapNotNull { item ->
    when (item) {
        is Conversation.Message.ContentItem.UserMessage -> item.text
        is Conversation.Message.ContentItem.AssistantMessage -> item.structured.fullText
        else -> null
    }
}.joinToString("\n").trim()

package com.gromozeka.presentation.services

import com.gromozeka.client.TextTranslationClient
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import com.gromozeka.shared.utils.sha256
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class MessageTranslationController(
    private val client: TextTranslationClient,
    private val scope: CoroutineScope,
    private val cache: MessageTranslationCache = MessageTranslationCache(),
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<Map<Conversation.Message.Id, MessageTranslationState>>(emptyMap())
    internal val state: StateFlow<Map<Conversation.Message.Id, MessageTranslationState>> = mutableState.asStateFlow()
    private val active = mutableMapOf<Conversation.Message.Id, Pair<MessageTranslationKey, Job>>()

    fun request(
        conversation: Conversation,
        message: Conversation.Message,
        agentDefinitionId: AgentDefinition.Id,
        targetLanguage: String,
        contextRevision: String,
    ) {
        val source = message.translatableText().takeIf(String::isNotBlank) ?: return
        val key = MessageTranslationKey(
            conversationId = conversation.id,
            threadId = conversation.currentThread,
            messageId = message.id,
            agentDefinitionId = agentDefinitionId,
            targetLanguage = targetLanguage,
            sourceFingerprint = "${message.author}\u0000$source".sha256(),
            contextRevision = contextRevision,
        )
        scope.launch {
            val job = currentCoroutineContext().job
            val shouldRun = mutex.withLock {
                cache.get(key)?.let { cached ->
                    active.remove(message.id)?.second?.cancel()
                    setState(message.id, MessageTranslationState.Ready(cached))
                    return@withLock false
                }
                if (active[message.id]?.first == key) return@withLock false
                active.remove(message.id)?.second?.cancel()
                active[message.id] = key to job
                setState(message.id, MessageTranslationState.Loading)
                true
            }
            if (!shouldRun) return@launch
            try {
                val response = client.translate(TranslateConversationMessageRequest(
                    conversationId = conversation.id,
                    threadId = conversation.currentThread,
                    messageId = message.id,
                    agentDefinitionId = agentDefinitionId,
                    targetLanguage = targetLanguage,
                ))
                check(response.messageId == message.id && response.targetLanguage == targetLanguage) {
                    "Translation response does not match its request"
                }
                mutex.withLock {
                    if (active[message.id]?.first == key) {
                        cache.put(key, response.text)
                        setState(message.id, MessageTranslationState.Ready(response.text))
                    }
                }
            } catch (error: Throwable) {
                mutex.withLock {
                    if (active[message.id]?.first == key) {
                        setState(
                            message.id,
                            MessageTranslationState.Failed(error.message ?: "Translation failed"),
                        )
                    }
                }
            } finally {
                mutex.withLock {
                    if (active[message.id]?.first == key) active.remove(message.id)
                }
            }
        }
    }

    fun clear(messageId: Conversation.Message.Id) {
        scope.launch {
            mutex.withLock {
                active.remove(messageId)?.second?.cancel()
                mutableState.value = mutableState.value - messageId
            }
        }
    }

    private fun setState(messageId: Conversation.Message.Id, state: MessageTranslationState) {
        val next = LinkedHashMap(mutableState.value)
        next.remove(messageId)
        next[messageId] = state
        while (next.size > MAX_STATE_ENTRIES) next.remove(next.keys.first())
        mutableState.value = next
    }

    private companion object {
        const val MAX_STATE_ENTRIES = 512
    }
}

internal fun Conversation.Message.translatableText(): String = content.mapNotNull { item ->
    when (item) {
        is Conversation.Message.ContentItem.UserMessage -> item.text
        is Conversation.Message.ContentItem.AssistantMessage -> item.structured.fullText
        else -> null
    }
}.joinToString("\n").trim()

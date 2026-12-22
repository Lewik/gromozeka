package com.gromozeka.presentation.services

import com.gromozeka.client.TextTranslationClient
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.User
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import com.gromozeka.shared.utils.sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

internal class MessageTranslationController(
    private val client: TextTranslationClient,
    private val userId: User.Id,
    private val now: () -> Instant = { Clock.System.now() },
    private val freshFor: Duration = 2.minutes,
    private val cache: MessageTranslationCache = MessageTranslationCache(now = now),
) {
    init {
        require(freshFor.isPositive()) { "Message translation freshness must be positive" }
    }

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
            userId = userId,
            conversationId = conversationId,
            threadId = threadId,
            messageId = message.id,
            agentDefinitionId = agentDefinitionId,
            targetLanguage = targetLanguage,
            sourceFingerprint = "${message.author}\u0000$source".sha256(),
            contextRevision = contextRevision,
        )
        var cached = cache.get(key)
        mutex.withLock {
            visible[message.id] = key
            setState(
                message.id,
                cached?.let { MessageTranslationState.Ready(it.text) } ?: MessageTranslationState.Loading,
            )
        }
        try {
            while (true) {
                cached?.let { entry ->
                    val remainingFreshness = freshFor - (now() - entry.validatedAt)
                    if (remainingFreshness.isPositive()) delay(remainingFreshness)
                }
                try {
                    cached = revalidate(key, cached)
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (cached == null) {
                        publishFailure(message.id, key, cancelled)
                        awaitCancellation()
                    }
                    delay(freshFor)
                } catch (error: Throwable) {
                    if (cached == null) {
                        publishFailure(message.id, key, error)
                        awaitCancellation()
                    }
                    delay(freshFor)
                }
            }
        } finally {
            mutex.withLock {
                if (visible[message.id] == key) {
                    visible.remove(message.id)
                    mutableState.value = mutableState.value - message.id
                }
            }
        }
    }

    private suspend fun revalidate(
        key: MessageTranslationKey,
        cached: CachedMessageTranslation?,
    ): CachedMessageTranslation = queue.withPermit {
        val response = client.translate(TranslateConversationMessageRequest(
            conversationId = key.conversationId,
            threadId = key.threadId,
            messageId = key.messageId,
            agentDefinitionId = key.agentDefinitionId,
            targetLanguage = key.targetLanguage,
            knownValidator = cached?.validator,
        ))
        check(response.messageId == key.messageId && response.targetLanguage == key.targetLanguage) {
            "Translation response does not match its request"
        }
        val updated = if (response.notModified) {
            checkNotNull(cached) { "Translation response cannot be not-modified without a cached value" }
                .also { check(response.validator == it.validator) { "Translation validator changed without content" } }
                .copy(validatedAt = now())
        } else {
            CachedMessageTranslation(
                text = checkNotNull(response.text) { "Translation response is missing text" },
                validator = response.validator,
                validatedAt = now(),
            )
        }
        cache.put(key, updated)
        mutex.withLock {
            if (visible[key.messageId] == key) {
                setState(key.messageId, MessageTranslationState.Ready(updated.text))
            }
        }
        updated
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

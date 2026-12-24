package com.gromozeka.presentation.services

import com.gromozeka.client.TextTranslationClient
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.User
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import com.gromozeka.shared.utils.sha256
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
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
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

internal class MessageTranslationController(
    private val client: TextTranslationClient,
    private val userId: User.Id,
    private val translationScope: CoroutineScope,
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
    private val visible = mutableMapOf<Conversation.Message.Id, VisibleTranslation>()

    private class VisibleTranslation(val messageId: Conversation.Message.Id)

    /** Leaving the viewport removes queued work and UI state, but a sent request can still fill the cache. */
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
        val presentation = VisibleTranslation(message.id)
        mutex.withLock {
            visible[message.id] = presentation
            setState(
                message.id,
                cached?.let { MessageTranslationState.Ready(it.text) } ?: MessageTranslationState.Loading,
            )
        }
        try {
            while (true) {
                cached?.let { entry ->
                    val remaining = remainingFreshness(entry)
                    if (remaining.isPositive()) delay(remaining)
                }
                try {
                    val translated = revalidate(key, cached)
                    cached = translated
                    publishIfVisible(presentation, MessageTranslationState.Ready(translated.text))
                } catch (error: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (cached == null) {
                        publishIfVisible(presentation, MessageTranslationState.Failed(error.message ?: "Translation failed"))
                        awaitCancellation()
                    }
                    delay(freshFor)
                }
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (visible[message.id] === presentation) {
                        visible.remove(message.id)
                        mutableState.value = mutableState.value - message.id
                    }
                }
            }
        }
    }

    private fun remainingFreshness(entry: CachedMessageTranslation): Duration = freshFor - (now() - entry.validatedAt)

    private suspend fun revalidate(
        key: MessageTranslationKey,
        cached: CachedMessageTranslation?,
    ): CachedMessageTranslation {
        val viewportContext = currentCoroutineContext()
        queue.acquire()
        val request = try {
            translationScope.async {
                runCatching {
                    val latest = cache.get(key) ?: cached
                    if (latest != null && remainingFreshness(latest).isPositive()) {
                        latest
                    } else {
                        viewportContext.ensureActive()
                        translateAndCache(key, latest)
                    }
                }
            }
        } catch (error: Throwable) {
            queue.release()
            throw error
        }
        // Once sent, a request still owns the slot even when the viewport stops waiting for it.
        request.invokeOnCompletion { queue.release() }
        return request.await().getOrThrow()
    }

    private suspend fun translateAndCache(
        key: MessageTranslationKey,
        cached: CachedMessageTranslation?,
    ): CachedMessageTranslation {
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
        return updated
    }

    private suspend fun publishIfVisible(presentation: VisibleTranslation, state: MessageTranslationState) = mutex.withLock {
        if (visible[presentation.messageId] === presentation) setState(presentation.messageId, state)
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

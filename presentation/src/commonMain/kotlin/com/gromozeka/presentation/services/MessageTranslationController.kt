package com.gromozeka.presentation.services

import com.gromozeka.client.TextTranslationClient
import com.gromozeka.domain.model.Conversation
import com.gromozeka.remote.protocol.TranslationSourceBlock
import com.gromozeka.remote.protocol.TranslateTextRequest
import com.gromozeka.shared.utils.sha256
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private var revision = 0

    fun request(
        messages: List<Conversation.Message>,
        messageId: Conversation.Message.Id,
        targetLanguage: String,
    ) {
        val target = messages.firstOrNull { it.id == messageId } ?: return
        val source = target.translatableText().takeIf(String::isNotBlank) ?: return
        val key = MessageTranslationKey(messageId, targetLanguage, target.translationSourceHash(source))
        scope.launch {
            val job = currentCoroutineContext().job
            val shouldRun = mutex.withLock {
                cache.get(key)?.let { cached ->
                    active.remove(messageId)?.second?.cancel()
                    setState(messageId, MessageTranslationState.Ready(cached))
                    return@withLock false
                }
                if (active[messageId]?.first == key) return@withLock false
                active.remove(messageId)?.second?.cancel()
                active[messageId] = key to job
                setState(messageId, MessageTranslationState.Loading)
                true
            }
            if (!shouldRun) return@launch
            try {
                val translated = translate(messages, target, source, targetLanguage)
                mutex.withLock {
                    if (active[messageId]?.first == key) {
                        cache.put(key, translated)
                        setState(messageId, MessageTranslationState.Ready(translated))
                    }
                }
            } catch (error: Throwable) {
                mutex.withLock {
                    if (active[messageId]?.first == key) {
                        setState(
                            messageId,
                            MessageTranslationState.Failed(error.message ?: "Translation failed"),
                        )
                    }
                }
            } finally {
                mutex.withLock {
                    if (active[messageId]?.first == key) active.remove(messageId)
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

    private suspend fun translate(
        messages: List<Conversation.Message>,
        target: Conversation.Message,
        source: String,
        targetLanguage: String,
    ): String {
        require(source.length <= MAX_BLOCK_CHARACTERS) { "Message is too large to translate" }
        val targetIndex = messages.indexOfFirst { it.id == target.id }
        val context = buildContext(messages.take(targetIndex.coerceAtLeast(0)), targetLanguage)
        val blockId = target.translationBlockId()
        val requestRevision = mutex.withLock { revision++ }
        val response = client.translate(
            TranslateTextRequest(
                sessionId = "chat-${target.conversationId.value.sha256().take(32)}",
                revision = requestRevision,
                targetLanguage = targetLanguage,
                context = context,
                blocks = listOf(TranslationSourceBlock(
                    id = blockId,
                    text = source,
                    speaker = target.translationSpeakerLabel(),
                )),
            ),
        )
        check(response.revision == requestRevision && response.targetLanguage == targetLanguage) {
            "Translation response does not match its request"
        }
        check(response.blocks.size == 1 && response.blocks.single().id == blockId) {
            "Translation response contains unexpected blocks"
        }
        return response.blocks.single().text
    }

    private suspend fun buildContext(
        candidates: List<Conversation.Message>,
        targetLanguage: String,
    ): List<TranslationSourceBlock> = mutex.withLock {
        var characters = 0
        candidates.asReversed().mapNotNull { message ->
            val text = message.translatableText().takeIf { it.isNotBlank() && it.length <= MAX_BLOCK_CHARACTERS }
                ?: return@mapNotNull null
            if (characters + text.length > MAX_CONTEXT_CHARACTERS) return@mapNotNull null
            characters += text.length
            val key = MessageTranslationKey(message.id, targetLanguage, message.translationSourceHash(text))
            TranslationSourceBlock(
                id = message.translationBlockId(),
                text = text,
                previousTranslation = cache.get(key),
                speaker = message.translationSpeakerLabel(),
            )
        }.take(MAX_CONTEXT_MESSAGES).asReversed()
    }

    private companion object {
        const val MAX_STATE_ENTRIES = 512
        const val MAX_BLOCK_CHARACTERS = 12_000
        const val MAX_CONTEXT_CHARACTERS = 120_000
        const val MAX_CONTEXT_MESSAGES = 64
    }
}

internal fun Conversation.Message.translatableText(): String = content.mapNotNull { item ->
    when (item) {
        is Conversation.Message.ContentItem.UserMessage -> item.text
        is Conversation.Message.ContentItem.AssistantMessage -> item.structured.fullText
        else -> null
    }
}.joinToString("\n").trim()

private fun Conversation.Message.translationBlockId(): String = "m:${id.value.sha256()}"

private fun Conversation.Message.translationSpeakerLabel(): String? =
    author?.displayName?.trim()?.take(256)?.takeIf(String::isNotEmpty)

private fun Conversation.Message.translationSourceHash(text: String): String =
    "${translationSpeakerLabel().orEmpty()}\u0000$text".sha256()

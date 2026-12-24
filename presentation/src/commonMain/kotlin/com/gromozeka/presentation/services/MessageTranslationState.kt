package com.gromozeka.presentation.services

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.User
import com.gromozeka.shared.utils.sha256
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

internal data class MessageTranslationKey(
    val userId: User.Id,
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val messageId: Conversation.Message.Id,
    val agentDefinitionId: AgentDefinition.Id,
    val targetLanguage: String,
    val sourceFingerprint: String,
    val contextRevision: String,
)

internal data class CachedMessageTranslation(
    val text: String,
    val validator: String,
    val validatedAt: Instant,
)

internal class MessageTranslationCache(
    private val maxEntries: Int = 512,
    private val maxCharacters: Int = 2_000_000,
    private val retention: Duration = 24.hours,
    private val now: () -> Instant = { Clock.System.now() },
) {
    init {
        require(maxEntries > 0) { "Message translation cache must retain at least one entry" }
        require(maxCharacters > 0) { "Message translation cache character budget must be positive" }
        require(retention.isPositive()) { "Message translation cache retention must be positive" }
    }

    private val mutex = Mutex()
    private val entries = linkedMapOf<MessageTranslationKey, CachedMessageTranslation>()
    private var cachedCharacters = 0

    suspend fun get(key: MessageTranslationKey): CachedMessageTranslation? = mutex.withLock {
        pruneExpired(now())
        val entry = entries.remove(key) ?: return@withLock null
        entries[key] = entry
        entry
    }

    suspend fun put(key: MessageTranslationKey, value: CachedMessageTranslation) = mutex.withLock {
        pruneExpired(now())
        entries.remove(key)?.let { cachedCharacters -= it.text.length }
        entries[key] = value
        cachedCharacters += value.text.length
        while (entries.size > maxEntries || cachedCharacters > maxCharacters) {
            val oldest = entries.entries.firstOrNull() ?: break
            entries.remove(oldest.key)
            cachedCharacters -= oldest.value.text.length
        }
    }

    private fun pruneExpired(currentTime: Instant) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (currentTime - entry.value.validatedAt < retention) continue
            cachedCharacters -= entry.value.text.length
            iterator.remove()
        }
    }
}

internal sealed interface MessageTranslationState {
    data object Loading : MessageTranslationState
    data class Ready(val text: String) : MessageTranslationState
    data class Failed(val message: String) : MessageTranslationState
}

/**
 * Stable per-message prefix identities for the locally loaded canonical history.
 * Appending later messages leaves earlier translation keys unchanged; prepends and edits
 * invalidate the affected message and every later message.
 */
internal fun messageTranslationContextRevisions(
    messages: List<Conversation.Message>,
): Map<Conversation.Message.Id, String> {
    var prefix = "message-translation-context-v1".sha256()
    return buildMap {
        messages.forEach { message ->
            prefix = "$prefix\u0000${Json.encodeToString(message)}".sha256()
            put(message.id, prefix)
        }
    }
}

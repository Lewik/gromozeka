package com.gromozeka.presentation.services

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.shared.utils.sha256
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class MessageTranslationKey(
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val messageId: Conversation.Message.Id,
    val agentDefinitionId: AgentDefinition.Id,
    val targetLanguage: String,
    val sourceFingerprint: String,
    val contextRevision: String,
)

internal sealed interface MessageTranslationState {
    data object Loading : MessageTranslationState
    data class Ready(val text: String) : MessageTranslationState
    data class Failed(val message: String) : MessageTranslationState
}

internal class MessageTranslationCache(
    private val maxEntries: Int = 512,
    private val maxCharacters: Int = 1_000_000,
) {
    init {
        require(maxEntries > 0 && maxCharacters > 0)
    }

    private val values = linkedMapOf<MessageTranslationKey, String>()
    private var characters = 0

    fun get(key: MessageTranslationKey): String? {
        val value = values.remove(key) ?: return null
        values[key] = value
        return value
    }

    fun put(key: MessageTranslationKey, value: String) {
        values.remove(key)?.let { characters -= it.length }
        values[key] = value
        characters += value.length
        while (values.size > maxEntries || characters > maxCharacters) {
            val oldest = values.entries.firstOrNull() ?: break
            values.remove(oldest.key)
            characters -= oldest.value.length
        }
    }

    internal val size: Int get() = values.size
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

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

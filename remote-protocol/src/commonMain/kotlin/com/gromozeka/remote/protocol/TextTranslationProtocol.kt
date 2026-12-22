package com.gromozeka.remote.protocol

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiUsage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val textTranslationLanguagePattern = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")

@Serializable
@SerialName("translate_conversation_message")
data class TranslateConversationMessageRequest(
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val messageId: Conversation.Message.Id,
    val agentDefinitionId: AgentDefinition.Id,
    val targetLanguage: String,
) : ClientRequest {
    init {
        require(targetLanguage.matches(textTranslationLanguagePattern)) {
            "Invalid text translation language"
        }
    }
}

@Serializable
@SerialName("conversation_message_translated")
data class ConversationMessageTranslatedResponse(
    val messageId: Conversation.Message.Id,
    val targetLanguage: String,
    val text: String,
    val usage: AiUsage? = null,
) : ServerResponse {
    init {
        require(targetLanguage.matches(textTranslationLanguagePattern)) {
            "Invalid text translation language"
        }
        require(text.isNotBlank() && text.length <= MAX_TRANSLATION_CHARACTERS) {
            "Invalid text translation output"
        }
    }

    companion object {
        const val MAX_TRANSLATION_CHARACTERS: Int = 64_000
    }
}

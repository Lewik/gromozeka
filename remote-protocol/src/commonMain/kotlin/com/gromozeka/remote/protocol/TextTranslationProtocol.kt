package com.gromozeka.remote.protocol

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiUsage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val textTranslationLanguagePattern = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")
private val validatorPattern = Regex("[a-f0-9]{64}")

object TextTranslationTimeouts {
    const val QUEUE_WAIT_MILLIS = 180_000L
    const val MODEL_CALL_MILLIS = 180_000L
    private const val CLIENT_MARGIN_MILLIS = 20_000L
    const val CLIENT_REQUEST_MILLIS = QUEUE_WAIT_MILLIS + MODEL_CALL_MILLIS + CLIENT_MARGIN_MILLIS
}

@Serializable
@SerialName("translate_conversation_message")
data class TranslateConversationMessageRequest(
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val messageId: Conversation.Message.Id,
    val agentDefinitionId: AgentDefinition.Id,
    val targetLanguage: String,
    val knownValidator: String? = null,
) : ClientRequest {
    init {
        require(targetLanguage.matches(textTranslationLanguagePattern)) {
            "Invalid text translation language"
        }
        require(knownValidator == null || knownValidator.matches(validatorPattern)) {
            "Invalid text translation validator"
        }
    }
}

@Serializable
@SerialName("conversation_message_translated")
data class ConversationMessageTranslatedResponse(
    val messageId: Conversation.Message.Id,
    val targetLanguage: String,
    val text: String? = null,
    val validator: String,
    val notModified: Boolean = false,
    val usage: AiUsage? = null,
) : ServerResponse {
    init {
        require(targetLanguage.matches(textTranslationLanguagePattern)) {
            "Invalid text translation language"
        }
        require(validator.matches(validatorPattern)) {
            "Invalid text translation validator"
        }
        require(
            if (notModified) text == null && usage == null
            else text != null && text.isNotBlank() && text.length <= MAX_TRANSLATION_CHARACTERS
        ) {
            "Invalid text translation output"
        }
    }

    companion object {
        const val MAX_TRANSLATION_CHARACTERS: Int = 64_000
    }
}

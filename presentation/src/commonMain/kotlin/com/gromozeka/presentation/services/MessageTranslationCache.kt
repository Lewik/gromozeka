package com.gromozeka.presentation.services

import com.gromozeka.domain.model.Conversation

internal data class MessageTranslationKey(
    val messageId: Conversation.Message.Id,
    val targetLanguage: String,
    val sourceHash: String,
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
    private val entries = linkedMapOf<MessageTranslationKey, String>()
    private var characters = 0

    init {
        require(maxEntries > 0 && maxCharacters > 0)
    }

    fun get(key: MessageTranslationKey): String? {
        val value = entries.remove(key) ?: return null
        entries[key] = value
        return value
    }

    fun put(key: MessageTranslationKey, value: String) {
        entries.remove(key)?.let { characters -= it.length }
        entries[key] = value
        characters += value.length
        trim()
    }

    val size: Int get() = entries.size
    val characterCount: Int get() = characters

    private fun trim() {
        while (entries.size > maxEntries || characters > maxCharacters) {
            val oldest = entries.entries.firstOrNull() ?: break
            entries.remove(oldest.key)
            characters -= oldest.value.length
        }
    }
}

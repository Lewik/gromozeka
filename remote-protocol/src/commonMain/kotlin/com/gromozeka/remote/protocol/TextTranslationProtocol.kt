package com.gromozeka.remote.protocol

import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.AiUsage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val textTranslationIdPattern = Regex("[A-Za-z0-9._:-]{1,128}")
private val textTranslationLanguagePattern = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")

@Serializable
data class TranslationSourceBlock(
    val id: String,
    val text: String,
    val previousTranslation: String? = null,
    val speaker: String? = null,
) {
    init {
        require(textTranslationIdPattern.matches(id)) { "Invalid Text translation block id" }
        require(text.isNotBlank() && text.length <= 12_000) { "Invalid Text translation source block size" }
        require(previousTranslation == null || previousTranslation.length <= 64_000) {
            "Previous text translation is too large"
        }
        require(speaker == null || speaker.isNotBlank() && speaker.length <= 256) {
            "Invalid text translation speaker label"
        }
    }
}

private val TranslationSourceBlock.estimatedCharacters: Int
    get() = text.length + (previousTranslation?.length ?: 0) + (speaker?.length ?: 0)

@Serializable
@SerialName("translate_text")
data class TranslateTextRequest(
    val sessionId: String,
    val revision: Int,
    val targetLanguage: String,
    val context: List<TranslationSourceBlock>,
    val blocks: List<TranslationSourceBlock>,
    val runtimeSelection: AiRuntimeSelection? = null,
) : ClientRequest {
    init {
        require(textTranslationIdPattern.matches(sessionId)) { "Invalid Text translation session id" }
        require(revision >= 0) { "Invalid Text translation revision" }
        require(textTranslationLanguagePattern.matches(targetLanguage)) { "Invalid Text translation language" }
        require(context.size <= 1_024 && blocks.size in 1..32) { "Invalid Text translation block count" }
        val allBlocks = context + blocks
        require(allBlocks.map { it.id }.distinct().size == allBlocks.size) { "Duplicate Text translation block ids" }
        require(context.sumOf { it.estimatedCharacters } <= 200_000) {
            "Text translation context is too large"
        }
        require(blocks.sumOf { it.text.length } <= 12_000) { "Text translation batch is too large" }
        require(allBlocks.sumOf { it.estimatedCharacters } <= 224_000) {
            "Text translation input is too large"
        }
    }
}

@Serializable
data class TranslatedTextBlock(val id: String, val text: String) {
    init {
        require(textTranslationIdPattern.matches(id)) { "Invalid translated text block id" }
        require(text.isNotBlank() && text.length <= 64_000) { "Invalid translated text block size" }
    }
}

@Serializable
@SerialName("text_translated")
data class TextTranslatedResponse(
    val revision: Int,
    val targetLanguage: String,
    val blocks: List<TranslatedTextBlock>,
    val usage: AiUsage? = null,
) : ServerResponse

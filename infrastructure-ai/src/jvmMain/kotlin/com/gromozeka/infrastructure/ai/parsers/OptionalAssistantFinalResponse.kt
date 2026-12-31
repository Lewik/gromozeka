package com.gromozeka.infrastructure.ai.parsers

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.gromozeka.domain.model.ai.AiResponseFormat
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.allowsSilentCompletion
import kotlinx.serialization.json.JsonObject

/** Classifies the terminal provider envelope before it can become a chat message. */
object OptionalAssistantFinalResponse {
    private val json = ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun classify(
        format: AiResponseFormat,
        outcome: AiStepOutcome,
        finalTexts: () -> List<String>,
        hasOtherOutput: () -> Boolean = { false },
    ): AiStepOutcome {
        if (format !is AiResponseFormat.JsonSchema || !format.allowsSilentCompletion) return outcome
        if (outcome == AiStepOutcome.TOOL_CALLS || outcome == AiStepOutcome.CONTINUE) {
            require(finalTexts().none { parse(it)?.get("fullText")?.isNull == true }) {
                "Silent completion cannot accompany tool calls or a non-final response"
            }
            return outcome
        }
        if (outcome != AiStepOutcome.COMPLETE) return outcome

        val answer = finalTexts().singleOrNull()?.let(::parse)
        require(answer != null && answer.isObject) { "Expected one complete structured assistant answer" }
        val properties = (format.schema.getValue("properties") as JsonObject).keys
        require(answer.fieldNames().asSequence().toSet() == properties &&
            answer["ttsText"].isTextual && answer["voiceTone"].isTextual && answer["attentionRequested"].isBoolean &&
            (answer["suggestedReplies"]?.let { it.isArray && it.all(JsonNode::isTextual) } != false)
        ) { "Invalid structured assistant answer fields" }

        val fullText = answer["fullText"]
        if (!fullText.isNull) {
            require(fullText.isTextual && fullText.textValue().isNotBlank()) { "Expected nonblank fullText or explicit JSON null" }
            return outcome
        }
        require(answer["ttsText"].textValue().isEmpty() && answer["voiceTone"].textValue().isEmpty() &&
            !answer["attentionRequested"].booleanValue() && (answer["suggestedReplies"]?.size() ?: 0) == 0 && !hasOtherOutput()
        ) { "Silent completion cannot accompany user-facing output or actions" }
        return AiStepOutcome.SILENT
    }

    private fun parse(raw: String): JsonNode? = try {
        json.readTree(raw)
    } catch (_: JsonProcessingException) {
        // The provider response may contain private text; the caller reports a fixed diagnostic.
        null
    }
}

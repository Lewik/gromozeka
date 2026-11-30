package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiRequestTokenEstimate
import com.gromozeka.domain.model.ai.AiRequestTokenEstimationUnavailableException
import com.gromozeka.domain.model.ai.PortableAiRequestTokenEstimator
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class OpenAiProviderStateTokenEstimator(
    private val provider: String,
    private val connectionId: String,
    private val modelConfigurationId: String,
    private val modelName: String,
) : PortableAiRequestTokenEstimator() {
    override val id: String = "portable-visible-context-v3+${OpenAiProviderStateTokenEstimate.ID}"

    override fun providerStateTokens(checkpoint: Conversation.Message.ContentItem.ContextCompactionResult): Int {
        checkpoint.providerScope?.let { scope ->
            require(scope.provider == provider && scope.connectionId == connectionId &&
                scope.modelConfigurationId == modelConfigurationId && scope.modelName == modelName) {
                "OpenAI provider state belongs to another provider, connection or model"
            }
        }
        val payload = checkpoint.payload as? Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState
            ?: error("OpenAI provider-state token estimation requires opaque provider state")
        return OpenAiProviderStateTokenEstimate.state(payload.state)
    }
}

/** Local estimate for replayable OpenAI Responses state when provider counting is unavailable. */
object OpenAiProviderStateTokenEstimate {
    const val ID: String = "openai-provider-state-v1"

    fun state(state: JsonObject): Int {
        val window = state["replay_window"] as? JsonArray
        val replayItem = state["replay_item"] as? JsonObject
        require((window != null) xor (replayItem != null)) {
            "OpenAI provider state must contain exactly one replay window or replay item"
        }
        val retained = state["retained_input"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        require(window == null || retained.isEmpty()) {
            "OpenAI replay window cannot contain separate retained input"
        }
        val items = window?.map { it.jsonObject } ?: listOf(requireNotNull(replayItem)) + retained
        return checked(items.sumOf { itemTokens(it).toLong() })
    }

    fun itemTokens(item: JsonObject): Int = checked(elementTokens(item, fieldName = null))

    private fun elementTokens(value: JsonElement, fieldName: String?): Long = when (value) {
        JsonNull -> 0L
        is JsonArray -> value.sumOf { elementTokens(it, fieldName = null) }
        is JsonPrimitive -> primitiveTokens(value, fieldName)
        is JsonObject -> objectTokens(value)
    }

    private fun objectTokens(value: JsonObject): Long = when (val type = value["type"]?.jsonPrimitive?.contentOrNull) {
        "compaction", "compaction_summary" -> compactionTokens(value.encryptedContent(type)).toLong()
        "reasoning" -> value["encrypted_content"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?.let { reasoningTokens(it).toLong() }
            ?: 0L
        "encrypted_content" -> encryptedFunctionOutputTokens(value.encryptedContent(type)).toLong()
        "input_image", "image", "computer_screenshot" -> AiRequestTokenEstimate.IMAGE_INPUT_TOKENS.toLong()
        "image_generation_call" -> {
            val generated = value["result"]?.jsonPrimitive?.contentOrNull
            val image = if (generated.isNullOrBlank()) 0L else AiRequestTokenEstimate.IMAGE_INPUT_TOKENS.toLong()
            image + value.entries.filterNot { it.key in METADATA_KEYS || it.key == "result" }
                .sumOf { (key, child) -> elementTokens(child, key) }
        }
        "input_file" -> unavailable("Local OpenAI provider-state estimation does not support retained input files")
        "input_audio", "audio" -> unavailable("Local OpenAI provider-state estimation does not support retained audio")
        else -> value.entries.filterNot { it.key in METADATA_KEYS }
            .sumOf { (key, child) -> elementTokens(child, key) }
    }

    private fun primitiveTokens(value: JsonPrimitive, fieldName: String?): Long {
        if (!value.isString) return AiRequestTokenEstimate.text(value.content).toLong()
        val content = value.content
        if (fieldName in BINARY_FIELDS || content.startsWith("data:", ignoreCase = true)) {
            unavailable("Unrecognized binary payload in retained OpenAI provider state: $fieldName")
        }
        return AiRequestTokenEstimate.text(content).toLong()
    }

    private fun JsonObject.encryptedContent(type: String): String =
        get("encrypted_content")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: error("OpenAI $type item has no encrypted content")

    private fun reasoningTokens(encodedContent: String): Int {
        val decodedBytes = encodedContent.length.toLong() * 3 / 4
        return checked((decodedBytes - REASONING_ENVELOPE_BYTES).coerceAtLeast(0).let(::bytesToTokens))
    }

    private fun compactionTokens(encodedContent: String): Int =
        checked(ceilDiv(encodedContent.length.toLong(), COMPACTION_CIPHERTEXT_BYTES_PER_TOKEN))

    private fun encryptedFunctionOutputTokens(encodedContent: String): Int {
        val visibleBytes = ceilDiv(encodedContent.length.toLong() * 9, 16)
        return checked(bytesToTokens(visibleBytes))
    }

    private fun bytesToTokens(bytes: Long): Long = ceilDiv(bytes, BYTES_PER_TOKEN)

    private fun ceilDiv(value: Long, divisor: Long): Long =
        if (value == 0L) 0L else Math.addExact(value, divisor - 1) / divisor

    private fun unavailable(message: String): Nothing =
        throw AiRequestTokenEstimationUnavailableException(message)

    private fun checked(tokens: Long): Int {
        require(tokens in 0..Int.MAX_VALUE.toLong()) { "OpenAI provider state is too large to estimate" }
        return tokens.toInt()
    }

    private val METADATA_KEYS = setOf(
        "id", "type", "call_id", "status", "created_by", "caller", "annotations", "logprobs", "signature",
    )
    private val BINARY_FIELDS = setOf("encrypted_content", "file_data", "audio_url")
    private const val REASONING_ENVELOPE_BYTES = 650L
    private const val BYTES_PER_TOKEN = 4L
    private const val COMPACTION_CIPHERTEXT_BYTES_PER_TOKEN = 12L
}

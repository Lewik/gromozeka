package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiDocumentInputTokenEstimate
import com.gromozeka.domain.model.ai.AiRequestTokenEstimate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object OpenAiChatTokenEstimate {
    fun input(
        body: JsonObject,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int = AiRequestTokenEstimate::imageTokens,
        imageDimensionsBySource: Map<String, Conversation.Message.ImageDimensions> = emptyMap(),
    ): Int = checked(
        (body.getValue("messages") as JsonArray).sumOf { message ->
            message(message.jsonObject, imageTokens, imageDimensionsBySource).toLong()
        } + listOf("tools", "tool_choice", "response_format").sumOf { key ->
            body[key]?.takeUnless { it == JsonNull }?.let { AiRequestTokenEstimate.text(it.toString()).toLong() } ?: 0L
        } + 8
    )

    fun output(messages: List<JsonObject>): Int = checked(messages.sumOf { message(it).toLong() })

    private fun message(
        message: JsonObject,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int = AiRequestTokenEstimate::imageTokens,
        imageDimensionsBySource: Map<String, Conversation.Message.ImageDimensions> = emptyMap(),
    ): Int {
        val blocks = message["thinking_blocks"]
        val withoutOpaqueThinking = if (blocks == null || blocks == JsonNull) message else {
            require(blocks is JsonArray) { "Chat thinking_blocks must be an array" }
            // Ciphertext/signatures are not tokenizer text. Compatible hidden reasoning is
            // accounted for by measured usage calibration, never by encrypted byte length.
            val readable = blocks.mapNotNull { value ->
                val block = value.jsonObject
                when (block["type"]?.jsonPrimitive?.contentOrNull) {
                    "thinking" -> JsonObject(mapOf(
                        "type" to JsonPrimitive("thinking"),
                        "thinking" to block.getValue("thinking"),
                    ))
                    "reasoning", "redacted_thinking" -> null
                    else -> error("Unsupported Chat thinking block type")
                }
            }
            JsonObject(message - "thinking_blocks" + if (readable.isEmpty()) emptyMap()
                else mapOf("thinking_blocks" to JsonArray(readable)))
        }
        val sanitized = sanitizeMedia(withoutOpaqueThinking, imageTokens, imageDimensionsBySource)
        return checked(AiRequestTokenEstimate.text(sanitized.value.toString()).toLong() + sanitized.mediaTokens + 4)
    }

    private fun sanitizeMedia(
        value: JsonElement,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int,
        imageDimensionsBySource: Map<String, Conversation.Message.ImageDimensions>,
    ): Sanitized = when (value) {
        JsonNull, is JsonPrimitive -> Sanitized(value, 0)
        is JsonArray -> {
            val children = value.map { sanitizeMedia(it, imageTokens, imageDimensionsBySource) }
            Sanitized(JsonArray(children.map(Sanitized::value)), children.sumOf(Sanitized::mediaTokens))
        }
        is JsonObject -> when (value["type"]?.jsonPrimitive?.contentOrNull) {
            "image_url" -> {
                val image = value["image_url"]?.jsonObject
                    ?: error("Chat image_url content has no image URL object")
                val source = image["url"]?.jsonPrimitive?.contentOrNull
                    ?: error("Chat image_url content has no URL")
                val detail = image["detail"]?.jsonPrimitive?.contentOrNull ?: "auto"
                if (detail != "auto") {
                    throw com.gromozeka.domain.model.ai.AiRequestTokenEstimationUnavailableException(
                        "Local OpenAI image estimation supports only detail=auto, got $detail"
                    )
                }
                val dimensions = imageDimensionsBySource["image_url:$source"]
                Sanitized(
                    JsonObject(value + ("image_url" to JsonObject(image + ("url" to JsonPrimitive(""))))),
                    imageTokens(dimensions).toLong(),
                )
            }
            "file", "input_file" -> sanitizeDocument(value)
            else -> {
                val children = value.mapValues { (_, child) ->
                    sanitizeMedia(child, imageTokens, imageDimensionsBySource)
                }
                Sanitized(
                    JsonObject(children.mapValues { it.value.value }),
                    children.values.sumOf(Sanitized::mediaTokens),
                )
            }
        }
    }

    private fun sanitizeDocument(value: JsonObject): Sanitized {
        val nested = value["file"] as? JsonObject
        val data = value["file_data"]?.jsonPrimitive?.contentOrNull
            ?: nested?.get("file_data")?.jsonPrimitive?.contentOrNull
        val fileName = value["filename"]?.jsonPrimitive?.contentOrNull
            ?: value["file_name"]?.jsonPrimitive?.contentOrNull
            ?: nested?.get("filename")?.jsonPrimitive?.contentOrNull
            ?: ""
        val declaredMediaType = value["media_type"]?.jsonPrimitive?.contentOrNull
            ?: nested?.get("media_type")?.jsonPrimitive?.contentOrNull
        val tokens = when {
            data?.startsWith("data:", ignoreCase = true) == true ->
                AiDocumentInputTokenEstimate.dataUrlTokens(data)
            data != null -> AiDocumentInputTokenEstimate.tokens(
                declaredMediaType ?: AiDocumentInputTokenEstimate.inferMediaType(fileName),
                AiDocumentInputTokenEstimate.decodedBase64Bytes(data),
            )
            else -> AiDocumentInputTokenEstimate.tokens(
                declaredMediaType ?: AiDocumentInputTokenEstimate.inferMediaType(fileName),
                null,
            )
        }
        val sanitized = when {
            nested != null && data != null -> JsonObject(value + ("file" to JsonObject(
                nested + ("file_data" to JsonPrimitive("")),
            )))
            data != null -> JsonObject(value + ("file_data" to JsonPrimitive("")))
            else -> value
        }
        return Sanitized(sanitized, tokens.toLong())
    }

    private fun checked(tokens: Long): Int {
        require(tokens in 0..Int.MAX_VALUE.toLong()) { "Chat request is too large to estimate" }
        return tokens.toInt()
    }

    private data class Sanitized(val value: JsonElement, val mediaTokens: Long)
}

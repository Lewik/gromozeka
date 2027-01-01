package com.gromozeka.infrastructure.ai.openai.subscription

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiAssistantMessage
import com.gromozeka.domain.model.ai.AI_PROVIDER_MANAGED_TOOL_METADATA_KEY
import com.gromozeka.domain.model.ai.AiContextUsage
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiResponseFormat
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.AiUsage
import com.gromozeka.infrastructure.ai.openai.OpenAiProviderStateTokenEstimate
import com.gromozeka.infrastructure.ai.parsers.AssistantResponseParser
import com.gromozeka.infrastructure.ai.parsers.OptionalAssistantFinalResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.springframework.stereotype.Component

@Component
class OpenAiSubscriptionResponseMapper {
    private val json = Json { ignoreUnknownKeys = true }

    fun toRuntimeResponse(
        outputItems: List<JsonObject>,
        completed: OpenAiSubscriptionCompletedResponse?,
        conversationKey: String,
        connectionId: String,
        modelConfigurationId: String,
        modelName: String,
        assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
        measureCompactionOutput: Boolean = true,
        responseFormat: AiResponseFormat = AiResponseFormat.Text,
    ): AiRuntimeResponse {
        val providerOutcome = when {
            completed?.status == "incomplete" -> AiStepOutcome.INCOMPLETE
            completed?.status != "completed" -> AiStepOutcome.FAILED
            outputItems.any { item -> (item["content"] as? JsonArray).orEmpty().any {
                (it as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "refusal"
            } } -> AiStepOutcome.REFUSED
            outputItems.any { it["type"]?.jsonPrimitive?.contentOrNull == "function_call" && !it.isStandaloneWebCall() } -> AiStepOutcome.TOOL_CALLS
            outputItems.any { it.isStandaloneWebCall() } -> AiStepOutcome.CONTINUE
            outputItems.lastOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "message" }
                ?.get("phase")?.jsonPrimitive?.contentOrNull == "commentary" -> AiStepOutcome.CONTINUE
            else -> AiStepOutcome.COMPLETE
        }
        val outcome = OptionalAssistantFinalResponse.classify(
            responseFormat,
            providerOutcome,
            finalTexts = {
                outputItems.filter { item ->
                    item["type"] == JsonPrimitive("message") && item["role"] == JsonPrimitive("assistant") &&
                        (providerOutcome != AiStepOutcome.COMPLETE || item["phase"] != JsonPrimitive("commentary"))
                }.flatMap { it.outputTexts() }
            },
            hasOtherOutput = {
                outputItems.any { item ->
                    when (item["type"]?.jsonPrimitive?.contentOrNull) {
                        "reasoning", "compaction_summary", "compaction" -> false
                        "message" -> item["phase"] == JsonPrimitive("commentary") ||
                            item["role"] != JsonPrimitive("assistant") || (item["content"] as? JsonArray).orEmpty().any {
                                val part = it as? JsonObject
                                part == null || part["type"]?.jsonPrimitive?.contentOrNull !in setOf("text", "output_text") ||
                                    (part["annotations"] as? JsonArray).orEmpty().isNotEmpty()
                            }
                        else -> true
                    }
                }
            },
        )
        val usage = completed?.usage?.toAiUsage()
        val compactionOutputUpperBound = usage?.totalOutputTokens?.takeIf { measureCompactionOutput &&
            outputItems.count { item ->
                item["type"] in listOf(JsonPrimitive("compaction"), JsonPrimitive("compaction_summary"))
            } == 1
        }
        val messages = outputItems.filter { item ->
            val type = item["type"]?.jsonPrimitive?.contentOrNull
            when {
                outcome == AiStepOutcome.SILENT -> type == "compaction" || type == "compaction_summary"
                outcome.isFailure || outcome == AiStepOutcome.REFUSED -> type != "function_call"
                else -> true
            }
        }.mapNotNull {
            toAssistantMessage(
                item = it,
                assistantResponseFormat = assistantResponseFormat,
                connectionId = connectionId,
                modelConfigurationId = modelConfigurationId,
                modelName = modelName,
                progress = outcome != AiStepOutcome.COMPLETE,
                compactionOutputUpperBound = compactionOutputUpperBound,
            )
        }
        val webSearchSourceUrls = outputItems
            .filter { it["type"]?.jsonPrimitive?.contentOrNull == "web_search_call" }
            .flatMap { it.webSearchSourceUrls() }

        return AiRuntimeResponse(
            messages = appendWebSearchSources(messages, webSearchSourceUrls),
            usage = usage,
            contextUsage = usage?.takeIf { outputItems.none { item -> item["type"] in listOf(JsonPrimitive("compaction"), JsonPrimitive("compaction_summary")) } }
                ?.let { AiContextUsage(it.totalInputTokens, it.totalOutputTokens) },
            finishReason = completed?.incompleteDetails?.get("reason")?.jsonPrimitive?.contentOrNull ?: completed?.status,
            outcome = outcome,
            providerMetadata = buildMap {
                put("provider", AiConnection.Kind.OPENAI_SUBSCRIPTION.name)
                put("connectionId", connectionId)
                put("modelConfigurationId", modelConfigurationId)
                put("model", modelName)
                put("conversationKey", conversationKey)
                completed?.id?.let { put("responseId", it) }
            },
        )
    }

    fun parseCompletedResponse(jsonObject: JsonObject): OpenAiSubscriptionCompletedResponse {
        return json.decodeFromJsonElement(OpenAiSubscriptionCompletedResponse.serializer(), jsonObject)
    }

    fun extractErrorMessage(body: String): String {
        val trimmed = body.trim()
        val payload = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return trimmed
        val errorObject = payload["error"] as? JsonObject
        val code = errorObject?.get("code")?.jsonPrimitive?.contentOrNull
        val message = errorObject?.get("message")?.jsonPrimitive?.contentOrNull
        val detail = payload["detail"]?.textOrNull()
        val topLevelMessage = payload["message"]?.textOrNull()
        val errorText = payload["error"]?.textOrNull()
        return listOfNotNull(code, message, detail, topLevelMessage, errorText)
            .joinToString(": ")
            .ifBlank { trimmed }
    }

    private fun toAssistantMessage(
        item: JsonObject,
        assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
        connectionId: String,
        modelConfigurationId: String,
        modelName: String,
        progress: Boolean,
        compactionOutputUpperBound: Int?,
    ): AiAssistantMessage? {
        return when (item["type"]?.jsonPrimitive?.contentOrNull) {
            "message" -> item.toOutputMessage(assistantResponseFormat, progress)
            "function_call" -> item.toToolCall()
            "reasoning" -> item.toReasoningMessage()
            "compaction_summary", "compaction" -> item.toCompactionResultMessage(
                connectionId = connectionId,
                modelConfigurationId = modelConfigurationId,
                modelName = modelName,
                outputTokenUpperBound = compactionOutputUpperBound,
            )
            else -> AiAssistantMessage(
                content = listOf(AssistantResponseParser.providerBlock(item)),
                metadata = mapOf("openaiSubscriptionProviderItems" to JsonArray(listOf(item))),
            )
        }
    }

    private fun JsonObject.outputTexts(): List<String> = when (val content = this["content"]) {
        is JsonPrimitive -> listOfNotNull(content.takeIf { it.isString }?.content)
        is JsonArray -> content.filterIsInstance<JsonObject>().mapNotNull { part ->
            when (part["type"]?.jsonPrimitive?.contentOrNull) {
                "output_text", "text" -> (part["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                else -> null
            }
        }
        else -> emptyList()
    }

    private fun JsonObject.toOutputMessage(
        assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
        progress: Boolean,
    ): AiAssistantMessage? {
        if (this["role"]?.jsonPrimitive?.contentOrNull != "assistant") return null
        val isProgress = progress || this["phase"]?.jsonPrimitive?.contentOrNull == "commentary"

        val blocks = buildList {
            when (val content = this@toOutputMessage["content"]) {
                is JsonPrimitive -> {
                    val text = content.contentOrNull?.trim().orEmpty()
                    if (text.isNotBlank()) {
                        add(assistantBlock(text, assistantResponseFormat, progress = isProgress))
                    }
                }

                is JsonArray -> {
                    content.forEach { part ->
                        val partObject = part as? JsonObject ?: return@forEach
                        when (partObject["type"]?.jsonPrimitive?.contentOrNull) {
                            "output_text", "text" -> {
                                val text = partObject["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                if (text.isNotBlank()) {
                                    add(
                                        assistantBlock(
                                            text = text,
                                            assistantResponseFormat = assistantResponseFormat,
                                            webCitations = partObject.webCitations(),
                                            progress = isProgress,
                                        )
                                    )
                                }
                            }

                            "refusal" -> {
                                val text = partObject["refusal"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                if (text.isNotBlank()) {
                                    add(plainAssistantBlock(text))
                                }
                            }
                        }
                    }
                }

                else -> Unit
            }
        }

        if (blocks.isEmpty()) return null

        return AiAssistantMessage(
            content = blocks,
            metadata = buildMap {
                this@toOutputMessage["id"]?.jsonPrimitive?.contentOrNull?.let { put("messageId", it) }
                this@toOutputMessage["phase"]?.jsonPrimitive?.contentOrNull?.let { put("phase", it) }
            },
        )
    }

    private fun JsonObject.toToolCall(): AiAssistantMessage {
        val callId = this["call_id"]?.jsonPrimitive?.contentOrNull
            ?: error("Function call is missing call_id")
        val name = this["name"]?.jsonPrimitive?.contentOrNull
            ?: error("Function call is missing name")
        val namespace = this["namespace"]?.jsonPrimitive?.contentOrNull
        require(namespace == null || namespace == "functions" || isStandaloneWebCall()) {
            "Unsupported OpenAI subscription function namespace: $namespace"
        }
        val arguments = this["arguments"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val input = json.parseOpenAiSubscriptionToolArguments(arguments)

        return AiAssistantMessage(
            content = listOf(
                Conversation.Message.ContentItem.ToolCall(
                    id = Conversation.Message.ContentItem.ToolCall.Id(callId),
                    call = Conversation.Message.ContentItem.ToolCall.Data(
                        name = if (isStandaloneWebCall()) "web.run" else name,
                        input = input,
                    ),
                    state = Conversation.Message.BlockState.COMPLETE,
                )
            ),
            metadata = if (isStandaloneWebCall()) mapOf(
                AI_PROVIDER_MANAGED_TOOL_METADATA_KEY to true,
                "openaiSubscriptionProviderItems" to JsonArray(listOf(this)),
            ) else emptyMap(),
        )
    }

    private fun JsonObject.toReasoningMessage(): AiAssistantMessage? {
        val encryptedContent = this["encrypted_content"]?.jsonPrimitive?.contentOrNull
        val thinkingText = buildList {
            this@toReasoningMessage["summary"]?.jsonArray?.forEach { part ->
                val text = part.jsonObject["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (text.isNotBlank()) add(text)
            }
            this@toReasoningMessage["content"]?.jsonArray?.forEach { part ->
                val text = part.jsonObject["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (text.isNotBlank()) add(text)
            }
        }.joinToString("\n").trim()

        return AiAssistantMessage(
            content = listOf(
                Conversation.Message.ContentItem.Thinking(
                    thinking = thinkingText,
                    signature = encryptedContent,
                    state = Conversation.Message.BlockState.COMPLETE,
                )
            ),
            metadata = mapOf(OPENAI_REASONING_ITEMS_METADATA_KEY to JsonArray(listOf(this))),
        )
    }

    private fun JsonObject.toHiddenReasoningItem(): JsonObject {
        val type = this["type"]?.jsonPrimitive?.contentOrNull ?: "reasoning"
        val encryptedContent = this["encrypted_content"]?.jsonPrimitive?.contentOrNull

        return buildJsonObject {
            put("type", type)
            if (type == "reasoning") {
                put("summary", JsonArray(emptyList()))
            }
            if (!encryptedContent.isNullOrBlank()) {
                put("encrypted_content", encryptedContent)
            }
        }
    }

    private fun JsonObject.toCompactionResultMessage(
        connectionId: String,
        modelConfigurationId: String,
        modelName: String,
        outputTokenUpperBound: Int?,
    ): AiAssistantMessage? {
        val replayItem = toHiddenReasoningItem()
        if (replayItem["encrypted_content"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) return null
        var state = buildJsonObject { put("replay_item", replayItem) }
        outputTokenUpperBound?.let { tokens ->
            state = OpenAiProviderStateTokenEstimate.attachInputTokenMeasurement(
                state,
                tokens,
                OpenAiProviderStateTokenEstimate.MeasurementPrecision.USAGE_UPPER_BOUND,
            )
        }

        return AiAssistantMessage(
            content = listOf(
                Conversation.Message.ContentItem.ContextCompactionResult(
                    payload = Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState(state),
                    origin = Conversation.Message.ContentItem.ContextCompactionResult.Origin.PROVIDER_AUTO,
                    strategy = Conversation.Message.ContentItem.ContextCompactionResult.Strategy.PROVIDER_MANAGED,
                    coverage = Conversation.Message.ContentItem.ContextCompactionResult.Coverage.ALL_PREVIOUS,
                    providerScope = Conversation.Message.ContentItem.ContextCompactionResult.ProviderScope(
                        provider = AiConnection.Kind.OPENAI_SUBSCRIPTION.name,
                        connectionId = connectionId,
                        modelConfigurationId = modelConfigurationId,
                        modelName = modelName,
                    ),
                )
            ),
        )
    }

    private fun assistantBlock(
        text: String,
        assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
        webCitations: List<WebCitation> = emptyList(),
        progress: Boolean = false,
    ): Conversation.Message.ContentItem.AssistantMessage {
        val structured = if (progress) AssistantResponseParser.parseProgress(text, assistantResponseFormat)
            else AssistantResponseParser.parse(text, assistantResponseFormat)
        return Conversation.Message.ContentItem.AssistantMessage(
            structured = structured.copy(
                fullText = structured.fullText.withWebCitations(webCitations),
            ),
            state = Conversation.Message.BlockState.COMPLETE,
        )
    }

    private fun JsonObject.webCitations(): List<WebCitation> =
        (this["annotations"] as? JsonArray)
            .orEmpty()
            .mapNotNull { annotation ->
                val value = annotation as? JsonObject ?: return@mapNotNull null
                if (value["type"]?.jsonPrimitive?.contentOrNull != "url_citation") return@mapNotNull null
                val url = value["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (url.isBlank()) return@mapNotNull null
                WebCitation(
                    title = value["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { url },
                    url = url,
                )
            }
            .distinctBy(WebCitation::url)

    private fun JsonObject.webSearchSourceUrls(): List<String> {
        val action = this["action"] as? JsonObject ?: return emptyList()
        val sourceUrls = (action["sources"] as? JsonArray)
            .orEmpty()
            .mapNotNull { source ->
                (source as? JsonObject)
                    ?.get("url")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.trim()
                    ?.takeIf(String::isNotBlank)
            }
        val actionUrl = action["url"]
            ?.jsonPrimitive
            ?.contentOrNull
            ?.trim()
            ?.takeIf(String::isNotBlank)
        return sourceUrls + listOfNotNull(actionUrl)
    }

    private fun appendWebSearchSources(
        messages: List<AiAssistantMessage>,
        sourceUrls: List<String>,
    ): List<AiAssistantMessage> {
        val existingText = messages
            .flatMap(AiAssistantMessage::content)
            .filterIsInstance<Conversation.Message.ContentItem.AssistantMessage>()
            .joinToString("\n") { it.structured.fullText }
        val missingSources = sourceUrls
            .filter(String::isNotBlank)
            .distinct()
            .filterNot(existingText::contains)
        if (missingSources.isEmpty()) return messages

        val messageIndex = messages.indexOfLast { message ->
            message.content.any { it is Conversation.Message.ContentItem.AssistantMessage }
        }
        if (messageIndex < 0) return messages
        val message = messages[messageIndex]
        val contentIndex = message.content.indexOfLast {
            it is Conversation.Message.ContentItem.AssistantMessage
        }
        val content = message.content[contentIndex] as Conversation.Message.ContentItem.AssistantMessage
        val sources = missingSources.joinToString("\n") { "- <$it>" }
        val updatedContent = content.copy(
            structured = content.structured.copy(
                fullText = "${content.structured.fullText}\n\nSources:\n$sources"
            )
        )

        return messages.toMutableList().apply {
            this[messageIndex] = message.copy(
                content = message.content.toMutableList().apply { this[contentIndex] = updatedContent }
            )
        }
    }

    private fun String.withWebCitations(citations: List<WebCitation>): String {
        if (citations.isEmpty()) return this
        val sources = citations.joinToString("\n") { citation ->
            "- [${citation.title.escapeMarkdownLinkText()}](${citation.url})"
        }
        return "$this\n\nSources:\n$sources"
    }

    private fun String.escapeMarkdownLinkText(): String = replace("[", "\\[").replace("]", "\\]")

    private fun plainAssistantBlock(text: String): Conversation.Message.ContentItem.AssistantMessage {
        return Conversation.Message.ContentItem.AssistantMessage(
            structured = Conversation.Message.StructuredText(fullText = text),
            state = Conversation.Message.BlockState.COMPLETE,
        )
    }

    private fun OpenAiSubscriptionUsage.toAiUsage(): AiUsage {
        val cachedTokens = inputTokensDetails?.cachedTokens?.toInt() ?: 0
        val cacheWriteTokens = inputTokensDetails?.cacheWriteTokens?.toInt() ?: 0
        val reasoningTokens = outputTokensDetails?.reasoningTokens?.toInt() ?: 0

        return AiUsage(
            promptTokens = (inputTokens.toInt() - cachedTokens - cacheWriteTokens).coerceAtLeast(0),
            completionTokens = (outputTokens.toInt() - reasoningTokens).coerceAtLeast(0),
            thinkingTokens = reasoningTokens,
            cacheCreationTokens = cacheWriteTokens,
            cacheReadTokens = cachedTokens,
        )
    }

    private fun JsonElement.textOrNull(): String? =
        (this as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }

    private data class WebCitation(
        val title: String,
        val url: String,
    )
}

internal fun Json.parseOpenAiSubscriptionToolArguments(arguments: String): JsonElement =
    parseToJsonElement(arguments).also {
        require(it is JsonObject) { "OpenAI subscription function arguments must be a JSON object" }
    }

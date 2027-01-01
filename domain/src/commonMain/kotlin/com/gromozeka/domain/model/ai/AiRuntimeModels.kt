package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationContext
import com.gromozeka.domain.model.retainedOpenAiReplayIds
import com.gromozeka.domain.model.withoutProviderReplay
import com.gromozeka.domain.model.withPortableSyntheticToolCallIds
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.ToolAccessPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import com.gromozeka.domain.model.originalCollaborationMessage

const val AI_PROVIDER_MANAGED_TOOL_METADATA_KEY = "providerManagedTool"

/** One application-level, tool-free call over a read-only context view; never a live turn. */
const val AI_CONTEXT_QUERY_PURPOSE = "AGENT_CONTEXT_QUERY"

/** One tool-free call on explicit inputs, with no conversation inheritance or repair loop. */
const val AI_ISOLATED_CALL_PURPOSE = "ISOLATED_AI_CALL"

/** One tool-free translation of a canonical conversation message without advancing provider session state. */
const val AI_TEXT_TRANSLATION_PURPOSE = "TEXT_TRANSLATION"
const val AI_TEXT_TRANSLATION_REQUEST_CONTEXT_KEY = "textTranslationRequestId"

fun String?.isToolFreeIsolatedCall(): Boolean = this == AI_CONTEXT_QUERY_PURPOSE ||
    this == AI_ISOLATED_CALL_PURPOSE || this == AI_TEXT_TRANSLATION_PURPOSE


/**
 * Canonical request for one model execution step inside Gromozeka.
 *
 * One execution step means one provider call. A full user-visible turn may
 * require multiple model steps because of tool execution loops.
 */
data class AiRuntimeRequest(
    val systemPrompts: List<String>,
    val messages: List<Conversation.Message>,
    val tools: List<AiToolCallback> = emptyList(),
    val options: AiRuntimeOptions = AiRuntimeOptions(),
)

data class AiRuntimeOptions(
    val maxOutputTokens: Int? = null,
    val reasoning: AiReasoningConfig? = null,
    val toolChoice: AiToolChoice = AiToolChoice.Auto,
    val responseFormat: AiResponseFormat = AiResponseFormat.Text,
    val assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
    val toolContext: Map<String, Any?> = emptyMap(),
    val usagePurpose: String? = null,
    val toolAccess: ToolAccessPolicy = ToolAccessPolicy.DenyListed(),
    val executionDeadline: kotlin.time.Instant? = null,
) {
    init {
        require(maxOutputTokens == null || maxOutputTokens > 0) { "AI runtime max output tokens must be positive" }

    }
}

sealed class AiToolChoice {
    data object Auto : AiToolChoice()
    data object None : AiToolChoice()
    data object RequiredAny : AiToolChoice()
    data class RequiredTool(val name: String) : AiToolChoice()
}

sealed class AiResponseFormat {
    data object Text : AiResponseFormat()

    data class JsonSchema(
        val name: String,
        val schema: JsonObject,
        val description: String? = null,
        val strict: Boolean = true,
    ) : AiResponseFormat()
}

const val OPTIONAL_ASSISTANT_RESPONSE_SCHEMA_NAME = "gromozeka_optional_assistant_response"

val AiResponseFormat.allowsSilentCompletion: Boolean
    get() = this is AiResponseFormat.JsonSchema && name == OPTIONAL_ASSISTANT_RESPONSE_SCHEMA_NAME

data class AiRuntimeCapabilities(
    val supportsNativeCompaction: Boolean = false,
    /** Can compact a captured prefix without changing the live provider session. */
    val supportsDetachedNativeCompaction: Boolean = false,
)

data class AiRuntimeResponse(
    val messages: List<AiAssistantMessage>,
    val usage: AiUsage? = null,
    val contextUsage: AiContextUsage? = null,
    val finishReason: String? = null,
    val providerMetadata: Map<String, Any?> = emptyMap(),
    val outcome: AiStepOutcome = if (messages.any { message ->
        message.metadata[AI_PROVIDER_MANAGED_TOOL_METADATA_KEY] != true &&
            message.content.any { it is Conversation.Message.ContentItem.ToolCall }
    }) AiStepOutcome.TOOL_CALLS else AiStepOutcome.COMPLETE,
) {
    val toolCalls: List<Conversation.Message.ContentItem.ToolCall>
        get() = messages.filterNot { it.metadata[AI_PROVIDER_MANAGED_TOOL_METADATA_KEY] == true }.flatMap { assistantMessage ->
            assistantMessage.content.filterIsInstance<Conversation.Message.ContentItem.ToolCall>()
        }
}

@Serializable
enum class AiStepOutcome {
    COMPLETE,
    SILENT,
    TOOL_CALLS,
    CONTINUE,
    INCOMPLETE,
    REFUSED,
    FAILED;

    val isFailure: Boolean
        get() = this == INCOMPLETE || this == FAILED
}

data class AiAssistantMessage(
    val content: List<Conversation.Message.ContentItem>,
    val metadata: Map<String, Any?> = emptyMap()
)

@Serializable
data class AiContextUsage(
    val inputTokens: Int,
    val outputTokens: Int? = null,
) {
    init {
        require(inputTokens >= 0) { "AI context input tokens must not be negative" }
        require(outputTokens == null || outputTokens >= 0) { "AI context output tokens must not be negative" }
    }
}

@Serializable
data class AiUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val thinkingTokens: Int = 0,
    val cacheCreationTokens: Int = 0,
    val cacheReadTokens: Int = 0,
) {
    val totalInputTokens: Int
        get() = promptTokens + cacheCreationTokens + cacheReadTokens

    val totalOutputTokens: Int
        get() = completionTokens + thinkingTokens

    val totalTokens: Int
        get() = totalInputTokens + totalOutputTokens
}

/** Marks the immutable branch against which provider-native assistant state was generated. */
const val AI_REPLAY_THREAD_METADATA_KEY = "gromozekaReplayThreadId"

fun AiConnection.Kind.nativeCompactionProvider(): String? = when (this) {
    AiConnection.Kind.CLAUDE_CODE, AiConnection.Kind.OPENAI_SUBSCRIPTION, AiConnection.Kind.OPENAI_API -> name
    else -> null
}

fun AiRuntimeRequest.projectedMessages(
    nativeCompactionProvider: String? = null,
    replayProvider: String? = nativeCompactionProvider,
): List<Conversation.Message> {
    val currentThread = options.toolContext["threadId"] as? String
    // UI corrections never rewrite signed/native provider history. Restore the actual
    // generated blocks before compaction projection or native-session reconciliation.
    val restoredMessages = originalCollaborationMessages()
        .withPortableSyntheticToolCallIds()
    fun target(provider: String) =
        Conversation.Message.ContentItem.ContextCompactionResult.ProviderScope(
            provider = provider,
            connectionId = options.toolContext["aiConnectionId"] as? String,
            modelConfigurationId = options.toolContext["aiModelConfigurationId"] as? String,
            modelName = options.toolContext["modelName"] as? String,
        )
    val contextWindow = ConversationContext(restoredMessages).messagesForProvider(
        nativeCompactionTarget = nativeCompactionProvider?.let(::target),
        replayTarget = replayProvider?.let(::target),
    )
    val window = contextWindow
    val retainedReplay = window.firstOrNull().retainedOpenAiReplayIds(nativeCompactionProvider, currentThread)
    val projected = window.map { message ->
        val sourceThread = message.providerMetadata[AI_REPLAY_THREAD_METADATA_KEY]?.jsonPrimitive?.contentOrNull
        if (currentThread != null && sourceThread != currentThread && message.id !in retainedReplay) {
            // Legacy raw states without branch attribution are replayed as portable content.
            // A verified native checkpoint grants replay only to its exact retained messages.
            message.withoutProviderReplay()
        } else message
    }
    return projected.withMessageAuthorRuntimeContexts()
}

fun List<Conversation.Message>.withMessageAuthorRuntimeContexts(): List<Conversation.Message> =
    map { message ->
        val remaining = message.instructions.filterNot {
            it is Conversation.Message.Instruction.MessageAuthorRuntimeContext
        }
        val author = message.author as? Conversation.Message.Author.User
        val authorContext = if (message.role == Conversation.Message.Role.USER && author != null) {
            Conversation.Message.Instruction.MessageAuthorRuntimeContext(
                userId = author.userId,
                displayName = author.displayName,
                identityKey = author.identityKey,
            )
        } else null
        val instructions = listOfNotNull(authorContext) + remaining
        if (instructions == message.instructions) message else message.copy(instructions = instructions)
    }

fun AiRuntimeRequest.projectedMessages(connectionKind: AiConnection.Kind): List<Conversation.Message> =
    projectedMessages(connectionKind.nativeCompactionProvider(), connectionKind.name)

/** Preserve native CLI fingerprints while keeping human-facing corrections out of raw replay. */
fun AiRuntimeRequest.originalCollaborationMessages(): List<Conversation.Message> =
    messages.map(Conversation.Message::originalCollaborationMessage)

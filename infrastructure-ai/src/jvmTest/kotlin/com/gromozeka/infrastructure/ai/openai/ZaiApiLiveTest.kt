package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AI_REPLAY_THREAD_METADATA_KEY
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelBehavior
import com.gromozeka.domain.model.ai.AiReasoningConfig
import com.gromozeka.domain.model.ai.AiReasoningEffort
import com.gromozeka.domain.model.ai.AiReasoningMode
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.ServerToolMetadata
import com.gromozeka.domain.tool.ToolExecutionContext
import com.gromozeka.infrastructure.ai.runtime.ModelGenerationPolicy
import com.openai.client.okhttp.OpenAIOkHttpClient
import java.net.Proxy
import java.time.Duration
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class ZaiApiLiveTest {
    @Test
    fun `GLM tool result continues and preserves reasoning when returned`() {
        assumeTrue("Opt-in real Z.AI evaluation", System.getenv("GROMOZEKA_ZAI_LIVE_SMOKE") == "true")
        val key = requireNotNull(System.getenv("ZAI_API_KEY")) { "ZAI_API_KEY is required" }
        require(key.isNotBlank()) { "ZAI_API_KEY is empty" }
        val model = System.getenv("GROMOZEKA_ZAI_LIVE_MODEL") ?: "glm-5.4"
        val mapper = OpenAiSdkMessageMapper(
            connectionKind = AiConnection.Kind.ZAI_API,
            connectionId = "zai-live",
            modelName = model,
            generation = ModelGenerationPolicy(
                AiModelBehavior(
                    chatCompletionsTokenLimit = AiModelBehavior.ChatCompletionsTokenLimit.MAX_TOKENS,
                    supportsForcedToolChoice = false,
                )
            ),
        )
        val client = OpenAIOkHttpClient.builder()
            .baseUrl(AiConnection.ZaiApi.DEFAULT_BASE_URL)
            .apiKey(key)
            .proxy(Proxy.NO_PROXY)
            .maxRetries(0)
            .timeout(Duration.ofSeconds(120))
            .build()
        try {
            val user = message(
                id = "user",
                role = Conversation.Message.Role.USER,
                content = listOf(Conversation.Message.ContentItem.UserMessage(
                    "Call echo_marker exactly once with marker ZAI_TOOL_OK. Do not answer without calling the function."
                )),
            )
            val firstRequest = request(listOf(user), listOf(echoTool), AiToolChoice.Auto)
            val firstParams = mapper.toCreateParams(model, firstRequest)
            val firstNative = client.chat().completions().create(firstParams)
            val first = mapper.toRuntimeResponse(
                firstNative,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
                firstParams,
            )
            assertEquals(AiStepOutcome.TOOL_CALLS, first.outcome)
            val assistant = first.messages.single()
            val call = assistant.content.filterIsInstance<Conversation.Message.ContentItem.ToolCall>().single()
            assertEquals("echo_marker", call.call.name)
            assertEquals("ZAI_TOOL_OK", call.call.input.jsonObject.getValue("marker").jsonPrimitive.content)
            val returnedReasoning = (assistant.metadata["openaiCompatibleMessage"] as JsonObject)["reasoning_content"]

            val stored = message(
                id = "assistant",
                role = Conversation.Message.Role.ASSISTANT,
                content = assistant.content,
                metadata = JsonObject(
                    assistant.metadata.mapValues { (_, value) -> value.toJsonElement() } +
                        (AI_REPLAY_THREAD_METADATA_KEY to JsonPrimitive(THREAD))
                ),
            )
            val result = message(
                id = "tool-result",
                role = Conversation.Message.Role.USER,
                content = listOf(
                    Conversation.Message.ContentItem.ToolResult(
                        toolUseId = call.id,
                        result = listOf(Conversation.Message.ContentItem.ToolResult.Data.Text("ZAI_TOOL_OK")),
                        toolName = call.call.name,
                    )
                ),
            )
            val secondRequest = request(listOf(user, stored, result), emptyList(), AiToolChoice.None)
            val secondParams = mapper.toCreateParams(model, secondRequest)
            val secondBody = com.openai.core.jsonMapper().readTree(
                com.openai.core.jsonMapper().writeValueAsString(secondParams._body())
            )
            val replayedAssistant = secondBody.get("messages").first { it.get("role").asText() == "assistant" }
            if (returnedReasoning == null || returnedReasoning is JsonNull) {
                assertTrue(!replayedAssistant.has("reasoning_content"))
            } else {
                assertEquals(returnedReasoning.toString(), replayedAssistant.get("reasoning_content").toString())
            }
            assertTrue(!secondBody.has("tools") && !secondBody.has("tool_choice"))

            val secondNative = client.chat().completions().create(secondParams)
            val second = mapper.toRuntimeResponse(
                secondNative,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
                secondParams,
            )
            assertEquals(AiStepOutcome.COMPLETE, second.outcome)
            val answer = second.messages.single().content
                .filterIsInstance<Conversation.Message.ContentItem.AssistantMessage>()
                .single().structured.fullText
            assertTrue(answer.contains("ZAI_TOOL_OK"))
        } finally {
            client.close()
        }
    }

    private fun request(
        messages: List<Conversation.Message>,
        tools: List<AiToolCallback>,
        toolChoice: AiToolChoice,
    ) = AiRuntimeRequest(
        systemPrompts = listOf("Follow tool results exactly and keep the final answer short."),
        messages = messages,
        tools = tools,
        options = AiRuntimeOptions(
            maxOutputTokens = 1024,
            reasoning = AiReasoningConfig(AiReasoningMode.ADAPTIVE, AiReasoningEffort.LOW),
            toolChoice = toolChoice,
            toolContext = mapOf("threadId" to THREAD),
        ),
    )

    private fun message(
        id: String,
        role: Conversation.Message.Role,
        content: List<Conversation.Message.ContentItem>,
        metadata: JsonObject = JsonObject(emptyMap()),
    ) = Conversation.Message(
        id = Conversation.Message.Id(id),
        conversationId = Conversation.Id("zai-live"),
        role = role,
        content = content,
        providerMetadata = metadata,
        createdAt = Instant.fromEpochMilliseconds(0),
    )

    private fun Any?.toJsonElement(): JsonElement = when (this) {
        null -> JsonNull
        is JsonElement -> this
        is String -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Number -> JsonPrimitive(this)
        else -> error("Unsupported live metadata value: ${this::class.simpleName}")
    }

    private val echoTool = object : AiToolCallback {
        override val definition = AiToolDefinition(
            name = "echo_marker",
            description = "Return the exact marker supplied by the caller.",
            inputSchema = """{"type":"object","properties":{"marker":{"type":"string"}},"required":["marker"],"additionalProperties":false}""",
        )
        override val metadata = ServerToolMetadata
        override fun call(toolInput: String, context: ToolExecutionContext?): String = error("Live test supplies the result")
    }

    private companion object {
        const val THREAD = "zai-live-thread"
    }
}

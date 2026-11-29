package com.gromozeka.infrastructure.ai.anthropic

import com.gromozeka.domain.model.ai.AiModelBehavior
import com.gromozeka.domain.model.ai.AiReasoningCapabilities
import com.gromozeka.infrastructure.ai.runtime.ModelGenerationPolicy
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiStepOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiReasoningDisplay
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.model.ai.AiReasoningConfig
import com.gromozeka.domain.model.ai.AiReasoningEffort
import com.gromozeka.domain.model.ai.AiReasoningMode
import com.gromozeka.domain.model.ai.AiResponseFormat
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import kotlin.time.Instant
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnthropicSdkMessageMapperTest {
    @Test
    fun `runtime role maps to user content and instructions`() {
        val runtimeMessage = userMessage("ignored").copy(
            role = Conversation.Message.Role.RUNTIME,
            author = Conversation.Message.Author.Runtime(),
            content = listOf(Conversation.Message.ContentItem.RuntimeJson(buildJsonObject {
                put("kind", "runtime_state")
                put("value", "RUNTIME_CONTENT")
            })),
            instructions = listOf(Conversation.Message.Instruction.RuntimeObservation("CURRENT_RUNTIME_STATE")),
        )

        val message = mapper(AiConnection.Kind.ANTHROPIC_API)
            .toCreateParams("claude-sonnet-4-20250514", requestWithoutJsonSchema().copy(messages = listOf(runtimeMessage)))
            .messages().single()
        val payload = com.anthropic.core.jsonMapper().writeValueAsString(message)

        assertTrue(payload.contains("\"role\":\"user\""))
        assertTrue(payload.contains("CURRENT_RUNTIME_STATE"))
        assertTrue(payload.contains("RUNTIME_CONTENT"))
    }

    @Test
    fun `API and Bedrock put parallel tool results before runtime text`() {
        val conversationId = Conversation.Id("conversation-1")
        val firstCall = Conversation.Message.ContentItem.ToolCall(
            id = Conversation.Message.ContentItem.ToolCall.Id("call-1"),
            call = Conversation.Message.ContentItem.ToolCall.Data("first", buildJsonObject {}),
        )
        val secondCall = Conversation.Message.ContentItem.ToolCall(
            id = Conversation.Message.ContentItem.ToolCall.Id("call-2"),
            call = Conversation.Message.ContentItem.ToolCall.Data("second", buildJsonObject {}),
        )
        val assistant = Conversation.Message(
            id = Conversation.Message.Id("assistant-tools"),
            conversationId = conversationId,
            role = Conversation.Message.Role.ASSISTANT,
            content = listOf(firstCall, secondCall),
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        )
        val results = Conversation.Message(
            id = Conversation.Message.Id("tool-results"),
            conversationId = conversationId,
            role = Conversation.Message.Role.USER,
            author = Conversation.Message.Author.Runtime(),
            content = listOf(
                Conversation.Message.ContentItem.ToolResult(
                    toolUseId = firstCall.id,
                    toolName = firstCall.call.name,
                    result = listOf(Conversation.Message.ContentItem.ToolResult.Data.Text("first result")),
                ),
                Conversation.Message.ContentItem.ToolResult(
                    toolUseId = secondCall.id,
                    toolName = secondCall.call.name,
                    result = listOf(Conversation.Message.ContentItem.ToolResult.Data.Text("second result")),
                ),
            ),
            instructions = listOf(
                Conversation.Message.Instruction.RuntimeObservation("CURRENT_RUNTIME_STATE")
            ),
            createdAt = Instant.parse("2026-01-01T00:00:01Z"),
        )

        for (kind in listOf(AiConnection.Kind.ANTHROPIC_API, AiConnection.Kind.ANTHROPIC_BEDROCK)) {
            val params = mapper(kind).toCreateParams(
                "claude-haiku-5-5",
                requestWithoutJsonSchema().copy(messages = listOf(assistant, results)),
            )
            val wireMessages = Json.parseToJsonElement(
                com.anthropic.core.jsonMapper().writeValueAsString(params.messages())
            ).jsonArray
            val resultBlocks = wireMessages[1].jsonObject.getValue("content").jsonArray

            assertEquals(listOf("tool_result", "tool_result", "text"), resultBlocks.map {
                it.jsonObject.getValue("type").jsonPrimitive.content
            }, kind.name)
            assertEquals(listOf("call-1", "call-2"), resultBlocks.take(2).map {
                it.jsonObject.getValue("tool_use_id").jsonPrimitive.content
            }, kind.name)
            assertTrue(
                resultBlocks.last().jsonObject.getValue("text").jsonPrimitive.content.contains("CURRENT_RUNTIME_STATE"),
                kind.name,
            )
        }
    }

    @Test
    fun `API and Bedrock project selective summaries without dropping earlier context`() {
        val earlier = requestWithoutJsonSchema().messages.single().copy(id = Conversation.Message.Id("a"), content = listOf(Conversation.Message.ContentItem.UserMessage("Earlier instruction")))
        val source = earlier.copy(id = Conversation.Message.Id("b"), content = listOf(Conversation.Message.ContentItem.UserMessage("Covered original")))
        val summary = earlier.copy(id = Conversation.Message.Id("s"), role = Conversation.Message.Role.ASSISTANT, content = listOf(
            Conversation.Message.ContentItem.ContextCompactionResult(
                payload = Conversation.Message.ContentItem.ContextCompactionResult.Payload.ReadableSummary("Selective summary"),
                origin = Conversation.Message.ContentItem.ContextCompactionResult.Origin.USER_REQUESTED,
                coverage = Conversation.Message.ContentItem.ContextCompactionResult.Coverage.SELECTED_MESSAGES,
                sourceMessageIds = listOf(source.id),
            ),
        ))
        for (kind in listOf(AiConnection.Kind.ANTHROPIC_API, AiConnection.Kind.ANTHROPIC_BEDROCK)) {
            val params = mapper(kind).toCreateParams("claude-sonnet-4-20250514",
                requestWithoutJsonSchema().copy(messages = listOf(earlier, source, summary)))
            val payload = com.anthropic.core.jsonMapper().writeValueAsString(params.messages())
            assertTrue(payload.contains("Earlier instruction"))
            assertTrue(payload.contains("Selective summary"))
            assertFalse(payload.contains("Covered original"))
        }
    }

    @Test
    fun `preserves signed empty and redacted thinking and content order through a tool turn`() {
        for (model in listOf("claude-opus-5", "claude-opus-5-5")) {
            val mapper = mapper(AiConnection.Kind.ANTHROPIC_API, "anthropic-test", model)
            val native = com.anthropic.core.jsonMapper().readValue("""{
                "id":"msg-1","model":"$model-snapshot","stop_reason":"tool_use",
                "usage":{"input_tokens":10,"output_tokens":20},
                "content":[
                    {"type":"thinking","thinking":"","signature":"signed-empty"},
                    {"type":"text","text":"I will check."},
                    {"type":"tool_use","id":"call-1","name":"check","input":{}},
                    {"type":"text","text":"And compare the results."},
                    {"type":"redacted_thinking","data":"opaque-redacted"}
                ]
            }""", com.anthropic.models.messages.Message::class.java)
            val response = mapper.toRuntimeResponse(native, AiModelConfiguration.AssistantResponseFormat.JSON_SCHEMA)
            assertEquals(AiStepOutcome.TOOL_CALLS, response.outcome)
            val thinking = response.messages.single().content.filterIsInstance<Conversation.Message.ContentItem.Thinking>()
            assertTrue(thinking.all { it.isVisible })
            assertEquals("signed-empty", thinking.first().signature)
            assertEquals(Conversation.Message.ContentItem.Thinking.Kind.REDACTED, thinking.last().kind)
            val assistant = requestWithoutJsonSchema().messages.single().copy(
                role = Conversation.Message.Role.ASSISTANT,
                content = response.messages.single().content,
                providerMetadata = JsonObject(response.messages.single().metadata.mapValues { (_, value) ->
                    value as? JsonElement ?: JsonPrimitive(value.toString())
                }),
            )
            val replay = mapper.toCreateParams(model, requestWithoutJsonSchema().copy(messages = listOf(assistant)))
                .messages().single().content().asBlockParams()
            val json = kotlinx.serialization.json.Json
            assertEquals(
                json.parseToJsonElement(com.anthropic.core.jsonMapper().writeValueAsString(native.content())),
                json.parseToJsonElement(com.anthropic.core.jsonMapper().writeValueAsString(replay)),
            )
            val foreign = mapper.toCreateParams("claude-other", requestWithoutJsonSchema().copy(messages = listOf(assistant)))
                .messages().single().content().asBlockParams()
            assertFalse(foreign.any { it.isThinking() || it.isRedactedThinking() })
        }
    }

    @Test
    fun `distinguishes provider pause truncation refusal and completion`() {
        val mapper = mapper(AiConnection.Kind.ANTHROPIC_API)
        val outcomes = mapOf(
            "pause_turn" to AiStepOutcome.CONTINUE,
            "end_turn" to AiStepOutcome.COMPLETE,
            "max_tokens" to AiStepOutcome.INCOMPLETE,
            "model_context_window_exceeded" to AiStepOutcome.INCOMPLETE,
            "refusal" to AiStepOutcome.REFUSED,
            "unknown" to AiStepOutcome.FAILED,
        )
        outcomes.forEach { (reason, outcome) ->
            val native = com.anthropic.core.jsonMapper().readValue("""{
                "id":"msg-1","model":"claude-opus-5","stop_reason":"$reason",
                "usage":{"input_tokens":1,"output_tokens":1},"content":[{"type":"text","text":"Partial or final text"}]
            }""", com.anthropic.models.messages.Message::class.java)
            assertEquals(outcome, mapper.toRuntimeResponse(native, AiModelConfiguration.AssistantResponseFormat.TEXT).outcome)
        }
    }

    @Test
    fun bedrockRejectsNativeJsonSchemaOutputFormat() {
        val error = assertFailsWith<IllegalArgumentException> {
            mapper(AiConnection.Kind.ANTHROPIC_BEDROCK)
                .toCreateParams("anthropic.claude-sonnet-4-20250514-v1:0", requestWithJsonSchema())
        }

        assertTrue("does not support Anthropic native structured output" in error.message.orEmpty())
    }

    @Test
    fun directAnthropicSendsNativeJsonSchemaOutputFormat() {
        val params = mapper(AiConnection.Kind.ANTHROPIC_API)
            .toCreateParams("claude-sonnet-4-20250514", requestWithJsonSchema())

        assertFalse(params.outputConfig().isEmpty)
        assertFalse(params.outputConfig().get().format().isEmpty)
    }

    @Test
    fun directAnthropicCachesStableSystemPromptPrefix() {
        val params = mapper(AiConnection.Kind.ANTHROPIC_API)
            .toCreateParams("claude-sonnet-4-20250514", requestWithJsonSchema())

        val systemBlocks = params.system().orElseThrow().asTextBlockParams()
        assertTrue(params.cacheControl().isPresent)
        assertTrue(systemBlocks.single().cacheControl().isPresent)
    }

    @Test
    fun bedrockLeavesPromptCachingToTheProvider() {
        val params = mapper(AiConnection.Kind.ANTHROPIC_BEDROCK)
            .toCreateParams("anthropic.claude-sonnet-4-20250514-v1:0", requestWithoutJsonSchema())

        assertTrue(params.system().orElseThrow().isString())
        assertFalse(params.cacheControl().isPresent)
    }

    @Test
    fun opus55UsesSummarizedAdaptiveThinkingAndSupportsMutableConversationPrefixes() {
        val mapper = mapper(AiConnection.Kind.ANTHROPIC_API, generation = adaptivePolicy(required = true))
        val params = mapper.toCreateParams("claude-opus-5-5", requestWithJsonSchema())
        val thinking = params.thinking().orElseThrow().asAdaptive()
        assertEquals("summarized", thinking.display().orElseThrow().asString())
        val binding = com.anthropic.core.jsonMapper().writeValueAsString(thinking._additionalProperties()["block_binding"])
        assertEquals("{\"prefix_mismatch_behavior\":\"drop_block\"}", binding)
        assertTrue(params._headers().values("anthropic-beta").contains("thinking-binding-controls-2026-08-01"))
        assertTrue(params.outputConfig().orElseThrow().format().isPresent)
        assertTrue(params.toolChoice().isEmpty)
    }

    @Test
    fun opus55SupportsAllEffortsAndExplicitOmittedDisplay() {
        for (effort in AiReasoningEffort.entries) {
            val params = mapper(AiConnection.Kind.ANTHROPIC_API, generation = adaptivePolicy(required = true)).toCreateParams(
                "claude-opus-5-5", requestWithoutJsonSchema(AiReasoningConfig(
                    mode = AiReasoningMode.ADAPTIVE, effort = effort, display = AiReasoningDisplay.OMITTED)))
            assertEquals(effort.name.lowercase(), params.outputConfig().orElseThrow().effort().orElseThrow().asString())
            assertEquals("omitted", params.thinking().orElseThrow().asAdaptive().display().orElseThrow().asString())
        }
    }

    @Test
    fun opus55RejectsDisabledThinkingBeforeCallingProvider() {
        val error = assertFailsWith<IllegalArgumentException> {
            mapper(AiConnection.Kind.ANTHROPIC_API, generation = adaptivePolicy(required = true))
                .toCreateParams("claude-opus-5-5", requestWithoutJsonSchema(AiReasoningConfig(mode = AiReasoningMode.DISABLED)))
        }
        assertTrue(error.message.orEmpty().contains("does not support reasoning mode"))
    }

    @Test
    fun opus55AcceptsAutoOrNoneButRejectsForcedToolChoice() {
        val mapper = mapper(AiConnection.Kind.ANTHROPIC_API, generation = adaptivePolicy(required = true))
        for (choice in listOf(AiToolChoice.Auto, AiToolChoice.None)) {
            mapper.toCreateParams("claude-opus-5-5", requestWithoutJsonSchema().copy(options = AiRuntimeOptions(toolChoice = choice)))
        }
        for (choice in listOf(AiToolChoice.RequiredAny, AiToolChoice.RequiredTool("check"))) {
            val error = assertFailsWith<IllegalArgumentException> {
                mapper.toCreateParams("claude-opus-5-5", requestWithoutJsonSchema().copy(options = AiRuntimeOptions(toolChoice = choice)))
            }
            assertTrue(error.message.orEmpty().contains("does not support forced tool choice"))
        }
    }

    @Test
    fun recordsProviderThinkingTransformationsWithoutLosingTheReply() {
        val native = com.anthropic.core.jsonMapper().readValue("""{
            "id":"msg-1","model":"claude-opus-5-5","stop_reason":"end_turn",
            "usage":{"input_tokens":10,"output_tokens":20},
            "content":[{"type":"text","text":"OK"}],
            "input_transformations":[{"type":"thinking_dropped","path":"messages.1.content.0","reason":"prefix_binding_mismatch"}]
        }""", com.anthropic.models.messages.Message::class.java)
        val result = mapper(AiConnection.Kind.ANTHROPIC_API)
            .toRuntimeResponse(native, AiModelConfiguration.AssistantResponseFormat.TEXT)
        assertEquals(AiStepOutcome.COMPLETE, result.outcome)
        assertTrue(result.providerMetadata["inputTransformations"].toString().contains("prefix_binding_mismatch"))
        assertEquals("OK", result.messages.single().content.filterIsInstance<Conversation.Message.ContentItem.AssistantMessage>().single().structured.fullText)
    }

    @Test
    fun opus5AcceptsAdaptiveThinkingAtMaximumEffort() {
        val params = mapper(AiConnection.Kind.ANTHROPIC_API, generation = adaptivePolicy(required = false))
            .toCreateParams(
                "claude-opus-5",
                requestWithoutJsonSchema(
                    AiReasoningConfig(
                        mode = AiReasoningMode.ADAPTIVE,
                        effort = AiReasoningEffort.MAX,
                    )
                ),
            )

        assertTrue(params.thinking().orElseThrow().isAdaptive())
        assertEquals("max", params.outputConfig().orElseThrow().effort().orElseThrow().asString())
    }

    @Test
    fun opus5RejectsDisabledThinkingAtExtendedEfforts() {
        listOf(AiReasoningEffort.XHIGH, AiReasoningEffort.MAX).forEach { effort ->
            val error = assertFailsWith<IllegalArgumentException> {
                mapper(AiConnection.Kind.ANTHROPIC_API, generation = adaptivePolicy(required = false))
                    .toCreateParams(
                        "claude-opus-5",
                        requestWithoutJsonSchema(
                            AiReasoningConfig(
                                mode = AiReasoningMode.DISABLED,
                                effort = effort,
                            )
                        ),
                    )
            }

            assertTrue("cannot combine disabled thinking" in error.message.orEmpty())
        }
    }

    @Test
    fun `maps binary screenshot tool result to an Anthropic image block`() {
        val params = mapper(AiConnection.Kind.ANTHROPIC_API)
            .toCreateParams(
                "claude-sonnet-4-20250514",
                AiRuntimeRequest(
                    systemPrompts = emptyList(),
                    messages = listOf(imageToolResultMessage()),
                ),
            )

        val toolResult = params.messages().single()
            .content().asBlockParams().single().asToolResult()
        val image = toolResult.content().orElseThrow().asBlocks().single()

        assertTrue(image.isImage())
        assertEquals("call-screenshot", toolResult.toolUseId())
    }

    @Test
    fun `maps binary document tool result to an Anthropic document block`() {
        val params = mapper(AiConnection.Kind.ANTHROPIC_API)
            .toCreateParams(
                "claude-sonnet-4-20250514",
                AiRuntimeRequest(
                    systemPrompts = emptyList(),
                    messages = listOf(documentToolResultMessage()),
                ),
            )

        val toolResult = params.messages().single()
            .content().asBlockParams().single().asToolResult()
        val document = toolResult.content().orElseThrow().asBlocks().single()

        assertTrue(document.isDocument())
        assertEquals("call-document", toolResult.toolUseId())
    }

    private fun requestWithJsonSchema(): AiRuntimeRequest =
        AiRuntimeRequest(
            systemPrompts = listOf("Return JSON only."),
            messages = listOf(userMessage("Extract the answer.")),
            options = AiRuntimeOptions(
                responseFormat = AiResponseFormat.JsonSchema(
                    name = "answer_schema",
                    schema = buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "answer",
                                    buildJsonObject {
                                        put("type", "string")
                                    }
                                )
                            }
                        )
                        put("required", buildJsonArray { add("answer") })
                        put("additionalProperties", false)
                    }
                )
            )
        )

    private fun mapper(kind: AiConnection.Kind, connectionId: String? = null, requestedModelName: String? = null,
        generation: ModelGenerationPolicy = ModelGenerationPolicy(limits = com.gromozeka.domain.model.ai.AiModelSpec.Limits.TextGeneration(200_000, 128_000))) =
        AnthropicSdkMessageMapper(kind, connectionId, requestedModelName, generation)

    @Test fun summaryUsesDeclaredModelBudgetRatherThanAnImplicitSmallCap() {
        val request = requestWithoutJsonSchema().copy(options = AiRuntimeOptions(usagePurpose = "MESSAGE_SQUASH"))
        assertEquals(128_000L, mapper(AiConnection.Kind.ANTHROPIC_API).toCreateParams("test-model", request).maxTokens())
        assertFailsWith<IllegalArgumentException> {
            AnthropicSdkMessageMapper(AiConnection.Kind.ANTHROPIC_API).toCreateParams("unknown-limits", request)
        }
    }

    private fun adaptivePolicy(required: Boolean) = ModelGenerationPolicy(
        limits = com.gromozeka.domain.model.ai.AiModelSpec.Limits.TextGeneration(200_000, 128_000),
        behavior = AiModelBehavior(
            defaultReasoningMode = if (required) AiReasoningMode.ADAPTIVE else null,
            maximumDisabledReasoningEffort = if (required) null else AiReasoningEffort.HIGH,
            supportsForcedToolChoice = !required,
            anthropicThinkingPrefixDrop = required,
        ),
        reasoningCapabilities = AiReasoningCapabilities(
            modes = if (required) setOf(AiReasoningMode.ADAPTIVE) else setOf(AiReasoningMode.DISABLED, AiReasoningMode.ADAPTIVE),
        ),
    )

    private fun requestWithoutJsonSchema(reasoning: AiReasoningConfig? = null): AiRuntimeRequest =
        AiRuntimeRequest(
            systemPrompts = listOf("Return a concise answer."),
            messages = listOf(userMessage("Extract the answer.")),
            options = AiRuntimeOptions(reasoning = reasoning),
        )

    private fun userMessage(text: String): Conversation.Message =
        Conversation.Message(
            id = Conversation.Message.Id("message-1"),
            conversationId = Conversation.Id("conversation-1"),
            role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage(text)),
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        )

    private fun imageToolResultMessage(): Conversation.Message =
        Conversation.Message(
            id = Conversation.Message.Id("tool-result-1"),
            conversationId = Conversation.Id("conversation-1"),
            role = Conversation.Message.Role.USER,
            content = listOf(
                Conversation.Message.ContentItem.ToolResult(
                    toolUseId = Conversation.Message.ContentItem.ToolCall.Id("call-screenshot"),
                    toolName = "grz_capture_screenshot",
                    result = listOf(
                        Conversation.Message.ContentItem.ToolResult.Data.Base64Data(
                            data = "AQID",
                            mediaType = Conversation.Message.MediaType.parse("image/png"),
                            fileName = "worker-screen.png",
                        )
                    ),
                    isError = false,
                )
            ),
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        )

    private fun documentToolResultMessage(): Conversation.Message =
        Conversation.Message(
            id = Conversation.Message.Id("tool-result-document"),
            conversationId = Conversation.Id("conversation-1"),
            role = Conversation.Message.Role.USER,
            content = listOf(
                Conversation.Message.ContentItem.ToolResult(
                    toolUseId = Conversation.Message.ContentItem.ToolCall.Id("call-document"),
                    toolName = "grz_read_document",
                    result = listOf(
                        Conversation.Message.ContentItem.ToolResult.Data.Base64Data(
                            data = "AQID",
                            mediaType = Conversation.Message.MediaType.parse("application/pdf"),
                            fileName = "report.pdf",
                        )
                    ),
                    isError = false,
                )
            ),
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        )
}

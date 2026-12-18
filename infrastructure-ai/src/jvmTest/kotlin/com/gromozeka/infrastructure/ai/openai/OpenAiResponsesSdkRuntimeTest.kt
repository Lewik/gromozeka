package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiStepOutcome
import kotlinx.serialization.json.JsonElement

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiAssistantMessage
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.ServerToolMetadata
import com.gromozeka.domain.tool.ToolExecutionContext
import com.openai.models.responses.ResponseIncludable
import com.openai.models.ChatModel
import com.openai.models.ResponsesModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenAiResponsesSdkRuntimeTest {
    @Test
    fun `runtime role maps to user content and instructions`() {
        val runtimeMessage = userMessage().copy(
            role = Conversation.Message.Role.RUNTIME,
            author = Conversation.Message.Author.Runtime(),
            content = listOf(Conversation.Message.ContentItem.RuntimeJson(JsonObject(mapOf(
                "kind" to JsonPrimitive("runtime_state"),
                "value" to JsonPrimitive("RUNTIME_CONTENT"),
            )))),
            instructions = listOf(Conversation.Message.Instruction.RuntimeObservation("CURRENT_RUNTIME_STATE")),
        )

        val input = mapper.toCreateParams("gpt-5", false, request(messages = listOf(runtimeMessage)))
            .input().orElseThrow().asResponse()
        val payload = com.openai.core.jsonMapper().writeValueAsString(input.single())

        assertTrue(payload.contains("\"role\":\"user\""))
        assertTrue(payload.contains("CURRENT_RUNTIME_STATE"))
        assertTrue(payload.contains("RUNTIME_CONTENT"))
    }

    @Test
    fun `both OpenAI APIs project selective compactions and skip foreign opaque checkpoints`() {
        val earlier = userMessage().copy(id = Conversation.Message.Id("a"), content = listOf(Conversation.Message.ContentItem.UserMessage("Earlier instruction")))
        val source = earlier.copy(id = Conversation.Message.Id("b"), content = listOf(Conversation.Message.ContentItem.UserMessage("Covered original")))
        val selective = earlier.copy(id = Conversation.Message.Id("s"), role = Conversation.Message.Role.ASSISTANT, content = listOf(
            Conversation.Message.ContentItem.ContextCompactionResult(
                payload = Conversation.Message.ContentItem.ContextCompactionResult.Payload.ReadableSummary("Selective summary"),
                origin = Conversation.Message.ContentItem.ContextCompactionResult.Origin.USER_REQUESTED,
                coverage = Conversation.Message.ContentItem.ContextCompactionResult.Coverage.SELECTED_MESSAGES,
                sourceMessageIds = listOf(source.id),
            ),
        ))
        val opaque = selective.copy(id = Conversation.Message.Id("checkpoint"), content = listOf(
            Conversation.Message.ContentItem.ContextCompactionResult(
                payload = Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState(JsonObject(mapOf("encrypted_content" to JsonPrimitive("opaque")))),
                origin = Conversation.Message.ContentItem.ContextCompactionResult.Origin.PROVIDER_AUTO,
                coverage = Conversation.Message.ContentItem.ContextCompactionResult.Coverage.ALL_PREVIOUS,
                sourceMessageIds = listOf(earlier.id, source.id, selective.id),
                providerScope = Conversation.Message.ContentItem.ContextCompactionResult.ProviderScope(provider = "OPENAI_SUBSCRIPTION"),
            ),
        ))
        val tail = earlier.copy(id = Conversation.Message.Id("tail"), content = listOf(
            Conversation.Message.ContentItem.UserMessage("Current question"),
        ))
        fun payloads(messages: List<Conversation.Message>): List<String> {
            val input = request(messages = messages)
            return listOf(
                com.openai.core.jsonMapper().writeValueAsString(mapper.toCreateParams("gpt-5", false, input).input()),
                com.openai.core.jsonMapper().writeValueAsString(OpenAiSdkMessageMapper(AiConnection.Kind.OPENAI_API).toCreateParams("gpt-5", input).messages()),
            )
        }

        payloads(listOf(earlier, source, selective)).forEach { payload ->
            assertTrue(payload.contains("Earlier instruction"))
            assertTrue(payload.contains("Selective summary"))
            assertFalse(payload.contains("Covered original"))
        }
        payloads(listOf(earlier, source, selective, opaque, tail)).forEach { payload ->
            assertTrue(payload.contains("Current question"))
            listOf("Earlier instruction", "Covered original", "Selective summary", "encrypted_content").forEach { discarded ->
                assertFalse(payload.contains(discarded))
            }
        }
    }

    @Test
    fun `preserves commentary phase and opaque reasoning in native response order`() {
        val native = com.openai.core.jsonMapper().readValue("""{
            "id":"resp-1","model":"gpt-5-2025-08-07","status":"completed","output":[
                {"type":"reasoning","id":"rs-1","summary":[],"encrypted_content":"opaque"},
                {"type":"message","id":"msg-1","role":"assistant","status":"completed","phase":"commentary",
                 "content":[{"type":"output_text","text":"I will check.","annotations":[]}]},
                {"type":"function_call","id":"fc-1","call_id":"call-1","name":"check","arguments":"{}","status":"completed"}
            ]
        }""", com.openai.models.responses.Response::class.java)
        val response = mapper.toRuntimeResponse(native, AiModelConfiguration.AssistantResponseFormat.JSON_SCHEMA)
        assertEquals(AiStepOutcome.TOOL_CALLS, response.outcome)
        assertTrue((response.messages.first().content.single() as Conversation.Message.ContentItem.Thinking).isVisible)
        assertEquals("commentary", response.messages[1].metadata["phase"])
        val messages = response.messages.mapIndexed { index, message -> userMessage().copy(
            id = Conversation.Message.Id("assistant-$index"),
            role = Conversation.Message.Role.ASSISTANT,
            content = message.content,
            providerMetadata = JsonObject((response.providerMetadata + message.metadata).mapValues { (_, value) ->
                value as? JsonElement ?: JsonPrimitive(value.toString())
            }),
        ) }
        val replay = mapper.toCreateParams("gpt-5", false, request(messages = messages)).input().get().asResponse()
        assertEquals(3, replay.size)
        assertEquals("opaque", replay[0].asReasoning().encryptedContent().get())
        assertTrue(com.openai.core.jsonMapper().writeValueAsString(replay[1]).contains("commentary"))
        assertEquals("call-1", replay[2].asFunctionCall().callId())
    }

    @Test
    fun `hosted search is completed display activity with native replay and no duplicate sources`() {
        val native = com.openai.core.jsonMapper().readValue("""{
            "id":"resp-search","model":"gpt-5","status":"completed","output":[
                {"type":"web_search_call","id":"ws-1","status":"completed","action":{
                    "type":"search","queries":["Example"],"sources":[
                        {"type":"url","url":"https://example.com/cited"},
                        {"type":"url","url":"https://example.com/unused"}
                    ]
                }},
                {"type":"message","id":"msg-1","role":"assistant","status":"completed","content":[{
                    "type":"output_text","text":"[Example](https://example.com/cited)","annotations":[
                        {"type":"url_citation","start_index":0,"end_index":36,"title":"Example","url":"https://example.com/cited"}
                    ]
                }]}
            ]
        }""", com.openai.models.responses.Response::class.java)
        val response = mapper.toRuntimeResponse(native, AiModelConfiguration.AssistantResponseFormat.TEXT)
        assertEquals(AiStepOutcome.COMPLETE, response.outcome)
        assertTrue(response.toolCalls.isEmpty(), "Hosted search must never be dispatched again")
        val activity = response.messages.first()
        val call = activity.content.filterIsInstance<Conversation.Message.ContentItem.ToolCall>().single()
        val result = activity.content.filterIsInstance<Conversation.Message.ContentItem.ToolResult>().single()
        assertEquals("web_search", call.call.name)
        assertEquals(call.id, result.toolUseId)
        assertFalse(result.isError)
        assertTrue(activity.content.none { it is Conversation.Message.ContentItem.System })
        assertTrue((result.result.single() as Conversation.Message.ContentItem.ToolResult.Data.Text).content.contains("https://example.com/unused"))
        val answer = response.messages.last().content.filterIsInstance<Conversation.Message.ContentItem.AssistantMessage>().single()
        assertEquals("[Example](https://example.com/cited)", answer.structured.fullText)
        val messages = response.messages.mapIndexed { index, message -> userMessage().copy(
            id = Conversation.Message.Id("search-$index"), role = Conversation.Message.Role.ASSISTANT,
            content = message.content,
            providerMetadata = JsonObject((response.providerMetadata + message.metadata).mapValues { (_, value) ->
                value as? JsonElement ?: JsonPrimitive(value.toString())
            }),
        ) }
        val replay = mapper.toCreateParams("gpt-5", true, request(messages = messages)).input().get().asResponse()
        assertEquals(
            kotlinx.serialization.json.Json.parseToJsonElement(com.openai.core.jsonMapper().writeValueAsString(native.output())),
            kotlinx.serialization.json.Json.parseToJsonElement(com.openai.core.jsonMapper().writeValueAsString(replay)),
        )
    }

    @Test
    fun `truncated tool arguments are not mapped to executable calls`() {
        val native = com.openai.core.jsonMapper().readValue("""{
            "id":"resp-1","model":"gpt-5","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},
            "output":[{"type":"function_call","id":"fc-1","call_id":"call-1","name":"check","arguments":"{"}]
        }""", com.openai.models.responses.Response::class.java)
        val response = mapper.toRuntimeResponse(native, AiModelConfiguration.AssistantResponseFormat.TEXT)
        assertEquals(AiStepOutcome.INCOMPLETE, response.outcome)
        assertTrue(response.toolCalls.isEmpty())
        assertEquals("max_output_tokens", response.finishReason)
    }

    @Test
    fun `failed stream preserves the provider error code`() {
        val native = com.openai.core.jsonMapper().readValue("""{
            "id":"resp-failed","model":"gpt-5","status":"failed","output":[],
            "error":{"code":"subscription_sharing_usage_limit_exceeded","message":"Usage unavailable"}
        }""", com.openai.models.responses.Response::class.java)

        val response = mapper.toRuntimeResponse(native, AiModelConfiguration.AssistantResponseFormat.TEXT)

        assertEquals(AiStepOutcome.FAILED, response.outcome)
        assertEquals("subscription_sharing_usage_limit_exceeded", response.finishReason)
        assertEquals("subscription_sharing_usage_limit_exceeded", response.providerMetadata["responseErrorCode"])
    }

    @Test
    fun `OpenAI-compatible reasoning dialect and tool extensions round trip`() {
        val compatible = OpenAiSdkMessageMapper(AiConnection.Kind.OPENAI_COMPATIBLE, "deepseek", "deepseek-reasoner")
        val native = com.openai.core.jsonMapper().readValue("""{
            "id":"completion-1","model":"deepseek-reasoner","choices":[{"index":0,"finish_reason":"tool_calls","message":{
                "role":"assistant","reasoning_content":"Compare both sources.","content":"I will check.",
                "tool_calls":[{"id":"call-1","type":"function","function":{"name":"check","arguments":"{}"},"extra_content":{"signature":"attached-to-call"}}]
            }}]
        }""", com.openai.models.chat.completions.ChatCompletion::class.java)
        val response = compatible.toRuntimeResponse(native, AiModelConfiguration.AssistantResponseFormat.JSON_SCHEMA,
            com.openai.models.chat.completions.ChatCompletionCreateParams.builder().model("deepseek-reasoner").addUserMessage("test").build())
        val message = response.messages.single()
        assertEquals("Compare both sources.", (message.content.first() as Conversation.Message.ContentItem.Thinking).thinking)
        val replay = compatible.toCreateParams("deepseek-reasoner", request(messages = listOf(userMessage().copy(
            role = Conversation.Message.Role.ASSISTANT,
            content = message.content,
            providerMetadata = JsonObject(message.metadata.mapValues { (_, value) -> value as? JsonElement ?: JsonPrimitive(value.toString()) }),
        ))))
        val payload = com.openai.core.jsonMapper().writeValueAsString(replay.messages().last())
        assertTrue(payload.contains("reasoning_content"))
        assertTrue(payload.contains("attached-to-call"))
    }

    @Test
    fun `ZAI reasoning and finish reasons map without losing replay state`() {
        val zai = OpenAiSdkMessageMapper(AiConnection.Kind.ZAI_API, "zai", "glm-5.4")
        val sent = com.openai.models.chat.completions.ChatCompletionCreateParams.builder()
            .model("glm-5.4")
            .addUserMessage("test")
            .build()
        for ((finishReason, expected) in listOf(
            "stop" to AiStepOutcome.COMPLETE,
            "sensitive" to AiStepOutcome.REFUSED,
            "model_context_window_exceeded" to AiStepOutcome.INCOMPLETE,
            "network_error" to AiStepOutcome.FAILED,
        )) {
            val native = com.openai.core.jsonMapper().readValue("""{
                "id":"completion-$finishReason","model":"glm-5.4","choices":[{"index":0,
                "finish_reason":"$finishReason","message":{"role":"assistant",
                "reasoning_content":"Preserved reasoning.","content":"Answer"}}]
            }""", com.openai.models.chat.completions.ChatCompletion::class.java)
            val response = zai.toRuntimeResponse(
                native,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
                sent,
            )
            assertEquals(expected, response.outcome)
            assertEquals(finishReason, response.finishReason)
            val message = response.messages.single()
            assertEquals(
                "Preserved reasoning.",
                message.content.filterIsInstance<Conversation.Message.ContentItem.Thinking>().single().thinking,
            )
            assertEquals(AiConnection.Kind.ZAI_API.name, message.metadata["provider"])
        }
    }

    private val mapper = OpenAiResponsesMessageMapper(
        connectionId = "openai-api",
        modelConfigurationId = "openai-api-gpt-5",
        modelName = "gpt-5",
    )

    @Test
    fun `agent allowlist gates hosted search separately from external functions`() {
        val input = request(tools = listOf(testTool()))
        val blocked = mapper.toCreateParams("gpt-5", true, input.copy(options = input.options.copy(
            toolAccess = com.gromozeka.domain.tool.ToolAccessPolicy.AllowOnly(),
        )))
        assertTrue(blocked.tools().get().none { it.isWebSearch() })
        val policy = com.gromozeka.domain.tool.ToolAccessPolicy.AllowOnly(setOf(
            com.gromozeka.domain.tool.ProviderNativeTool.OPENAI_API_WEB_SEARCH.catalogEntry().selector(true),
        ))
        val allowed = mapper.toCreateParams("gpt-5", true, input.copy(options = input.options.copy(toolAccess = policy)))
        assertTrue(allowed.tools().get().any { it.isWebSearch() })
    }

    @Test
    fun `SIWC request policy keeps public Responses semantics without API-only fields`() {
        val siwc = OpenAiResponsesMessageMapper(
            connectionId = "openai-siwc",
            modelConfigurationId = "openai-siwc-gpt",
            modelName = "gpt-test",
            provider = AiConnection.Kind.OPENAI_SIWC.name,
            nativeCompactionProvider = null,
            requestFeatures = OpenAiResponsesRequestFeatures(maxOutputTokens = false),
            webSearchTool = com.gromozeka.domain.tool.ProviderNativeTool.OPENAI_SIWC_WEB_SEARCH,
            functionNamespace = "functions",
        )
        val base = request(tools = listOf(testTool()))
        val allowed = base.copy(options = base.options.copy(
            maxOutputTokens = 123,
            toolAccess = com.gromozeka.domain.tool.ToolAccessPolicy.AllowOnly(setOf(
                com.gromozeka.domain.tool.ProviderNativeTool.OPENAI_SIWC_WEB_SEARCH.catalogEntry().selector(true),
            )),
        ))
        val params = siwc.toCreateParams("gpt-test", webSearchEnabled = true, allowed)

        assertFalse(params.maxOutputTokens().isPresent)
        assertEquals(false, params.store().orElseThrow())
        assertTrue(params.tools().orElseThrow().any { it.isWebSearch() })
        val namespace = params.tools().orElseThrow().single { it.isNamespace() }.asNamespace()
        assertEquals("functions", namespace.name())
        assertEquals("test_tool", namespace.tools().single().asFunction().name())
        assertTrue(params.tools().orElseThrow().none { it.isFunction() })

        val required = siwc.toCreateParams(
            "gpt-test",
            webSearchEnabled = true,
            allowed.copy(options = allowed.options.copy(toolChoice = AiToolChoice.RequiredTool("test_tool"))),
        ).toolChoice().orElseThrow()
        assertTrue(required.isAllowed())
        assertEquals(com.openai.models.responses.ToolChoiceAllowed.Mode.REQUIRED, required.asAllowed().mode())
        assertEquals(
            mapOf(
                "type" to com.openai.core.JsonValue.from("function"),
                "name" to com.openai.core.JsonValue.from("test_tool"),
            ),
            required.asAllowed().tools().single()._additionalProperties(),
        )

        val apiOnlyPolicy = allowed.copy(options = allowed.options.copy(
            toolAccess = com.gromozeka.domain.tool.ToolAccessPolicy.AllowOnly(setOf(
                com.gromozeka.domain.tool.ProviderNativeTool.OPENAI_API_WEB_SEARCH.catalogEntry().selector(true),
            )),
        ))
        assertTrue(siwc.toCreateParams("gpt-test", true, apiOnlyPolicy).tools().orElse(emptyList()).none { it.isWebSearch() })

        val toolCall = userMessage().copy(
            id = Conversation.Message.Id("assistant-tool-call"),
            role = Conversation.Message.Role.ASSISTANT,
            content = listOf(
                Conversation.Message.ContentItem.ToolCall(
                    id = Conversation.Message.ContentItem.ToolCall.Id("call-1"),
                    call = Conversation.Message.ContentItem.ToolCall.Data("test_tool", JsonObject(emptyMap())),
                )
            ),
        )
        val toolOutput = userMessage().copy(
            id = Conversation.Message.Id("user-tool-output"),
            content = listOf(
                Conversation.Message.ContentItem.ToolResult(
                    toolUseId = Conversation.Message.ContentItem.ToolCall.Id("call-1"),
                    toolName = "test_tool",
                    result = listOf(Conversation.Message.ContentItem.ToolResult.Data.Text("ok")),
                    isError = false,
                )
            ),
        )
        val replay = siwc.toCreateParams(
            "gpt-test",
            webSearchEnabled = false,
            request(messages = listOf(toolCall, toolOutput)),
        ).input().orElseThrow().asResponse()
        assertEquals("functions", replay[0].asFunctionCall().namespace().orElseThrow())
        assertEquals("functions", replay[1].asFunctionCallOutput().namespace().orElseThrow())
        assertEquals("test_tool", replay[1].asFunctionCallOutput().name().orElseThrow())

        val flattenedCall = com.openai.core.jsonMapper().readValue("""{
            "id":"resp-tool","model":"gpt-test","status":"completed","output":[
                {"type":"function_call","id":"fc-1","call_id":"call-1","name":"test_tool","arguments":"{}","status":"completed"}
            ]
        }""", com.openai.models.responses.Response::class.java)
        val mappedCall = siwc.toRuntimeResponse(flattenedCall, AiModelConfiguration.AssistantResponseFormat.TEXT)
        assertEquals(AiStepOutcome.TOOL_CALLS, mappedCall.outcome)
        assertEquals("test_tool", mappedCall.toolCalls.single().call.name)
    }

    @Test
    fun `adds hosted web search alongside function tools`() {
        val params = mapper.toCreateParams(
            modelName = "gpt-5",
            webSearchEnabled = true,
            request = request(tools = listOf(testTool())),
        )

        val tools = params.tools().get()
        assertEquals(2, tools.size)
        assertTrue(tools.any { it.isFunction() && it.asFunction().name() == "test_tool" })
        assertTrue(tools.any { it.isWebSearch() })
        assertTrue(params.include().get().contains(ResponseIncludable.WEB_SEARCH_CALL_ACTION_SOURCES))
        assertTrue(params.include().get().contains(ResponseIncludable.REASONING_ENCRYPTED_CONTENT))
    }

    @Test
    fun `does not send hosted web search when connection disables it`() {
        val params = mapper.toCreateParams(
            modelName = "gpt-5",
            webSearchEnabled = false,
            request = request(tools = listOf(testTool())),
        )

        val tools = params.tools().get()
        assertEquals(1, tools.size)
        assertTrue(tools.single().isFunction())
        assertEquals(
            listOf(ResponseIncludable.REASONING_ENCRYPTED_CONTENT),
            params.include().get(),
        )
    }

    @Test
    fun `tool choice none disables function and hosted tools`() {
        val params = mapper.toCreateParams(
            modelName = "gpt-5",
            webSearchEnabled = true,
            request = request(
                tools = listOf(testTool()),
                toolChoice = AiToolChoice.None,
            ),
        )

        assertFalse(params.tools().isPresent)
        assertEquals(
            listOf(ResponseIncludable.REASONING_ENCRYPTED_CONTENT),
            params.include().get(),
        )
        assertEquals("none", params.toolChoice().get().asOptions().asString())
    }

    @Test
    fun `replays encrypted reasoning state for matching OpenAI connection and model`() {
        val reasoningMessage = Conversation.Message(
            id = Conversation.Message.Id("reasoning-message"),
            conversationId = Conversation.Id("conversation-1"),
            role = Conversation.Message.Role.ASSISTANT,
            content = emptyList(),
            providerMetadata = JsonObject(
                mapOf(
                    "provider" to JsonPrimitive("OPENAI_API"),
                    "connectionId" to JsonPrimitive("openai-api"),
                    "model" to JsonPrimitive("gpt-5"),
                    "openAiApiReasoningItems" to JsonArray(
                        listOf(
                            JsonObject(
                                mapOf(
                                    "id" to JsonPrimitive("rs_123"),
                                    "summary" to JsonArray(emptyList()),
                                    "encrypted_content" to JsonPrimitive("encrypted-state"),
                                )
                            )
                        )
                    ),
                )
            ),
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        )

        val params = mapper.toCreateParams(
            modelName = "gpt-5",
            webSearchEnabled = true,
            request = request(messages = listOf(reasoningMessage, userMessage())),
        )

        val reasoning = params.input().get().asResponse().first().asReasoning()
        assertEquals("rs_123", reasoning.id())
        assertEquals("encrypted-state", reasoning.encryptedContent().get())
    }

    @Test
    fun `reads typed and custom model ids from Responses SDK`() {
        assertEquals(
            "gpt-4o-mini",
            ResponsesModel.ofChat(ChatModel.GPT_4O_MINI).providerModelId(),
        )
        assertEquals(
            "future-model",
            ResponsesModel.ofString("future-model").providerModelId(),
        )
    }

    @Test
    fun `appends uncited hosted search sources without duplicating inline citations`() {
        val messages = listOf(
            AiAssistantMessage(
                content = listOf(
                    Conversation.Message.ContentItem.AssistantMessage(
                        structured = Conversation.Message.StructuredText(
                            fullText = "Answer with [citation](https://example.com/cited)."
                        )
                    )
                )
            )
        )

        val result = appendWebSources(
            messages = messages,
            sourceUrls = listOf(
                "https://example.com/cited",
                "https://example.com/source",
                "https://example.com/source",
            ),
        )
        val text = result.single().content
            .filterIsInstance<Conversation.Message.ContentItem.AssistantMessage>()
            .single()
            .structured.fullText

        assertEquals(
            "Answer with [citation](https://example.com/cited).\n\nSources:\n- <https://example.com/source>",
            text,
        )
    }

    @Test
    fun `maps binary screenshot tool result to a Responses image output`() {
        val params = mapper.toCreateParams(
            modelName = "gpt-5",
            webSearchEnabled = false,
            request = request(messages = listOf(imageToolResultMessage())),
        )

        val output = params.input().orElseThrow().asResponse().single()
            .asFunctionCallOutput().output().asResponseFunctionCallOutputItemList().single()

        assertTrue(output.isInputImage())
        assertEquals("data:image/png;base64,AQID", output.asInputImage().imageUrl().orElseThrow())
    }

    @Test
    fun `maps binary document tool result to a Responses file output`() {
        val params = mapper.toCreateParams(
            modelName = "gpt-5",
            webSearchEnabled = false,
            request = request(messages = listOf(documentToolResultMessage())),
        )

        val output = params.input().orElseThrow().asResponse().single()
            .asFunctionCallOutput().output().asResponseFunctionCallOutputItemList().single()

        assertTrue(output.isInputFile())
        assertEquals("report.pdf", output.asInputFile().filename().orElseThrow())
        assertEquals(
            "data:application/pdf;base64,AQID",
            output.asInputFile().fileData().orElseThrow(),
        )
    }

    private fun request(
        tools: List<AiToolCallback> = emptyList(),
        toolChoice: AiToolChoice = AiToolChoice.Auto,
        messages: List<Conversation.Message> = listOf(userMessage()),
    ): AiRuntimeRequest = AiRuntimeRequest(
        systemPrompts = listOf("Answer precisely."),
        messages = messages,
        tools = tools,
        options = AiRuntimeOptions(toolChoice = toolChoice),
    )

    private fun userMessage() = Conversation.Message(
        id = Conversation.Message.Id("message-1"),
        conversationId = Conversation.Id("conversation-1"),
        role = Conversation.Message.Role.USER,
        content = listOf(Conversation.Message.ContentItem.UserMessage("Current Kotlin release?")),
        createdAt = Instant.parse("2026-01-01T00:00:00Z"),
    )

    private fun imageToolResultMessage() = Conversation.Message(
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

    private fun documentToolResultMessage() = Conversation.Message(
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

    private fun testTool(): AiToolCallback = object : AiToolCallback {
        override val metadata = ServerToolMetadata
        override val definition = AiToolDefinition(
            name = "test_tool",
            description = "Test function tool",
            inputSchema = """{"type":"object","properties":{}}""",
        )

        override fun call(toolInput: String, context: ToolExecutionContext?): String = "ok"
    }
}

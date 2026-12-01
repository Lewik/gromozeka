package com.gromozeka.infrastructure.ai.openai.subscription

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Conversation.Message.ContentItem
import com.gromozeka.domain.model.Conversation.Message.ContentItem.ContextCompactionResult as Checkpoint
import com.gromozeka.domain.model.CompactionMessageHeader
import com.gromozeka.domain.model.recordRetainedOpenAiReplay
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiReasoningConfig
import com.gromozeka.domain.model.ai.AiReasoningEffort
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.infrastructure.ai.openai.OpenAiProviderStateTokenEstimate
import com.gromozeka.infrastructure.ai.openai.OpenAiProviderStateTokenEstimator
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.ServerToolMetadata
import com.gromozeka.domain.tool.ToolExecutionContext
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class OpenAiSubscriptionCompactionTest {
    @Test
    fun selectiveSummaryAtTheEndDoesNotSuppressRequiredNativeCompaction() = runBlocking {
        Fixture().use { fixture ->
            val original = request()
            val source = original.messages.last()
            val summary = source.copy(id = Conversation.Message.Id("selective"), role = Conversation.Message.Role.ASSISTANT,
                content = listOf(ContentItem.ContextCompactionResult(
                    payload = ContentItem.ContextCompactionResult.Payload.ReadableSummary("Continue implementation"),
                    origin = ContentItem.ContextCompactionResult.Origin.USER_REQUESTED,
                    coverage = ContentItem.ContextCompactionResult.Coverage.SELECTED_MESSAGES,
                    sourceMessageIds = listOf(source.id),
                )))
            val request = original.copy(messages = original.messages + summary)
            val mapped = fixture.mapper.toRequest(request, profile, "conversation", connectionId = "connection")
            assertEquals(AiStepOutcome.CONTINUE, fixture.compact(request, mapped)?.outcome)
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test
    fun compactsBeforeInferenceAndReplaysThePersistedCheckpointAfterRestart() = runBlocking {
        Fixture().use { fixture ->
            val request = request()
            val mapped = fixture.mapper.toRequest(request, profile, "conversation", connectionId = "connection")
            val response = requireNotNull(fixture.compact(request, mapped))
            assertEquals(AiStepOutcome.CONTINUE, response.outcome)
            assertTrue(response.toolCalls.isEmpty())
            assertEquals(1, fixture.requests.size)
            val sent = fixture.requests.single()
            assertEquals(JsonPrimitive("compaction_trigger"), sent.getValue("input").jsonArray.last().jsonObject["type"])
            assertEquals(JsonPrimitive("additional_tools"), sent.getValue("input").jsonArray.first().jsonObject["type"])
            assertNull(sent["context_management"])
            assertNull(sent["text"])
            assertEquals(9_000, response.usage?.totalInputTokens)
            assertNull(response.contextUsage, "A byte estimate is not measured context usage")
            val checkpoint = persisted(response).single()
            val compacted = checkpoint.content.single() as Checkpoint
            val state = (compacted.payload as Checkpoint.Payload.OpaqueProviderState).state
            val retainedTokens = state.getValue("retained_input").jsonArray.sumOf {
                OpenAiProviderStateTokenEstimate.itemTokens(
                    it.jsonObject,
                    opaqueCiphertextPolicy = OpenAiProviderStateTokenEstimate.OpaqueCiphertextPolicy.EXCLUDE,
                )
            }
            assertEquals(retainedTokens + 100, fixture.tokenEstimator.providerStateTokens(compacted))
            assertTrue(compacted.sourceMessageIds.isEmpty())
            assertEquals(request.messages.last().id, compacted.sourceBoundaryMessageId)
            val restored = Json.decodeFromString(Conversation.Message.serializer(),
                Json.encodeToString(Conversation.Message.serializer(), checkpoint))
            val resumed = request.copy(messages = request.messages + restored)
            val freshMapper = OpenAiSubscriptionRequestMapper()
            val replay = freshMapper.toRequest(resumed, profile, "conversation", connectionId = "connection")
            assertEquals(listOf("message", "message", "compaction"), replay.input.map { it.getValue("type").toString().trim('"') })
            assertEquals(JsonPrimitive("Continue the implementation."), replay.input[1].getValue("content")
                .jsonArray.first().jsonObject.getValue("text"))
            assertEquals(JsonPrimitive("opaque-checkpoint"), replay.input.last()["encrypted_content"])
            assertTrue("input_token_measurement" !in replay.input.last())
            assertEquals(replay, freshMapper.toRequest(resumed, profile, "conversation", connectionId = "connection"))

        }
    }

    @Test
    fun compactOnlyUsesTheActualResponsesLiteToolsAndReasoningOverride() = runBlocking {
        Fixture().use { fixture ->
            val modelProfile = profile.copy(supportedReasoningEfforts = listOf("low", "xhigh"))
            val request = request().copy(
                tools = listOf(inspectTool),
                options = AiRuntimeOptions(reasoning = AiReasoningConfig(effort = AiReasoningEffort.XHIGH)),
            )
            val mapped = fixture.mapper.toRequest(request, modelProfile, "conversation", connectionId = "connection")
            fixture.compact(request, mapped, modelProfile)

            val sent = fixture.requests.single()
            val additionalTools = sent.getValue("input").jsonArray.first().jsonObject
            val namespace = additionalTools.getValue("tools").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("functions"), namespace["name"])
            assertEquals(JsonPrimitive("inspect_state"), namespace.getValue("tools").jsonArray.single().jsonObject["name"])
            assertEquals(JsonPrimitive("xhigh"), sent.getValue("reasoning").jsonObject["effort"])
        }
    }

    @Test
    fun explicitCompactionRejectsUnsupportedProfileWithoutInference() = runBlocking {
        Fixture().use { fixture ->
            val input = request()
            val mapped = fixture.mapper.toRequest(input, profile, "conversation")
            assertFailsWith<IllegalArgumentException> { fixture.compact(input, mapped, profile.copy(useResponsesLite = false)) }
            assertTrue(fixture.requests.isEmpty())
            val small = input.copy(messages = listOf(user("small", "Hello")))
            fixture.compact(small, mapped.copy(input = listOf(userItem("Hello"))))
            assertEquals(1, fixture.requests.size, "The executor does not implement a second threshold policy")
        }
    }

    @Test
    fun usesPersistedMeasuredUsageWhenTheEstimateIsTooSmallAndIgnoresOtherScopes() {
        Fixture().use { fixture ->
            val mapped = OpenAiSubscriptionResponsesRequest(model = profile.slug, input = listOf(userItem("Hello")))
            val measured = user("measured", "Hello").copy(providerMetadata = buildJsonObject {
                put("provider", AiConnection.Kind.OPENAI_SUBSCRIPTION.name)
                put("connectionId", "connection"); put("modelConfigurationId", "configuration"); put("gromozekaReplayThreadId", "thread")
                put("model", profile.slug)
                put(OpenAiSubscriptionCompaction.CONTEXT_TOKENS_KEY, 900_000)
                put(OpenAiSubscriptionCompaction.CONTEXT_ESTIMATE_KEY, 2)
                put(OpenAiSubscriptionCompaction.CONTEXT_ESTIMATOR_KEY,
                    OpenAiSubscriptionCompaction.contextEstimatorId(fixture.tokenEstimator))
            })
            assertTrue(inspect(fixture, listOf(measured), mapped, "connection") >= 900_000)
            val stale = measured.copy(providerMetadata = JsonObject(measured.providerMetadata - OpenAiSubscriptionCompaction.CONTEXT_ESTIMATOR_KEY))
            assertTrue(inspect(fixture, listOf(stale), mapped, "connection") < 100)
            assertTrue(inspect(fixture, listOf(measured), mapped, "other") < 100)
            assertTrue(inspect(fixture, listOf(measured), mapped.copy(model = "other"), "connection") < 100)
            val changedPrefix = mapped.copy(instructions = "new instructions ".repeat(100))
            assertTrue(inspect(fixture, listOf(measured), changedPrefix, "connection") > 900_000)
        }
    }

    @Test
    fun replaysEncryptedTailOnInferenceAndNextLiteCompaction() = runBlocking {
        Fixture().use { fixture ->
            fun reasoning(id: String) = buildJsonObject {
                put("type", "reasoning")
                put("id", id)
                put("summary", JsonArray(emptyList()))
                put("encrypted_content", "encrypted-$id")
            }
            fun stored(item: JsonObject): Conversation.Message {
                val parsed = fixture.responseMapper.toRuntimeResponse(listOf(item),
                    OpenAiSubscriptionCompletedResponse("response", "completed"), "conversation", "connection",
                    "configuration", profile.slug, AiModelConfiguration.AssistantResponseFormat.TEXT)
                return persisted(parsed).single().copy(id = Conversation.Message.Id(item.getValue("id").jsonPrimitive.content))
            }
            val prefixReasoning = reasoning("rs_prefix")
            val tailReasoning = reasoning("rs_tail")
            val prefix = listOf(user("old", "First task"), stored(prefixReasoning))
            val suffix = listOf(user("new", "Next task"), stored(tailReasoning))
            val original = request().copy(messages = prefix, options = AiRuntimeOptions(toolContext = mapOf("threadId" to "thread")))
            fun mapped(request: AiRuntimeRequest) = fixture.mapper.toRequest(request, profile, "conversation", connectionId = "connection")
            val generated = persisted(fixture.compact(original, mapped(original))).single()
            val item = generated.content.single() as Checkpoint
            val transition = Checkpoint.HistoryTransition(Conversation.Thread.Id("thread"), Conversation.Thread.Id("next"))
            val checkpoint = generated.copy(content = listOf(item.copy(historyTransition = transition)))
                .recordRetainedOpenAiReplay(previous = null, suffix.map(CompactionMessageHeader::from))
            val next = original.copy(messages = listOf(checkpoint) + suffix, options = AiRuntimeOptions(toolContext = mapOf("threadId" to "next")))
            fixture.client.create(testModelConfiguration("connection"),
                OpenAiSubscriptionSession("access", "refresh", null, "account", Long.MAX_VALUE),
                "conversation", mapped(next), profile, AiModelConfiguration.AssistantResponseFormat.TEXT)
            fixture.compact(next, mapped(next))

            val inputs = fixture.requests.map { it.getValue("input").jsonArray }
            assertEquals(listOf(true, false, true), inputs.map { it.last().jsonObject["type"] == JsonPrimitive("compaction_trigger") })
            assertEquals(listOf(prefixReasoning, tailReasoning, tailReasoning), inputs.map { items ->
                items.single { it.jsonObject["type"] == JsonPrimitive("reasoning") }
            })
        }
    }

    @Test
    fun incompleteOrMalformedCompactionNeverCreatesACheckpoint() = runBlocking<Unit> {
        for (output in listOf(
            """{"type":"message","role":"assistant","content":"Not a checkpoint"}""",
            """{"type":"compaction","encrypted_content":""}""",
        )) {
            Fixture(output = output).use { fixture ->
                val request = request()
                val mapped = fixture.mapper.toRequest(request, profile, "conversation")
                assertFailsWith<IllegalStateException> { fixture.compact(request, mapped) }
            }
        }
        Fixture(status = "incomplete").use { fixture ->
            val request = request()
            assertFailsWith<IllegalStateException> {
                fixture.compact(request, fixture.mapper.toRequest(request, profile, "conversation"))
            }
        }
        for (extra in listOf(
            """{"type":"compaction","encrypted_content":"second-checkpoint"}""",
            """{"type":"function_call","call_id":"call","name":"delete_file","arguments":"{}"}""",
        )) {
            Fixture(extraOutput = extra).use { fixture ->
                val request = request()
                assertFailsWith<IllegalStateException> {
                    fixture.compact(request, fixture.mapper.toRequest(request, profile, "conversation"))
                }
            }
        }
    }

    @Test
    fun retentionIsBoundedAndDoesNotReplayToolCallsAsNewActions() {
        Fixture().use { fixture ->
            val input = listOf(userItem("old".repeat(1000)), userItem("recent"),
                Json.parseToJsonElement("""{"type":"function_call","name":"delete_file","call_id":"call","arguments":"{}"}""").jsonObject,
                Json.parseToJsonElement("""{"type":"function_call_output","call_id":"call","output":"done"}""").jsonObject)
            assertEquals(listOf(userItem("recent")), fixture.compaction.retainUserInput(input, 20))
            assertTrue(fixture.compaction.retainUserInput(input, 0).isEmpty())
            val image = Json.parseToJsonElement("""{"type":"input_image","image_url":"data:image/png;base64,${"a".repeat(100_000)}"}""").jsonObject
            assertFailsWith<com.gromozeka.domain.model.ai.AiRequestTokenEstimationUnavailableException> {
                fixture.compaction.estimateRequestTokens(OpenAiSubscriptionResponsesRequest(
                    model = profile.slug, input = listOf(image),
                ))
            }
            val userWithImage = JsonObject(userItem("Describe the screenshot") + ("content" to JsonArray(
                userItem("Describe the screenshot").getValue("content").jsonArray + image,
            )))
            assertEquals(listOf(userItem("Describe the screenshot")), fixture.compaction.retainUserInput(listOf(userWithImage), 100))
        }
    }

    @Test
    fun recordsInputAndOutputUsageForTheNextModelStep() {
        Fixture().use { fixture ->
            val request = AiRuntimeRequest(emptyList(), listOf(user("hello", "Hello")))
            val mapped = OpenAiSubscriptionResponsesRequest(model = profile.slug, input = listOf(userItem("Hello")))
            val parsed = OpenAiSubscriptionParsedResponse(
                outputItems = listOf(Json.parseToJsonElement("""{"type":"message","role":"assistant","content":"Hello back"}""").jsonObject),
                completed = OpenAiSubscriptionCompletedResponse("response", "completed", OpenAiSubscriptionUsage(inputTokens = 1000, outputTokens = 100)),
            )
            val response = fixture.responseMapper.toRuntimeResponse(parsed.outputItems, parsed.completed,
                "conversation", "connection", "configuration", profile.slug, AiModelConfiguration.AssistantResponseFormat.TEXT)
            val recorded = fixture.compaction.recordContextUsage(
                request,
                mapped,
                parsed,
                response,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
                profile,
                fixture.tokenEstimator,
            )
            assertEquals(1100L, recorded.providerMetadata[OpenAiSubscriptionCompaction.CONTEXT_TOKENS_KEY])
            val replay = mapped.copy(input = mapped.input + fixture.mapper.toReplayItems(parsed.outputItems,
                AiModelConfiguration.AssistantResponseFormat.TEXT, profile))
            assertEquals(1100, inspect(fixture, persisted(recorded), replay, "connection"))
        }
    }

    @Test
    fun `measured usage does not subtract guessed ciphertext when opaque reasoning disappears`() {
        Fixture().use { fixture ->
            val request = AiRuntimeRequest(emptyList(), listOf(user("hello", "Hello")))
            val mapped = OpenAiSubscriptionResponsesRequest(model = profile.slug, input = listOf(userItem("Hello")))
            val reasoning = buildJsonObject {
                put("type", "reasoning")
                put("id", "reasoning")
                put("summary", JsonArray(emptyList()))
                put("encrypted_content", "a".repeat(100_000))
            }
            val parsed = OpenAiSubscriptionParsedResponse(
                outputItems = listOf(reasoning),
                completed = OpenAiSubscriptionCompletedResponse(
                    "response",
                    "completed",
                    OpenAiSubscriptionUsage(inputTokens = 1000, outputTokens = 100),
                ),
            )
            val response = fixture.responseMapper.toRuntimeResponse(
                parsed.outputItems,
                parsed.completed,
                "conversation",
                "connection",
                "configuration",
                profile.slug,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
            )
            val recorded = fixture.compaction.recordContextUsage(
                request,
                mapped,
                parsed,
                response,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
                profile,
                fixture.tokenEstimator,
            )
            val messages = persisted(recorded)
            val replay = mapped.copy(input = mapped.input + reasoning)

            assertEquals(1100, inspect(fixture, messages, replay, "connection"))
            assertEquals(1100, inspect(fixture, messages, mapped, "connection"))
        }
    }

    @Test
    fun `successful image response calibrates with model policy and persisted dimensions`() {
        Fixture().use { fixture ->
            val imageRequest = AiRuntimeRequest(
                systemPrompts = emptyList(),
                messages = listOf(user("image", "").copy(content = listOf(
                    ContentItem.UserMessage("Inspect this image"),
                    ContentItem.ImageItem(
                        source = Conversation.Message.ImageSource.Base64ImageSource("AAAA", "image/png"),
                        imageDimensions = Conversation.Message.ImageDimensions(1024, 1024),
                    ),
                ))),
            )
            val mapped = fixture.mapper.toRequest(imageRequest, profile, "conversation", connectionId = "connection")
            val parsed = OpenAiSubscriptionParsedResponse(
                outputItems = listOf(Json.parseToJsonElement(
                    """{"type":"message","role":"assistant","content":"Image inspected"}"""
                ).jsonObject),
                completed = OpenAiSubscriptionCompletedResponse(
                    "response",
                    "completed",
                    OpenAiSubscriptionUsage(inputTokens = 1000, outputTokens = 100),
                ),
            )
            val response = fixture.responseMapper.toRuntimeResponse(
                parsed.outputItems,
                parsed.completed,
                "conversation",
                "connection",
                "configuration",
                profile.slug,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
            )

            val recorded = fixture.compaction.recordContextUsage(
                imageRequest,
                mapped,
                parsed,
                response,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
                profile,
                fixture.tokenEstimator,
            )

            assertTrue((recorded.providerMetadata[OpenAiSubscriptionCompaction.CONTEXT_ESTIMATE_KEY] as Long) > 1_229)
            assertEquals(OpenAiSubscriptionCompaction.contextEstimatorId(fixture.tokenEstimator),
                recorded.providerMetadata[OpenAiSubscriptionCompaction.CONTEXT_ESTIMATOR_KEY])
        }
    }

    @Test
    fun `successful document response skips unavailable context calibration`() {
        Fixture().use { fixture ->
            val documentRequest = AiRuntimeRequest(
                systemPrompts = emptyList(),
                messages = listOf(user("document", "").copy(content = listOf(
                    ContentItem.UserMessage("Inspect this report"),
                    ContentItem.DocumentItem(Conversation.Message.DocumentSource.Base64DocumentSource(
                        data = "AQID",
                        mediaType = "application/pdf",
                        fileName = "report.pdf",
                    )),
                ))),
            )
            val mapped = fixture.mapper.toRequest(
                documentRequest,
                profile,
                "conversation",
                connectionId = "connection",
            )
            assertTrue(mapped.input.single().getValue("content").jsonArray.any {
                it.jsonObject["type"] == JsonPrimitive("input_file")
            })
            val parsed = OpenAiSubscriptionParsedResponse(
                outputItems = listOf(Json.parseToJsonElement(
                    """{"type":"message","role":"assistant","content":"Report inspected"}"""
                ).jsonObject),
                completed = OpenAiSubscriptionCompletedResponse(
                    "response",
                    "completed",
                    OpenAiSubscriptionUsage(inputTokens = 1000, outputTokens = 100),
                ),
            )
            val response = fixture.responseMapper.toRuntimeResponse(
                parsed.outputItems,
                parsed.completed,
                "conversation",
                "connection",
                "configuration",
                profile.slug,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
            )

            val recorded = fixture.compaction.recordContextUsage(
                documentRequest,
                mapped,
                parsed,
                response,
                AiModelConfiguration.AssistantResponseFormat.TEXT,
                profile,
                fixture.tokenEstimator,
            )

            assertSame(response, recorded)
            assertNull(recorded.providerMetadata[OpenAiSubscriptionCompaction.CONTEXT_TOKENS_KEY])
        }
    }

    @Test
    fun `after COW sparse and full history discard pre-compaction measured usage`() {
        Fixture().use { fixture ->
            val measured = user("measured", "").copy(role = Conversation.Message.Role.ASSISTANT,
                content = listOf(ContentItem.AssistantMessage(Conversation.Message.StructuredText("answer"))),
                providerMetadata = buildJsonObject {
                    put("provider", "OPENAI_SUBSCRIPTION"); put("connectionId", "connection"); put("modelConfigurationId", "configuration"); put("gromozekaReplayThreadId", "thread"); put("model", profile.slug)
                    put(OpenAiSubscriptionCompaction.CONTEXT_TOKENS_KEY, 9000)
                    put(OpenAiSubscriptionCompaction.CONTEXT_ESTIMATE_KEY, 100)
                })
            val invalid = measured.copy(id = Conversation.Message.Id("invalid"), providerMetadata = JsonObject(
                measured.providerMetadata + (OpenAiSubscriptionCompaction.CONTEXT_TOKENS_KEY to JsonPrimitive("unknown"))))
            val summary = user("summary", "").copy(role = Conversation.Message.Role.ASSISTANT, content = listOf(
                ContentItem.ContextCompactionResult(ContentItem.ContextCompactionResult.Payload.ReadableSummary("summary"),
                    ContentItem.ContextCompactionResult.Origin.USER_REQUESTED,
                    sourceMessageIds = listOf(measured.id, invalid.id),
                    coverage = ContentItem.ContextCompactionResult.Coverage.SELECTED_MESSAGES)))
            val history = listOf(user("old", "old"), measured, invalid, summary, user("new", "new"))
            val selected = com.gromozeka.domain.model.selectModelHistoryMessageIds(
                history.map { com.gromozeka.domain.model.MessageContextHeader(it.id, com.gromozeka.domain.model.MessageContextMetadata.from(it)) },
                history.filter { com.gromozeka.domain.model.MessageContextMetadata.from(it).hasCompaction }, "OPENAI_SUBSCRIPTION")
            val sparse = history.filter { it.id in selected }
            val request = AiRuntimeRequest(emptyList(), history)
            val mapped = fixture.mapper.toRequest(request, profile, "conversation", connectionId = "connection")
            assertEquals(mapped, fixture.mapper.toRequest(request.copy(messages = sparse), profile, "conversation", connectionId = "connection"))
            val afterCow = fixture.compaction.inspectContext(
                history,
                request,
                mapped,
                "connection",
                "configuration",
                "new-thread",
                fixture.tokenEstimator,
            )
            assertEquals(com.gromozeka.domain.model.ai.AiContextInspection.Precision.ESTIMATE, afterCow.precision)
            assertEquals(fixture.compaction.estimateRequestTokens(mapped).toInt(), afterCow.inputTokens)
            assertEquals(afterCow, fixture.compaction.inspectContext(
                sparse,
                request.copy(messages = sparse),
                mapped,
                "connection",
                "configuration",
                "new-thread",
                fixture.tokenEstimator,
            ))
            assertTrue(fixture.requests.isEmpty())
        }
    }

    private fun inspect(fixture: Fixture, messages: List<Conversation.Message>, requestBody: OpenAiSubscriptionResponsesRequest,
        connectionId: String): Int = fixture.compaction.inspectContext(
        messages,
        AiRuntimeRequest(emptyList(), messages),
        requestBody,
        connectionId,
        "configuration",
        "thread",
        fixture.tokenEstimator,
    ).inputTokens

    private fun request() = AiRuntimeRequest(
        systemPrompts = listOf("Preserve the user's task."),
        messages = listOf(user("old", "Long previous work. ".repeat(2000)), user("new", "Continue the implementation.")),
        options = AiRuntimeOptions(),
    )

    private fun user(id: String, text: String) = Conversation.Message(
        id = Conversation.Message.Id(id), conversationId = Conversation.Id("conversation"),
        role = Conversation.Message.Role.USER, content = listOf(ContentItem.UserMessage(text)),
        createdAt = Instant.parse("2026-09-13T00:00:00Z"),
    )

    private fun userItem(text: String) = buildJsonObject {
        put("type", "message")
        put("role", "user")
        put("content", JsonArray(listOf(buildJsonObject { put("type", "input_text"); put("text", text) })))
    }

    private fun persisted(response: AiRuntimeResponse) = response.messages.mapIndexed { index, message ->
        user("assistant-$index", "").copy(role = Conversation.Message.Role.ASSISTANT, content = message.content,
            providerMetadata = JsonObject((response.providerMetadata + message.metadata + ("gromozekaReplayThreadId" to "thread")).mapValues { (_, value) ->
                value as? JsonElement ?: when (value) {
                    is Number -> JsonPrimitive(value)
                    is Boolean -> JsonPrimitive(value)
                    else -> JsonPrimitive(value.toString())
                }
            }))
    }

    private class Fixture(
        output: String = """{"type":"compaction","encrypted_content":"opaque-checkpoint"}""",
        status: String = "completed",
        extraOutput: String? = null,
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<JsonObject>()
        private val server = HttpServer.create(InetSocketAddress(0), 0).apply {
            createContext("/responses") { exchange ->
                if (exchange.requestMethod == "GET") {
                    exchange.sendResponseHeaders(426, -1)
                    exchange.close()
                } else {
                    requests += Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()).jsonObject
                    val body = ("data: {\"type\":\"response.output_item.done\",\"item\":$output}\n\n" +
                        (extraOutput?.let { "data: {\"type\":\"response.output_item.done\",\"item\":$it}\n\n" } ?: "") +
                        "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"response\",\"status\":\"$status\",\"output\":[],\"usage\":{\"input_tokens\":9000,\"output_tokens\":100}}}\n\n").toByteArray()
                    exchange.responseHeaders.add("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
            }
            start()
        }
        val mapper = OpenAiSubscriptionRequestMapper()
        val responseMapper = OpenAiSubscriptionResponseMapper()
        val client = OpenAiSubscriptionResponsesClient(responseMapper, mapper, "http://127.0.0.1:${server.address.port}",
            "test", 1000, 5000, 1000, 5000, admission = TestAiAdmission())
        val compaction = OpenAiSubscriptionCompaction(client, mapper, responseMapper)
        val tokenEstimator = OpenAiProviderStateTokenEstimator(
            provider = AiConnection.Kind.OPENAI_SUBSCRIPTION.name,
            connectionId = "connection",
            modelConfigurationId = "configuration",
            modelName = profile.slug,
            imageInputTokenization = AiModelSpec.ImageInputTokenization.Patches(
                multiplierNumerator = 6,
                multiplierDenominator = 5,
                maxDimensionPixels = 65_535,
            ),
        )

        suspend fun compact(request: AiRuntimeRequest, mapped: OpenAiSubscriptionResponsesRequest,
            modelProfile: OpenAiSubscriptionModelProfile = profile) = compaction.execute(request, mapped,
            modelProfile, OpenAiSubscriptionSession("access", "refresh", null, "account", Long.MAX_VALUE),
            "conversation", "connection", testModelConfiguration("connection"), tokenEstimator)

        override fun close() = server.stop(0)
    }

    companion object {
        private val profile = OpenAiSubscriptionModelProfile("gpt-6-astra", true, true, listOf("low"), true, "low", false)
        private val inspectTool = object : AiToolCallback {
            override val definition = AiToolDefinition(
                name = "inspect_state", description = "Inspect current state", inputSchema = """{"type":"object"}""",
            )
            override val metadata = ServerToolMetadata
            override fun call(toolInput: String, context: ToolExecutionContext?) = error("Not executed")
        }
    }
}

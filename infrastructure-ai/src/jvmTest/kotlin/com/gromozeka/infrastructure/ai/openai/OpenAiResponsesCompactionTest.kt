package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.infrastructure.ai.runtime.SdkHttpClientPool
import kotlin.test.AfterTest

import com.gromozeka.infrastructure.ai.runtime.TestAiAdmission

import com.gromozeka.domain.model.*
import com.gromozeka.domain.model.Conversation.Message
import com.gromozeka.domain.model.Conversation.Message.ContentItem
import com.gromozeka.domain.model.Conversation.Message.ContentItem.ContextCompactionResult as Compaction
import com.gromozeka.domain.model.ai.*
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.infrastructure.ai.runtime.RoutingAiRuntimeProvider
import com.gromozeka.infrastructure.ai.runtime.SdkHttpTestServer
import com.openai.core.jsonMapper
import com.openai.models.responses.Response
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

class OpenAiResponsesCompactionTest {
    private val httpClients = SdkHttpClientPool()
    @AfterTest
    fun closeHttpClients() = httpClients.close()

    private val mapper = OpenAiResponsesMessageMapper(CONNECTION, "configuration", MODEL)

    @Test
    fun `Responses advertises compaction through both capability and runtime routes but Chat does not`() {
        val provider = RoutingAiRuntimeProvider(listOf(OpenAiSdkRuntimeBackend(OpenAiSdkClientFactory(Sources, httpClients), admission = TestAiAdmission(), responsesContinuations = com.gromozeka.infrastructure.ai.openai.OpenAiResponsesContinuations())))
        val responses = resolved(connection("http://127.0.0.1:1/api/llm"))
        assertTrue(provider.capabilities(responses).supportsNativeCompaction)
        assertTrue(provider.getRuntime(responses, null).capabilities.supportsNativeCompaction)
        assertEquals("OPENAI_API", responses.connection.kind.nativeCompactionProvider())
        val chat = resolved(AiConnection.OpenAiCompatible(AiConnection.Id(CONNECTION), "Chat", enabled = true,
            baseUrl = "http://127.0.0.1:1/api/llm", apiKey = SecretRef.Inline(TOKEN)))
        assertFalse(provider.capabilities(chat).supportsNativeCompaction)
        assertFalse(provider.getRuntime(chat, null).capabilities.supportsNativeCompaction)
    }

    @Test
    fun `ordinary stateless requests never enable inline compaction or impose a default output cap`() {
        val configured = mapper.toCreateParams(MODEL, false, request(listOf(text("user"))))
        assertFalse(configured.contextManagement().isPresent)
        assertEquals(false, configured.store().get())
        assertFalse(configured.previousResponseId().isPresent)
        val disabled = mapper.toCreateParams(MODEL, false, request(listOf(text("user"))).copy(options = AiRuntimeOptions()))
        assertFalse(disabled.contextManagement().isPresent)
        assertFalse(disabled.maxOutputTokens().isPresent)
    }

    @Test
    fun `checkpoint survives persistence and sparse loading without replaying the archive or losing tool pairs`() {
        val response = parse(response(COMPACT, CALL))
        assertEquals(AiStepOutcome.TOOL_CALLS, response.outcome)
        assertEquals(8000, response.usage?.totalInputTokens)
        assertNull(response.contextUsage, "Pre-compaction billing is not the retained context size")
        val generated = persist(response)
        val checkpoint = assertIs<Compaction>(generated.first().content.single())
        val checkpointState = (checkpoint.payload as Compaction.Payload.OpaqueProviderState).state
        assertEquals(40, OpenAiProviderStateTokenEstimate.state(checkpointState))
        assertEquals(Compaction.Coverage.ALL_PREVIOUS, checkpoint.coverage)
        assertEquals(Compaction.Origin.PROVIDER_AUTO, checkpoint.origin)
        assertEquals("OPENAI_API", checkpoint.providerScope?.provider)
        assertEquals(CONNECTION, checkpoint.providerScope?.connectionId)
        val history = (0 until 40).map { text("archive-$it", "ARCHIVE_MARKER_$it") } + generated + toolResult() + text("next")
        val saved = Json.encodeToString(history)
        val restored = Json.decodeFromString<List<Message>>(saved)
        val selected = selectModelHistoryMessageIds(
            restored.map { MessageContextHeader(it.id, MessageContextMetadata.from(it)) },
            restored.filter { MessageContextMetadata.from(it).hasCompaction }, "OPENAI_API",
        )
        assertTrue(selected.size < 10)
        val input = mapper.toCreateParams(MODEL, false, request(restored.filter { it.id in selected })).input().get().asResponse()
        assertEquals(listOf("compaction", "function_call", "function_call_output", "message"),
            Json.parseToJsonElement(jsonMapper().writeValueAsString(input)).jsonArray.map { it.jsonObject["type"]?.jsonPrimitive?.content ?: "message" })
        assertEquals(Json.parseToJsonElement(COMPACT), Json.parseToJsonElement(jsonMapper().writeValueAsString(input.first())))
        assertEquals("tool-1", input[1].asFunctionCall().callId())
        assertEquals("tool-1", input[2].asFunctionCallOutput().callId())
        assertFalse(jsonMapper().writeValueAsString(input).contains("ARCHIVE_MARKER"))
        assertEquals(saved, Json.encodeToString(history), "Context projection must not rewrite canonical history")
    }

    @Test
    fun `checkpoint payload remains replayable when branch rules remove raw provider metadata`() {
        val generated = persist(parse(response(COMPACT, ANSWER)))
        val history = listOf(text("old", "ARCHIVE_MARKER")) + generated
        val input = mapper.toCreateParams(MODEL, false, request(history).copy(options = request(history).options.copy(
            toolContext = mapOf("threadId" to "new-branch"),
        ))).input().get().asResponse()
        assertEquals(2, input.size)
        assertTrue(input.first().isCompaction())
        assertFalse(jsonMapper().writeValueAsString(input).contains("ARCHIVE_MARKER"))
    }

    @Test
    fun `later checkpoint replaces only model context while both source checkpoints remain stored`() {
        val first = persist(parse(response(COMPACT, ANSWER)), "first")
        val laterItem = COMPACT.replace("checkpoint-1", "checkpoint-2").replace("encrypted-state", "new-state")
        val second = persist(parse(response(laterItem, ANSWER)), "second")
        val history = listOf(text("old")) + first + text("middle") + second
        val input = mapper.toCreateParams(MODEL, false, request(history)).input().get().asResponse()
        assertEquals(2, input.size)
        assertEquals(Json.parseToJsonElement(laterItem), Json.parseToJsonElement(jsonMapper().writeValueAsString(input.first())))
        assertEquals(2, history.count { MessageContextMetadata.from(it).hasCompaction })
    }

    @Test
    fun `checkpoint-only output continues the agent and normal final output still completes it`() {
        assertEquals(AiStepOutcome.CONTINUE, parse(response(COMPACT)).outcome)
        assertEquals(AiStepOutcome.COMPLETE, parse(response(COMPACT, ANSWER)).outcome)
        assertEquals(AiStepOutcome.TOOL_CALLS, parse(response(COMPACT, CALL)).outcome)
        assertEquals(AiStepOutcome.INCOMPLETE, parse(response(COMPACT).replace("\"status\":\"completed\"", "\"status\":\"incomplete\"")).outcome)
    }

    @Test
    fun `invalid checkpoint and wrong replay scope fail instead of silently dropping context`() {
        assertFailsWith<IllegalStateException> { parse(response(COMPACT.replace("encrypted-state", ""))) }
        val generated = persist(parse(response(COMPACT)))
        val other = OpenAiResponsesMessageMapper("other-connection", "configuration", MODEL)
        assertFailsWith<IllegalStateException> { other.toCreateParams(MODEL, false, request(generated)) }
        val checkpoint = generated.single().content.single() as Compaction
        val broken = generated.single().copy(content = listOf(checkpoint.copy(payload = Compaction.Payload.OpaqueProviderState(JsonObject(emptyMap())))))
        assertFailsWith<IllegalStateException> { mapper.toCreateParams(MODEL, false, request(listOf(broken))) }
    }

    @Test
    fun `gateway preserves provider checkpoints without requesting inline compaction`() = runBlocking {
        SdkHttpTestServer(response(COMPACT, CALL), response(ANSWER)).use { server ->
            val provider = RoutingAiRuntimeProvider(listOf(OpenAiSdkRuntimeBackend(OpenAiSdkClientFactory(Sources, httpClients), admission = TestAiAdmission(), responsesContinuations = com.gromozeka.infrastructure.ai.openai.OpenAiResponsesContinuations())))
            val runtime = provider.getRuntime(resolved(connection("${server.origin}/api/llm")), null)
            val archive = (0 until 20).map { text("old-$it", "ARCHIVE_MARKER_$it") }
            val first = runtime.call(request(archive))
            assertEquals(AiStepOutcome.TOOL_CALLS, first.outcome)
            val result = runtime.call(request(archive + persist(first) + toolResult()))
            assertEquals(AiStepOutcome.COMPLETE, result.outcome)
            assertEquals(2, server.requests.size)
            server.requests.forEach { recorded ->
                assertEquals("/api/llm/responses", recorded.target)
                assertEquals("Bearer $TOKEN", recorded.headers["authorization"]?.single())
                val body = Json.parseToJsonElement(recorded.body).jsonObject
                assertEquals(JsonPrimitive(false), body["store"])
                assertNull(body["context_management"])
            }
            val nextInput = Json.parseToJsonElement(server.requests.last().body).jsonObject.getValue("input").jsonArray
            assertEquals(listOf("compaction", "function_call", "function_call_output"), nextInput.map { it.jsonObject.getValue("type").jsonPrimitive.content })
            assertEquals(Json.parseToJsonElement(COMPACT), nextInput.first())
            assertFalse(server.requests.last().body.contains("ARCHIVE_MARKER"))
        }
    }

    @Test
    fun `explicit counter and compactor use separate endpoints and replay the complete returned window`() = runBlocking {
        val retained = """{"type":"message","id":"retained","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Retained detail","annotations":[]}]}"""
        val compactedBody = compactedResponse(retained, COMPACT)
        SdkHttpTestServer(
            """{"object":"response.input_tokens","input_tokens":9000}""",
            compactedBody,
            """{"object":"response.input_tokens","input_tokens":321}""",
            response(ANSWER),
        ).use { server ->
            val provider = RoutingAiRuntimeProvider(listOf(OpenAiSdkRuntimeBackend(OpenAiSdkClientFactory(Sources, httpClients), admission = TestAiAdmission(), responsesContinuations = com.gromozeka.infrastructure.ai.openai.OpenAiResponsesContinuations())))
            val runtime = provider.getRuntime(resolved(connection("${server.origin}/api/llm")), null)
            val archive = listOf(text("old", "ARCHIVE_MARKER"))
            val local = runtime.inspectContext(request(archive), allowProviderCount = false)
            assertEquals(AiContextInspection.Precision.ESTIMATE, local.precision)
            assertTrue(local.nativeCompactionAvailable)
            assertTrue(server.requests.isEmpty(), "Disabling count must not touch its endpoint")
            val inspection = runtime.inspectContext(request(archive))
            assertEquals(AiContextInspection.Precision.PROVIDER_COUNT, inspection.precision)
            assertEquals(9000, inspection.inputTokens)
            assertTrue(inspection.nativeCompactionAvailable)
            val compact = runtime.compact(request(archive).copy(options = request(archive).options.copy(usagePurpose = "CONTEXT_COMPACTION")))
            assertEquals(AiStepOutcome.CONTINUE, compact.outcome)
            assertEquals(1, compact.messages.size)
            assertNull(compact.contextUsage)
            val stored = persist(compact)
            val checkpoint = stored.single().content.single() as Compaction
            val checkpointState = (checkpoint.payload as Compaction.Payload.OpaqueProviderState).state
            assertEquals(321, OpenAiProviderStateTokenEstimate.state(checkpointState))
            assertTrue(checkpoint.sourceMessageIds.isEmpty())
            assertEquals(archive.last().id, checkpoint.sourceBoundaryMessageId)
            val result = runtime.call(request(archive + stored + text("continue")))
            assertEquals(AiStepOutcome.COMPLETE, result.outcome)
            assertEquals(listOf(
                "/api/llm/responses/input_tokens",
                "/api/llm/responses/compact",
                "/api/llm/responses/input_tokens",
                "/api/llm/responses",
            ), server.requests.map { it.target })
            val compactInput = Json.parseToJsonElement(server.requests[1].body).jsonObject
            assertNull(compactInput["instructions"], "Compaction instructions invalidate preserved reasoning on newer models")
            val counted = Json.parseToJsonElement(server.requests[0].body).jsonObject
            val compactedWindowCount = Json.parseToJsonElement(server.requests[2].body).jsonObject
            val continued = Json.parseToJsonElement(server.requests[3].body).jsonObject
            assertEquals(JsonPrimitive("Continue the task."), counted["instructions"])
            assertEquals(JsonArray(listOf(Json.parseToJsonElement(retained), Json.parseToJsonElement(COMPACT))), compactedWindowCount["input"])
            assertEquals(counted["instructions"], continued["instructions"])
            assertNull(compactInput["max_output_tokens"])
            assertNull(compactInput["context_management"])
            val next = Json.parseToJsonElement(server.requests[3].body).jsonObject.getValue("input").jsonArray
            assertEquals(Json.parseToJsonElement(retained), next[0])
            assertEquals(Json.parseToJsonElement(COMPACT), next[1])
            assertFalse(server.requests[2].body.contains("ARCHIVE_MARKER"))
        }
    }

    @Test
    fun `native compact skips unavailable or disabled Responses token counting`() = runBlocking {
        val retainedText = "x".repeat(4_000)
        val retained = """{"type":"message","id":"retained","role":"assistant","status":"completed","content":[{"type":"output_text","text":"$retainedText","annotations":[]}]}"""
        val cases = listOf(
            false to AiModelConfiguration.TokenCounting.Mode.CURRENT,
            true to AiModelConfiguration.TokenCounting.Mode.LOCAL,
        )
        for ((countEnabled, countMode) in cases) {
            SdkHttpTestServer(compactedResponse(retained, COMPACT)).use { server ->
                val backend = OpenAiSdkRuntimeBackend(
                    OpenAiSdkClientFactory(Sources, httpClients),
                    admission = TestAiAdmission(),
                    responsesContinuations = OpenAiResponsesContinuations(),
                )
                val provider = RoutingAiRuntimeProvider(listOf(backend))
                val resolved = resolved(
                    connection("${server.origin}/api/llm", responsesInputTokenCountEnabled = countEnabled),
                    tokenCountingMode = countMode,
                )
                val runtime = provider.getRuntime(resolved, null)
                val original = request(listOf(text("old")))
                val compacted = runtime.compact(
                    original.copy(options = original.options.copy(usagePurpose = "CONTEXT_COMPACTION")),
                )
                val stored = persist(compacted)
                val checkpoint = stored.single().content.single() as Compaction
                val state = (checkpoint.payload as Compaction.Payload.OpaqueProviderState).state
                val measurement = state.getValue("input_token_measurement").jsonObject
                val continued = request(stored + text("continue"))
                val inspection = runtime.inspectContext(
                    continued,
                    allowProviderCount = countMode == AiModelConfiguration.TokenCounting.Mode.CURRENT,
                )

                assertEquals(listOf("/api/llm/responses/compact"), server.requests.map { it.target })
                assertTrue(measurement.getValue("tokens").jsonPrimitive.int > 1_000)
                assertEquals("local_estimate", measurement.getValue("precision").jsonPrimitive.content)
                assertEquals(AiContextInspection.Precision.ESTIMATE, inspection.precision)
                assertTrue(inspection.nativeCompactionAvailable)
            }
        }
    }

    @Test
    fun `gateway sends retained reasoning on the next inference and the next standalone compact`() = runBlocking {
        fun reasoning(id: String) = """{"type":"reasoning","id":"$id","summary":[],"encrypted_content":"encrypted-$id"}"""
        val first = reasoning("rs_first")
        val tail = reasoning("rs_tail")
        val firstWindow = compactedResponse(COMPACT)
        val countedWindow = """{"object":"response.input_tokens","input_tokens":100}"""
        SdkHttpTestServer(firstWindow, countedWindow, response(ANSWER), firstWindow, countedWindow).use { server ->
            val backend = OpenAiSdkRuntimeBackend(OpenAiSdkClientFactory(Sources, httpClients),
                admission = TestAiAdmission(), responsesContinuations = OpenAiResponsesContinuations())
            val runtime = RoutingAiRuntimeProvider(listOf(backend)).getRuntime(resolved(connection("${server.origin}/api/llm")), null)
            val prefix = listOf(text("old")) + persist(parse(response(first)), "first")
            val suffix = listOf(text("new")) + persist(parse(response(tail)), "tail")
            suspend fun compact(input: AiRuntimeRequest) =
                runtime.compact(input.copy(options = input.options.copy(usagePurpose = "CONTEXT_COMPACTION")))
            val generated = persist(compact(request(prefix))).single()
            val result = generated.content.single() as Compaction
            val transition = Compaction.HistoryTransition(Conversation.Thread.Id("thread"), Conversation.Thread.Id("next"))
            val checkpoint = generated.copy(content = listOf(result.copy(historyTransition = transition)))
                .recordRetainedOpenAiReplay(previous = null, suffix.map(CompactionMessageHeader::from))
            val next = request(listOf(checkpoint) + suffix, "next")
            runtime.call(next)
            compact(next)

            assertEquals(listOf(
                "/api/llm/responses/compact",
                "/api/llm/responses/input_tokens",
                "/api/llm/responses",
                "/api/llm/responses/compact",
                "/api/llm/responses/input_tokens",
            ), server.requests.map { it.target })
            val inputs = server.requests.filterNot { it.target.endsWith("/input_tokens") }
                .map { Json.parseToJsonElement(it.body).jsonObject.getValue("input").jsonArray }
            assertEquals(listOf(first, tail, tail).map { Json.parseToJsonElement(it) }, inputs.map { items ->
                items.single { it.jsonObject["type"] == JsonPrimitive("reasoning") }
            })
            assertTrue(inputs.drop(1).all { it.first() == Json.parseToJsonElement(COMPACT) })
        }
    }

    @Test
    fun `local estimate uses model policy and retained image dimension sidecar`() = runBlocking {
        val encoded = "a".repeat(100_000)
        val images = (0 until 4).joinToString(",") {
            """{"type":"input_image","image_url":"data:image/png;base64,$encoded","detail":"auto"}"""
        }
        val retained = """{"type":"message","id":"retained-images","role":"user","status":"completed","content":[{"type":"input_text","text":"Describe the screenshots"},$images]}"""
        SdkHttpTestServer(
            compactedResponse(retained, COMPACT),
            """{"object":"response.input_tokens","input_tokens":102400}""",
        ).use { server ->
            val backend = OpenAiSdkRuntimeBackend(OpenAiSdkClientFactory(Sources, httpClients),
                admission = TestAiAdmission(), responsesContinuations = OpenAiResponsesContinuations())
            val provider = RoutingAiRuntimeProvider(listOf(backend))
            val resolved = resolved(connection("${server.origin}/api/llm"))
            val runtime = provider.getRuntime(resolved, null)
            val imageItems = List(4) {
                ContentItem.ImageItem(
                    source = Message.ImageSource.Base64ImageSource(encoded, "image/png"),
                    imageDimensions = Message.ImageDimensions(1024, 1024),
                )
            }
            val source = text("old").copy(content = listOf(ContentItem.UserMessage("Describe the screenshots")) + imageItems)
            val original = request(listOf(source))
            val compacted = runtime.compact(original.copy(options = original.options.copy(usagePurpose = "CONTEXT_COMPACTION")))
            val stored = persist(compacted)
            val checkpoint = stored.single().content.single() as Compaction
            val state = (checkpoint.payload as Compaction.Payload.OpaqueProviderState).state
            val continued = request(stored + text("continue"))

            val inspection = runtime.inspectContext(continued, allowProviderCount = false)
            val detachedEstimate = provider.tokenEstimator(resolved).input(continued)

            assertTrue("image_dimensions_by_source" in state)
            assertEquals(AiContextInspection.Precision.ESTIMATE, inspection.precision)
            assertTrue(inspection.inputTokens in 102_000..103_000)
            assertEquals(inspection.inputTokens, detachedEstimate)
            val replay = jsonMapper().writeValueAsString(mapper.toCreateParams(MODEL, false, continued).input().get().asResponse())
            assertTrue(replay.contains("data:image/png;base64,$encoded"), "Token estimation must not rewrite retained replay")
            assertFalse(replay.contains("image_dimensions_by_source"), "Local image metadata must not be sent to OpenAI")
            assertFalse(replay.contains("input_token_measurement"), "Local token measurements must not be sent to OpenAI")
        }
    }

    private fun parse(body: String) = mapper.toRuntimeResponse(jsonMapper().readValue(body, Response::class.java), AiModelConfiguration.AssistantResponseFormat.TEXT)

    private fun request(messages: List<Message>, threadId: String = "thread") = AiRuntimeRequest(
        systemPrompts = listOf("Continue the task."), messages = messages,
        options = AiRuntimeOptions(maxOutputTokens = 128, toolContext = mapOf("threadId" to threadId)),
    )

    private fun persist(response: AiRuntimeResponse, prefix: String = "generated") = response.messages.mapIndexed { index, message ->
        text("$prefix-$index").copy(role = Message.Role.ASSISTANT, content = message.content,
            providerMetadata = JsonObject((response.providerMetadata + message.metadata + (AI_REPLAY_THREAD_METADATA_KEY to "thread")).mapValues { (_, value) ->
                value as? JsonElement ?: JsonPrimitive(value.toString())
            }))
    }

    private fun text(id: String, value: String = id) = Message(Message.Id(id), Conversation.Id("conversation"),
        role = Message.Role.USER, content = listOf(ContentItem.UserMessage(value)), createdAt = Instant.fromEpochMilliseconds(0))

    private fun toolResult() = text("result").copy(content = listOf(ContentItem.ToolResult(ContentItem.ToolCall.Id("tool-1"), "lookup", listOf(ContentItem.ToolResult.Data.Text("found")))))

    private fun connection(
        baseUrl: String,
        responsesInputTokenCountEnabled: Boolean = true,
    ) = AiConnection.OpenAiApi(
        AiConnection.Id(CONNECTION),
        "Gateway Responses",
        enabled = true,
        baseUrl = baseUrl,
        apiKey = SecretRef.Inline(TOKEN),
        responsesInputTokenCountEnabled = responsesInputTokenCountEnabled,
        httpSettings = AiHttpSettings(noProxy = listOf("*")),
    )

    private fun resolved(
        connection: AiConnection,
        tokenCountingMode: AiModelConfiguration.TokenCounting.Mode = AiModelConfiguration.TokenCounting.Mode.CURRENT,
    ) = ResolvedAiRuntime(connection,
        AiModelConfiguration(AiModelConfiguration.Id("configuration"), connection.id, MODEL, "Gateway model",
            defaultParameters = AiModelConfiguration.DefaultParameters(timeoutSeconds = 10),
            compaction = AiModelConfiguration.Compaction(
                tokenCounting = AiModelConfiguration.TokenCounting(tokenCountingMode),
            )),
        AiModelSpec(
            MODEL,
            connection.kind.provider,
            setOf(AiModelCapability.TEXT_GENERATION, AiModelCapability.IMAGE_INPUT),
            AiModelSpec.Limits(AiModelSpec.Limits.TextGeneration(200_000, 1000)),
            imageInputTokenization = AiModelSpec.ImageInputTokenization.Tiles(2_833, 5_667),
        ))

    private object Sources : SettingsProvider {
        override val userProfile: UserProfile get() = error("Not used")
        override val userDeviceSettings: UserDeviceSettings get() = error("Not used")
        override val mode: AppMode get() = error("Not used")
        override val homeDirectory: String get() = error("Not used")
        override fun resolveSecret(secretRef: SecretRef?): String = TOKEN
    }

    private companion object {
        const val CONNECTION = "gateway"
        const val MODEL = "account/exact-model"
        const val TOKEN = "synthetic-compaction-token"
        const val COMPACT = """{"type":"compaction","id":"checkpoint-1","encrypted_content":"encrypted-state","future_field":"preserved"}"""
        const val CALL = """{"type":"function_call","id":"call-item","call_id":"tool-1","name":"lookup","arguments":"{}","status":"completed"}"""
        const val ANSWER = """{"type":"message","id":"answer","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Done","annotations":[]}]}"""
        fun compactedResponse(vararg output: String) = """{"id":"compact-1","object":"response.compaction","created_at":1,"output":[${output.joinToString(",")}],"usage":{"input_tokens":9000,"output_tokens":100,"total_tokens":9100,"input_tokens_details":{"cached_tokens":0},"output_tokens_details":{"reasoning_tokens":0}}}"""
        fun response(vararg output: String) = """{"id":"response","object":"response","created_at":1,"model":"$MODEL","status":"completed","output":[${output.joinToString(",")}],"usage":{"input_tokens":8000,"input_tokens_details":{"cached_tokens":0},"output_tokens":40,"output_tokens_details":{"reasoning_tokens":0},"total_tokens":8040}}"""
    }
}

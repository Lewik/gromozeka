package com.gromozeka.remote.protocol

import com.gromozeka.domain.model.ai.AI_CONTEXT_QUERY_PURPOSE
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.tool.ToolAccessPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

import com.gromozeka.domain.model.ai.AiStepOutcome

import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiCallException
import com.gromozeka.domain.model.ai.AiCallFailure
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiContextUsage
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiUsage
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaRequest
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaSnapshot
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaWindow
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.AiEmbeddingResponse
import com.gromozeka.domain.service.AiEmbeddingVector
import com.gromozeka.domain.service.AiRequestResponseExecutionHandler
import com.gromozeka.domain.service.AiSpeechSynthesisRequest
import com.gromozeka.domain.service.AiSpeechSynthesisResponse
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SpeechTranscriptionTarget
import kotlinx.coroutines.runBlocking
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiRequestResponseGatewayCodecTest {
    @Test
    fun responsesOptionsAndContinuationScopeReachTheSelectedWorker() = runBlocking<Unit> {
        val fixture = TestHandler()
        val connection = (fixture.runtime.connection as AiConnection.OpenAiApi).copy(
            responsesStreamingEnabled = true,
            responsesStoredContinuationEnabled = true,
            responsesInputTokenCountEnabled = false,
            executionTarget = AiExecutionTarget.Worker("worker-test"),
        )
        val selected = fixture.runtime.copy(connection = connection)
        val scope = mapOf("userId" to "actor", "projectId" to "project", "conversationId" to "conversation",
            "threadId" to "branch", "agentDefinitionId" to "agent")
        val request = fixture.runtimeRequest.copy(options = fixture.runtimeRequest.options.copy(toolContext = scope, usagePurpose = "CONVERSATION"))
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse {
                assertEquals(connection, runtime.connection)
                assertEquals(scope, request.options.toolContext)
                return fixture.runtimeResponse
            }
        }
        AiRequestResponseGatewayCodec.execute(AiRequestResponseGatewayCodec.encodeCallRequest(selected, null, request), handler)
    }

    @Test
    fun admissionUsesReservedRuntimeOriginNotTheProviderSessionConversation() {
        val fixture = TestHandler()
        val origin = com.gromozeka.domain.service.AiAdmissionOrigin(Conversation.Id("conversation"),
            com.gromozeka.domain.service.ConversationRuntimeTask.Id("task"))
        val conversationKey = com.gromozeka.domain.service.AI_ADMISSION_CONVERSATION_CONTEXT_KEY
        val taskKey = com.gromozeka.domain.service.AI_ADMISSION_TASK_CONTEXT_KEY
        val context = mapOf("conversationId" to "reviewer-provider-session", conversationKey to "conversation", taskKey to "task")
        val request = fixture.runtimeRequest.copy(options = fixture.runtimeRequest.options.copy(toolContext = context))
        assertEquals(origin, com.gromozeka.domain.service.AiAdmissionOrigin.fromContext(context))
        for (payload in listOf(
            AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, request),
            AiRequestResponseGatewayCodec.encodeCompactionRequest(fixture.runtime, null, request),
            AiRequestResponseGatewayCodec.encodeContextInspectionRequest(fixture.runtime, null, request),
        )) assertEquals(origin, AiRequestResponseGatewayCodec.admissionOrigin(payload))
        for (invalid in listOf(mapOf(taskKey to "task"), mapOf(conversationKey to "conversation"),
            mapOf(conversationKey to "conversation", taskKey to 12), mapOf(conversationKey to "", taskKey to "task"))) {
            assertFailsWith<IllegalArgumentException> { com.gromozeka.domain.service.AiAdmissionOrigin.fromContext(invalid) }
            val encoded = AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null,
                request.copy(options = request.options.copy(toolContext = invalid)))
            assertFailsWith<IllegalArgumentException> { AiRequestResponseGatewayCodec.admissionOrigin(encoded) }
        }
        val auxiliary = request.copy(options = request.options.copy(toolContext = mapOf("conversationId" to "unbound")))
        kotlin.test.assertNull(AiRequestResponseGatewayCodec.admissionOrigin(
            AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, auxiliary)))
    }

    @Test
    fun imageAndDocumentContentSurvivesWorkerRequestAndResponseEncoding() = runBlocking {
        val fixture = TestHandler()
        val content = listOf(
            Conversation.Message.ContentItem.ImageItem(
                source = Conversation.Message.ImageSource.Base64ImageSource("aW1hZ2U=", "image/jpeg"),
                imageDimensions = Conversation.Message.ImageDimensions(pixelWidth = 1920, pixelHeight = 1080),
            ),
            Conversation.Message.ContentItem.ImageItem(
                Conversation.Message.ImageSource.UrlImageSource("https://example.test/image.jpg")),
            Conversation.Message.ContentItem.ImageItem(Conversation.Message.ImageSource.FileImageSource("image-file")),
            Conversation.Message.ContentItem.DocumentItem(
                Conversation.Message.DocumentSource.Base64DocumentSource("cGRm", "application/pdf", "document.pdf")),
            Conversation.Message.ContentItem.ArtifactItem(Artifact.Reference(
                id = Artifact.Id("image-artifact"),
                fileName = "artifact.png",
                mediaType = "image/png",
                sizeBytes = 123,
                purpose = Artifact.Purpose.USER_SCREENSHOT,
                kind = Artifact.Kind.IMAGE,
                imageDimensions = Conversation.Message.ImageDimensions(pixelWidth = 640, pixelHeight = 480),
            )),
            Conversation.Message.ContentItem.ToolResult(
                toolUseId = Conversation.Message.ContentItem.ToolCall.Id("image-tool-call"),
                toolName = "image_tool",
                result = listOf(Conversation.Message.ContentItem.ToolResult.Data.Base64Data(
                    data = "aW1hZ2U=",
                    mediaType = Conversation.Message.MediaType.IMAGE_PNG,
                    fileName = "tool-image.png",
                    imageDimensions = Conversation.Message.ImageDimensions(pixelWidth = 320, pixelHeight = 240),
                )),
            ),
        )
        val message = Conversation.Message(Conversation.Message.Id("image-message"), Conversation.Id("conversation"),
            role = Conversation.Message.Role.USER, content = content, createdAt = Instant.fromEpochMilliseconds(0))
        val request = fixture.runtimeRequest.copy(messages = listOf(message))
        val expected = fixture.runtimeResponse.copy(messages = listOf(
            com.gromozeka.domain.model.ai.AiAssistantMessage(content)))
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse {
                assertEquals(listOf(message), request.messages)
                return expected
            }
        }
        val response = AiRequestResponseGatewayCodec.execute(
            AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, request), handler)
        assertEquals(expected, AiRequestResponseGatewayCodec.decodeCallResponse(response))
    }

    @Test
    fun runtimeMessageSurvivesWorkerRequestEncoding() = runBlocking {
        val fixture = TestHandler()
        val observation = Conversation.Message(
            id = Conversation.Message.Id("runtime-observation"),
            conversationId = Conversation.Id("conversation"),
            role = Conversation.Message.Role.RUNTIME,
            author = Conversation.Message.Author.Runtime(),
            content = listOf(Conversation.Message.ContentItem.RuntimeJson(
                kotlinx.serialization.json.JsonObject(mapOf(
                    "kind" to kotlinx.serialization.json.JsonPrimitive("runtime_state"),
                )),
            )),
            createdAt = Instant.fromEpochMilliseconds(0),
        )
        val request = fixture.runtimeRequest.copy(messages = listOf(observation))
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(
                runtime: ResolvedAiRuntime,
                workspaceRootPath: String?,
                request: AiRuntimeRequest,
            ): AiRuntimeResponse {
                assertEquals(listOf(observation), request.messages)
                return fixture.runtimeResponse
            }
        }

        val encoded = AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, request)
        val wire = encoded.decodeToString()
        kotlin.test.assertTrue(wire.contains("\"role\":\"RUNTIME\""))
        kotlin.test.assertTrue(wire.contains("runtime_state"))
        val response = AiRequestResponseGatewayCodec.execute(encoded, handler)

        assertEquals(fixture.runtimeResponse, AiRequestResponseGatewayCodec.decodeCallResponse(response))
    }

    @Test
    fun `model discovery is connection scoped and rejects wrong executor or disabled connection`() = runBlocking<Unit> {
        val fixture = TestHandler()
        val worker = com.gromozeka.domain.service.ConversationRuntimeWorkerId("models-worker")
        val connection = (fixture.runtime.connection as AiConnection.OpenAiApi).copy(enabled = true,
            baseUrl = "https://gateway.example/api/llm", apiKey = com.gromozeka.domain.model.SecretRef.File("/executor/token"),
            executionTarget = AiExecutionTarget.Worker(worker.value))
        val deadline = Instant.parse("2026-11-07T10:00:00Z")
        val expected = com.gromozeka.domain.model.ai.AiConnectionModels(
            listOf(com.gromozeka.domain.model.ai.AiModelCandidate("account/model", displayName = "Account model")),
            deadline,
        )
        var calls = 0
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun listModels(selected: AiConnection, actualDeadline: Instant): com.gromozeka.domain.model.ai.AiConnectionModels {
                assertEquals(connection, selected); assertEquals(deadline, actualDeadline); calls++; return expected
            }
        }
        val encoded = AiRequestResponseGatewayCodec.encodeModelsRequest(connection, deadline)
        kotlin.test.assertFalse(encoded.decodeToString().contains("modelSpec"))
        kotlin.test.assertFalse(encoded.decodeToString().contains("modelConfiguration"))
        assertFailsWith<IllegalArgumentException> { AiRequestResponseGatewayCodec.execute(encoded, handler) }
        assertFailsWith<IllegalArgumentException> { AiRequestResponseGatewayCodec.execute(encoded, handler, com.gromozeka.domain.service.ConversationRuntimeWorkerId("other")) }
        val disabled = encoded.decodeToString().replace("\"enabled\":true", "\"enabled\":false").encodeToByteArray()
        assertFailsWith<IllegalArgumentException> { AiRequestResponseGatewayCodec.execute(disabled, handler, worker) }
        assertEquals(0, calls)
        val result = AiRequestResponseGatewayCodec.execute(encoded, handler, worker)
        assertEquals(expected, AiRequestResponseGatewayCodec.decodeModelsResponse(result))
        assertEquals(1, calls)
    }

    @Test
    fun `model discovery typed failure survives wire encoding without inference`() = runBlocking<Unit> {
        val fixture = TestHandler()
        val connection = (fixture.runtime.connection as AiConnection.OpenAiApi).copy(enabled = true,
            baseUrl = "https://gateway.example/api/llm", executionTarget = AiExecutionTarget.Worker("worker"))
        val failure = com.gromozeka.domain.model.ai.AiCallFailure(com.gromozeka.domain.model.ai.AiCallFailure.Kind.ACCESS_DENIED,
            com.gromozeka.domain.model.ai.AiCallFailure.Outcome.REJECTED, 1, 403)
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun listModels(connection: AiConnection, deadline: Instant): com.gromozeka.domain.model.ai.AiConnectionModels =
                throw com.gromozeka.domain.model.ai.AiCallException(failure)
        }
        val result = AiRequestResponseGatewayCodec.execute(AiRequestResponseGatewayCodec.encodeModelsRequest(connection, Instant.parse("2026-11-07T10:00:00Z")),
            handler, com.gromozeka.domain.service.ConversationRuntimeWorkerId("worker"))
        assertEquals(failure, assertFailsWith<com.gromozeka.domain.model.ai.AiCallException> { AiRequestResponseGatewayCodec.decodeModelsResponse(result) }.failure)
    }

    @Test
    fun `Worker embedding token limit survives the wire without private exceptions`() = runBlocking {
        val fixture = TestHandler()
        val failure = AiCallFailure(AiCallFailure.Kind.INPUT_TOKEN_LIMIT, AiCallFailure.Outcome.REJECTED, 1, 400)
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun embed(runtime: ResolvedAiRuntime, request: AiEmbeddingRequest): AiEmbeddingResponse =
                throw AiCallException(failure).apply {
                    addSuppressed(IllegalStateException("synthetic-private-embedding-error"))
                }
        }
        val request = AiRequestResponseGatewayCodec.encodeEmbeddingRequest(fixture.runtime, fixture.embeddingRequest)
        val response = AiRequestResponseGatewayCodec.execute(request, handler)
        assertFalse(response.decodeToString().contains("synthetic-private-embedding-error"))
        val error = assertFailsWith<AiCallException> { AiRequestResponseGatewayCodec.decodeEmbeddingResponse(response) }
        assertEquals(failure, error.failure)
        assertNull(error.cause)
        assertTrue(error.suppressed.isEmpty())
    }

    @Test
    fun `typed failures and a single deadline survive call and context query wire round trips without private exceptions`() = runBlocking {
        val fixture = TestHandler()
        val deadline = Instant.parse("2026-11-07T02:00:00Z")
        for (query in listOf(false, true)) for (kind in com.gromozeka.domain.model.ai.AiCallFailure.Kind.entries) {
            val failure = com.gromozeka.domain.model.ai.AiCallFailure(kind,
                com.gromozeka.domain.model.ai.AiCallFailure.Outcome.UNKNOWN, 2, 429, 1000)
            val request = fixture.runtimeRequest.copy(options = fixture.runtimeRequest.options.copy(
                executionDeadline = deadline, usagePurpose = if (query) AI_CONTEXT_QUERY_PURPOSE else null,
                toolChoice = AiToolChoice.None, toolAccess = ToolAccessPolicy.AllowOnly()))
            val handler = object : AiRequestResponseExecutionHandler by fixture {
                override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse {
                    assertEquals(deadline, request.options.executionDeadline)
                    throw com.gromozeka.domain.model.ai.AiCallException(failure).apply {
                        addSuppressed(IllegalStateException("synthetic-private-token-and-route"))
                    }
                }
            }
            val bytes = AiRequestResponseGatewayCodec.execute(AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, request), handler)
            kotlin.test.assertFalse(bytes.decodeToString().contains("synthetic-private-token-and-route"))
            val error = assertFailsWith<com.gromozeka.domain.model.ai.AiCallException> { AiRequestResponseGatewayCodec.decodeCallResponse(bytes) }
            assertEquals(failure, error.failure)
            kotlin.test.assertNull(error.cause)
            kotlin.test.assertTrue(error.suppressed.isEmpty())
        }
    }

    @Test
    fun `cancellation is not encoded as a successful Worker result`(): Unit = runBlocking {
        val fixture = TestHandler()
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse =
                throw kotlinx.coroutines.CancellationException("cancelled")
        }
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            AiRequestResponseGatewayCodec.execute(AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, fixture.runtimeRequest), handler)
        }
    }

    @Test
    fun `Worker request preserves executor HTTP settings and selected secret source without resolving files or env`() = runBlocking {
        val fixture = TestHandler()
        val settings = com.gromozeka.domain.model.ai.AiHttpSettings(
            authentication = com.gromozeka.domain.model.ai.AiHttpSettings.Authentication.BEARER,
            caBundlePath = "C:\\worker\\ca.pem", proxyUrl = "http://proxy.example:8080", noProxy = listOf(".internal"),
            extraHeaders = mapOf("User-Agent" to "Worker-fixture", "x-tfy-strict-openai" to "false"), maxAttempts = 4)
        for (source in listOf(com.gromozeka.domain.model.SecretRef.Inline("synthetic-worker-token"),
            com.gromozeka.domain.model.SecretRef.EnvironmentVariable("WORKER_TOKEN"),
            com.gromozeka.domain.model.SecretRef.File("C:\\worker\\token.txt"))) {
            val connection = (fixture.runtime.connection as AiConnection.OpenAiApi).copy(
                baseUrl = "https://gateway.example/api/llm", apiKey = source, httpSettings = settings,
                executionTarget = AiExecutionTarget.Worker("exact-worker"))
            val expected = fixture.runtime.copy(connection = connection)
            var called = false
            val handler = object : AiRequestResponseExecutionHandler by fixture {
                override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse {
                    assertEquals(expected, runtime)
                    assertEquals(null, workspaceRootPath)
                    called = true
                    return fixture.runtimeResponse
                }
            }
            AiRequestResponseGatewayCodec.execute(AiRequestResponseGatewayCodec.encodeCallRequest(expected, null, fixture.runtimeRequest), handler)
            kotlin.test.assertTrue(called)
        }
    }

    @Test
    fun `Worker call codec retains explicit model behavior and image tokenization`() = runBlocking {
        val fixture = TestHandler()
        val spec = AiModelSpec("test-model", AiProvider.OPENAI,
            setOf(AiModelCapability.TEXT_GENERATION, AiModelCapability.IMAGE_INPUT),
            AiModelSpec.Limits(AiModelSpec.Limits.TextGeneration(32_000)),
            behavior = com.gromozeka.domain.model.ai.AiModelBehavior(
                chatCompletionsTokenLimit = com.gromozeka.domain.model.ai.AiModelBehavior.ChatCompletionsTokenLimit.MAX_TOKENS,
                chatCompletionsReasoning = com.gromozeka.domain.model.ai.AiModelBehavior.ChatCompletionsReasoning.ANTHROPIC_THINKING,
                defaultReasoningMode = com.gromozeka.domain.model.ai.AiReasoningMode.ADAPTIVE,
                minimumToolReasoningEffort = com.gromozeka.domain.model.ai.AiReasoningEffort.LOW,
                maximumDisabledReasoningEffort = com.gromozeka.domain.model.ai.AiReasoningEffort.HIGH,
                supportsForcedToolChoice = false,
                anthropicThinkingPrefixDrop = true,
                chatSchemaEmptyToolCallsAsStop = true,
            ),
            imageInputTokenization = AiModelSpec.ImageInputTokenization.Tiles(2_833, 5_667),
        )
        val expected = fixture.runtime.copy(modelSpec = spec)
        var called = false
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse {
                assertEquals(expected, runtime)
                assertEquals(fixture.runtimeRequest, request)
                called = true
                return fixture.runtimeResponse
            }
        }
        val response = AiRequestResponseGatewayCodec.execute(
            AiRequestResponseGatewayCodec.encodeCallRequest(expected, null, fixture.runtimeRequest), handler)
        kotlin.test.assertTrue(called)
        assertEquals(fixture.runtimeResponse, AiRequestResponseGatewayCodec.decodeCallResponse(response))
    }

    @Test
    fun `codec preserves resolved configuration for every finite AI operation`() = runBlocking {
        val handler = TestHandler()

        val callPayload = AiRequestResponseGatewayCodec.execute(
            AiRequestResponseGatewayCodec.encodeCallRequest(
                handler.runtime,
                null,
                handler.runtimeRequest,
            ),
            handler,
        )
        assertEquals(handler.runtimeResponse, AiRequestResponseGatewayCodec.decodeCallResponse(callPayload))

        val embeddingPayload = AiRequestResponseGatewayCodec.execute(
            AiRequestResponseGatewayCodec.encodeEmbeddingRequest(
                handler.runtime,
                handler.embeddingRequest,
            ),
            handler,
        )
        assertEquals(
            handler.embeddingResponse,
            AiRequestResponseGatewayCodec.decodeEmbeddingResponse(embeddingPayload),
        )

        val transcriptionPayload = AiRequestResponseGatewayCodec.execute(
            AiRequestResponseGatewayCodec.encodeTranscriptionRequest(
                SpeechTranscriptionTarget.ConfiguredModel(handler.runtime),
                handler.transcriptionRequest,
            ),
            handler,
        )
        assertEquals(
            handler.transcript,
            AiRequestResponseGatewayCodec.decodeTranscriptionResponse(transcriptionPayload),
        )

        val synthesisPayload = AiRequestResponseGatewayCodec.execute(
            AiRequestResponseGatewayCodec.encodeSynthesisRequest(
                handler.runtime,
                handler.synthesisRequest,
            ),
            handler,
        )
        val synthesis = AiRequestResponseGatewayCodec.decodeSynthesisResponse(synthesisPayload)
        assertContentEquals(handler.synthesisResponse.audioData, synthesis.audioData)
        assertEquals(handler.synthesisResponse.mediaType, synthesis.mediaType)
        assertEquals(handler.synthesisResponse.fileExtension, synthesis.fileExtension)

        val quotaPayload = AiRequestResponseGatewayCodec.execute(
            AiRequestResponseGatewayCodec.encodeSubscriptionQuotaRequest(handler.quotaRequest),
            handler,
        )
        assertEquals(
            handler.quotaSnapshot,
            AiRequestResponseGatewayCodec.decodeSubscriptionQuotaResponse(quotaPayload),
        )
    }

    @Test
    fun `codec preserves Worker-targeted Copilot runtime`() = runBlocking {
        val connection = AiConnection.GitHubCopilot(
            id = AiConnection.Id("copilot-worker"),
            displayName = "Copilot Worker",
            executablePath = "/opt/copilot/bin/copilot",
            copilotHomePath = "/var/lib/copilot",
            executionTarget = AiExecutionTarget.Worker("worker-1"),
        )
        val runtime = ResolvedAiRuntime(
            connection = connection,
            modelConfiguration = AiModelConfiguration(
                id = AiModelConfiguration.Id("copilot-terra"),
                connectionId = connection.id,
                providerModelId = "gpt-5.6-terra",
                displayName = "Copilot Terra",
            ),
            modelSpec = AiModelSpec(
                id = "gpt-5.6-terra",
                provider = AiProvider.OPENAI,
                capabilities = setOf(
                    AiModelCapability.TEXT_GENERATION,
                    AiModelCapability.TOOL_CALLING,
                ),
                limits = AiModelSpec.Limits(
                    textGeneration = AiModelSpec.Limits.TextGeneration(128_000),
                ),
            ),
        )
        var receivedRuntime: ResolvedAiRuntime? = null
        val handler = object : AiRequestResponseExecutionHandler by TestHandler() {
            override suspend fun call(
                runtime: ResolvedAiRuntime,
                workspaceRootPath: String?,
                request: AiRuntimeRequest,
            ): AiRuntimeResponse {
                receivedRuntime = runtime
                return AiRuntimeResponse(messages = emptyList(), finishReason = "copilot-worker")
            }
        }

        val payload = AiRequestResponseGatewayCodec.execute(
            AiRequestResponseGatewayCodec.encodeCallRequest(
                runtime,
                null,
                AiRuntimeRequest(systemPrompts = listOf("system"), messages = emptyList()),
            ),
            handler,
        )

        assertEquals(runtime, receivedRuntime)
        assertEquals(
            "copilot-worker",
            AiRequestResponseGatewayCodec.decodeCallResponse(payload).finishReason,
        )
    }

    @Test fun `query operation is rejected by a legacy decoder even after Worker reconnect`() {
        val handler = TestHandler()
        val ordinary = AiRequestResponseGatewayCodec.encodeCallRequest(handler.runtime, null, handler.runtimeRequest)
        val isolated = AiRequestResponseGatewayCodec.encodeCallRequest(handler.runtime, null, contextQuery(handler))
        assertEquals("call", Json.parseToJsonElement(ordinary.decodeToString()).jsonObject.getValue("operationKind").jsonPrimitive.content)
        assertEquals("isolated_context_query_v1", Json.parseToJsonElement(isolated.decodeToString()).jsonObject.getValue("operationKind").jsonPrimitive.content)
        for (ignoreUnknown in listOf(false, true)) {
            val legacy = Json { ignoreUnknownKeys = ignoreUnknown }
            assertIs<LegacyAiCallOperation.Call>(legacy.decodeFromString(LegacyAiCallOperation.serializer(), ordinary.decodeToString()))
            assertFailsWith<SerializationException> {
                legacy.decodeFromString(LegacyAiCallOperation.serializer(), isolated.decodeToString())
            }
        }
    }

    @Test fun `supported query wire calls once and preserves isolated request options`() = runBlocking<Unit> {
        val fixture = TestHandler()
        val query = contextQuery(fixture)
        var calls = 0
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse {
                calls++
                assertEquals(fixture.runtime, runtime)
                assertEquals(null, workspaceRootPath)
                assertEquals(query, request)
                return fixture.runtimeResponse
            }
        }
        val result = AiRequestResponseGatewayCodec.execute(AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, query), handler)
        assertEquals(fixture.runtimeResponse, AiRequestResponseGatewayCodec.decodeCallResponse(result))
        assertEquals(1, calls)
    }

    @Test fun `unsafe query options or downgrade to ordinary operation fail before handler`() = runBlocking<Unit> {
        val fixture = TestHandler()
        val query = contextQuery(fixture)
        assertFailsWith<IllegalArgumentException> {
            AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, query.copy(options = query.options.copy(toolChoice = AiToolChoice.Auto)))
        }
        var calls = 0
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse {
                calls++
                return fixture.runtimeResponse
            }
        }
        val encoded = Json.parseToJsonElement(AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, query).decodeToString()).jsonObject
        val downgraded = JsonObject(encoded + ("operationKind" to JsonPrimitive("call"))).toString().encodeToByteArray()
        assertFailsWith<IllegalArgumentException> { AiRequestResponseGatewayCodec.execute(downgraded, handler) }
        assertEquals(0, calls)
    }

    @Test fun `explicit input call is versioned and rejects unsafe options and downgrade`() = runBlocking<Unit> {
        val fixture = TestHandler()
        val request = contextQuery(fixture).copy(options = contextQuery(fixture).options.copy(
            usagePurpose = com.gromozeka.domain.model.ai.AI_ISOLATED_CALL_PURPOSE))
        var calls = 0
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, actual: AiRuntimeRequest): AiRuntimeResponse {
                assertEquals(request, actual)
                assertEquals(null, workspaceRootPath)
                calls++
                return fixture.runtimeResponse
            }
        }
        val encoded = AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, request)
        val value = Json.parseToJsonElement(encoded.decodeToString()).jsonObject
        assertEquals("isolated_ai_call_v1", value.getValue("operationKind").jsonPrimitive.content)
        assertEquals(fixture.runtimeResponse, AiRequestResponseGatewayCodec.decodeCallResponse(AiRequestResponseGatewayCodec.execute(encoded, handler)))
        val downgraded = JsonObject(value + ("operationKind" to JsonPrimitive("call"))).toString().encodeToByteArray()
        assertFailsWith<IllegalArgumentException> { AiRequestResponseGatewayCodec.execute(downgraded, handler) }
        assertFailsWith<SerializationException> { Json { ignoreUnknownKeys = true }.decodeFromString(LegacyAiCallOperation.serializer(), encoded.decodeToString()) }
        assertFailsWith<IllegalArgumentException> { AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, "/workspace", request) }
        for (unsafe in listOf(request.options.copy(toolChoice = AiToolChoice.Auto),
            request.options.copy(toolAccess = ToolAccessPolicy.DenyListed()),
            request.options.copy(toolContext = request.options.toolContext + ("threadId" to "parent")))) {
            assertFailsWith<IllegalArgumentException> { AiRequestResponseGatewayCodec.encodeCallRequest(fixture.runtime, null, request.copy(options = unsafe)) }
        }
        assertEquals(1, calls)
    }

    private fun contextQuery(fixture: TestHandler) = fixture.runtimeRequest.copy(tools = emptyList(), options = fixture.runtimeRequest.options.copy(
        usagePurpose = AI_CONTEXT_QUERY_PURPOSE, toolChoice = AiToolChoice.None, toolAccess = ToolAccessPolicy.AllowOnly(),
        toolContext = mapOf("conversationId" to "context-query:synthetic"),
    ))

    @Test
    fun contextInspectionAndCompactionAreDistinctFromOrdinaryInference() = kotlinx.coroutines.runBlocking {
        val fixture = TestHandler()
        val inspection = com.gromozeka.domain.model.ai.AiContextInspection(1234,
            com.gromozeka.domain.model.ai.AiContextInspection.Precision.PROVIDER_COUNT, true)
        var inspected = false
        var compacted = false
        val handler = object : AiRequestResponseExecutionHandler by fixture {
            override suspend fun call(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse =
                error("Context operations must not start ordinary inference")
            override suspend fun inspectContext(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest, allowProviderCount: Boolean):
                com.gromozeka.domain.model.ai.AiContextInspection {
                assertEquals(fixture.runtime, runtime)
                assertEquals(fixture.runtimeRequest.messages, request.messages)
                assertEquals(fixture.runtimeRequest.systemPrompts, request.systemPrompts)
                assertEquals(false, allowProviderCount)
                inspected = true
                return inspection
            }
            override suspend fun compact(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): AiRuntimeResponse {
                assertEquals(fixture.runtime, runtime)
                assertEquals("CONTEXT_COMPACTION", request.options.usagePurpose)
                compacted = true
                return fixture.runtimeResponse
            }
        }
        val countBytes = AiRequestResponseGatewayCodec.encodeContextInspectionRequest(fixture.runtime, null, fixture.runtimeRequest, allowProviderCount = false)
        kotlin.test.assertTrue(countBytes.decodeToString().contains("inspect_context_v2"))
        assertEquals(inspection, AiRequestResponseGatewayCodec.decodeContextInspectionResponse(
            AiRequestResponseGatewayCodec.execute(countBytes, handler)))
        val request = fixture.runtimeRequest.copy(options = fixture.runtimeRequest.options.copy(usagePurpose = "CONTEXT_COMPACTION"))
        val compactBytes = AiRequestResponseGatewayCodec.encodeCompactionRequest(fixture.runtime, null, request)
        kotlin.test.assertTrue(compactBytes.decodeToString().contains("compact_v1"))
        assertEquals(fixture.runtimeResponse, AiRequestResponseGatewayCodec.decodeCallResponse(
            AiRequestResponseGatewayCodec.execute(compactBytes, handler)))
        kotlin.test.assertTrue(inspected && compacted)
    }

    private class TestHandler : AiRequestResponseExecutionHandler {
        override suspend fun inspectContext(runtime: com.gromozeka.domain.service.ResolvedAiRuntime, workspaceRootPath: String?,
            request: com.gromozeka.domain.model.ai.AiRuntimeRequest, allowProviderCount: Boolean): com.gromozeka.domain.model.ai.AiContextInspection = error("Unused inspectContext")
        override suspend fun compact(runtime: com.gromozeka.domain.service.ResolvedAiRuntime, workspaceRootPath: String?,
            request: com.gromozeka.domain.model.ai.AiRuntimeRequest): com.gromozeka.domain.model.ai.AiRuntimeResponse = error("Unused compact")

        override suspend fun listModels(connection: com.gromozeka.domain.model.ai.AiConnection, deadline: kotlin.time.Instant):
            com.gromozeka.domain.model.ai.AiConnectionModels = error("Unused model listing")

        private val selection = AiRuntimeSelection(AiModelConfiguration.Id("model-config"))
        val modelSpec = AiModelSpec(
            id = "test-model",
            provider = AiProvider.OPENAI,
            capabilities = setOf(AiModelCapability.EMBEDDINGS),
            limits = AiModelSpec.Limits(
                embeddings = AiModelSpec.Limits.Embeddings(dimensions = 2),
            ),
        )
        val runtime = ResolvedAiRuntime(
            connection = AiConnection.OpenAiApi(
                id = AiConnection.Id("connection"),
                displayName = "Connection",
                enabled = true,
            ),
            modelConfiguration = AiModelConfiguration(
                id = selection.modelConfigurationId,
                connectionId = AiConnection.Id("connection"),
                providerModelId = "test-model",
                displayName = "Test model",
            ),
            modelSpec = modelSpec,
        )
        val runtimeRequest = AiRuntimeRequest(
            systemPrompts = listOf("system"),
            messages = emptyList(),
            options = AiRuntimeOptions(usagePurpose = "TEST_PURPOSE",
                toolAccess = com.gromozeka.domain.tool.ToolAccessPolicy.AllowOnly()),
        )
        val runtimeResponse = AiRuntimeResponse(
            messages = listOf(com.gromozeka.domain.model.ai.AiAssistantMessage(
                content = emptyList(),
                metadata = mapOf(com.gromozeka.domain.model.ai.AI_PROVIDER_MANAGED_TOOL_METADATA_KEY to true),
            )),
            outcome = AiStepOutcome.CONTINUE,
            finishReason = "test",
            usage = AiUsage(promptTokens = 10, completionTokens = 3),
            contextUsage = AiContextUsage(inputTokens = 10),
        )
        val embeddingRequest = AiEmbeddingRequest(
            selection = selection,
            inputs = listOf("one", "two"),
            useCache = false,
        )
        val embeddingResponse = AiEmbeddingResponse(
            modelId = "embedding-model",
            dimensions = 2,
            vectors = listOf(
                AiEmbeddingVector(0, listOf(0.1f, 0.2f)),
                AiEmbeddingVector(1, listOf(0.3f, 0.4f)),
            ),
        )
        val transcriptionRequest = AiSpeechTranscriptionRequest(
            audioData = byteArrayOf(1, 2, 3),
            format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
            language = "en",
            prompt = "Names",
        )
        val transcript = "transcribed"
        val synthesisRequest = AiSpeechSynthesisRequest(
            selection = selection,
            text = "Hello",
            voiceTone = "neutral",
            voice = "marin",
            speed = 1.0f,
        )
        val synthesisResponse = AiSpeechSynthesisResponse(
            audioData = byteArrayOf(4, 5, 6),
            mediaType = "audio/wav",
            fileExtension = "wav",
        )
        val quotaRequest = AiSubscriptionQuotaRequest(
            connection = AiConnection.OpenAiSubscription(
                id = AiConnection.Id("subscription"),
                displayName = "Subscription",
                enabled = true,
            ),
            modelId = "gpt-5.6",
            userId = "user-1",
        )
        val quotaSnapshot = AiSubscriptionQuotaSnapshot(
            connectionId = quotaRequest.connection.id,
            observedAt = Instant.parse("2026-08-10T00:00:00Z"),
            windows = listOf(
                AiSubscriptionQuotaWindow(
                    id = "primary",
                    displayName = "Primary",
                    usedPercent = 42.0,
                    startedAt = Instant.parse("2026-08-10T00:00:00Z"),
                    resetsAt = Instant.parse("2026-08-10T05:00:00Z"),
                )
            ),
        )

        override suspend fun call(
            runtime: ResolvedAiRuntime,
            workspaceRootPath: String?,
            request: AiRuntimeRequest,
        ): AiRuntimeResponse {
            require(runtime == this.runtime)
            require(workspaceRootPath == null)
            require(request == runtimeRequest)
            return runtimeResponse
        }

        override suspend fun embed(
            runtime: ResolvedAiRuntime,
            request: AiEmbeddingRequest,
        ): AiEmbeddingResponse {
            require(runtime == this.runtime)
            require(request == embeddingRequest)
            return embeddingResponse
        }

        override suspend fun transcribe(
            target: SpeechTranscriptionTarget,
            request: AiSpeechTranscriptionRequest,
        ): String {
            require(target == SpeechTranscriptionTarget.ConfiguredModel(runtime))
            require(request.format == transcriptionRequest.format)
            require(request.language == transcriptionRequest.language)
            require(request.prompt == transcriptionRequest.prompt)
            require(request.audioData.contentEquals(transcriptionRequest.audioData))
            return transcript
        }

        override suspend fun synthesize(
            runtime: ResolvedAiRuntime,
            request: AiSpeechSynthesisRequest,
        ): AiSpeechSynthesisResponse {
            require(runtime == this.runtime)
            require(request == synthesisRequest)
            return synthesisResponse
        }

        override suspend fun readSubscriptionQuota(
            request: AiSubscriptionQuotaRequest,
        ): AiSubscriptionQuotaSnapshot {
            require(request == quotaRequest)
            return quotaSnapshot
        }
    }
}

// The pre-query protocol has no fallback subtype. Model the existing call shape with opaque
// JSON bodies so this regression tests discriminator compatibility, not an unrelated DTO field.
@Serializable
@JsonClassDiscriminator("operationKind")
private sealed interface LegacyAiCallOperation {
    @Serializable
    @SerialName("call")
    data class Call(val runtime: JsonObject, val workspaceRootPath: String?, val request: JsonObject) : LegacyAiCallOperation
}

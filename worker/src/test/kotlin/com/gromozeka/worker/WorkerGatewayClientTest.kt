package com.gromozeka.worker

import com.gromozeka.domain.tool.AI_TOOL_INVOCATION_CONTEXT_FIELD
import com.gromozeka.domain.tool.AiToolInvocationSurface
import com.gromozeka.domain.tool.TOOL_CONTEXT_INVOCATION_SURFACE

import com.gromozeka.application.service.AI_TOOL_EXECUTION_WORKER_ID_FIELD
import com.gromozeka.application.service.AutoApproveToolApprovalService
import com.gromozeka.application.service.ParallelToolExecutor
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.service.SpeechTranscriptionTarget
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaRequest
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaSnapshot
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.AiEmbeddingResponse
import com.gromozeka.domain.service.AiRequestResponseExecutionHandler
import com.gromozeka.domain.service.AiSpeechSynthesisRequest
import com.gromozeka.domain.service.AiSpeechSynthesisResponse
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.AiToolProvider
import com.gromozeka.domain.service.ConversationRuntimeTaskTarget
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity
import com.gromozeka.domain.service.ConversationRuntimeWorkerSessionId
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.WorkerControlHandler
import com.gromozeka.domain.service.WorkerAudioCaptureHandler
import com.gromozeka.domain.service.WorkerAudioCaptureRequest
import com.gromozeka.domain.service.WorkerAudioCaptureResult
import com.gromozeka.domain.service.WorkerWorkspaceFileHandler
import com.gromozeka.domain.service.WorkerWorkspaceFileReadRequest
import com.gromozeka.domain.service.WorkspaceFile
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.AiToolExecutionScope
import com.gromozeka.domain.tool.AiToolMetadata
import com.gromozeka.domain.tool.ToolExecutionContext
import com.gromozeka.remote.protocol.WorkerGatewayMessage
import com.gromozeka.remote.protocol.WorkerGatewayOperation
import com.gromozeka.remote.protocol.WorkerToolExecutionRequest
import com.gromozeka.remote.protocol.WorkerToolExecutionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class WorkerGatewayClientTest {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    @Test
    fun `gateway URL uses outbound secure WebSocket`() {
        assertEquals(
            "wss://gromozeka.example/worker/ws",
            workerGatewayWebSocketUrl("https://gromozeka.example"),
        )
        assertEquals(
            "ws://127.0.0.1:8765/worker/ws",
            workerGatewayWebSocketUrl("http://127.0.0.1:8765"),
        )
    }

    @Test
    fun `gateway URL refuses plaintext remote endpoint`() {
        assertFailsWith<IllegalArgumentException> {
            workerGatewayWebSocketUrl("http://gromozeka.example")
        }
    }

    @Test
    fun `gateway executes tool only on exact worker and strips routing metadata`() = runBlocking<Unit> {
        var receivedInput: String? = null
        var receivedContext: ToolExecutionContext? = null
        val tool = object : AiToolCallback {
            override val definition = AiToolDefinition(
                name = "test_worker_tool",
                description = "Test worker tool",
                inputSchema = """{"type":"object"}""",
            )
            override val metadata = AiToolMetadata(
                returnDirect = true,
                executionScope = AiToolExecutionScope.WORKER,
            )

            override fun call(toolInput: String, context: ToolExecutionContext?): String {
                receivedInput = toolInput
                receivedContext = context
                return "worker-result"
            }
        }
        val handler = operationHandler(tool)
        val identity = workerIdentity("worker-1")
        val response = handler.execute(
            identity = identity,
            request = toolRequest(
                requestId = "request-1",
                targetWorkerId = identity.workerId,
            ).copy(delivery = com.gromozeka.domain.service.WorkerRequestDelivery(
                kotlin.time.Instant.parse("2099-01-01T00:00:30Z"), 30_000,
            )),
        )

        assertEquals(WorkerGatewayMessage.Response.Status.SUCCEEDED, response.status)
        val payload = json.decodeFromString<WorkerToolExecutionResponse>(
            assertNotNull(response.payload).decodeToString()
        )
        assertEquals("worker-result", payload.results.single().result.single().textContent())
        assertEquals(true, payload.returnDirect)
        assertFalse(receivedInput.orEmpty().contains(AI_TOOL_INVOCATION_CONTEXT_FIELD))
        assertEquals("context-value", receivedContext?.getString("context-key"))
        assertEquals("request-1", receivedContext?.workerRequest?.requestId)
        assertEquals(kotlin.time.Instant.parse("2099-01-01T00:00:30Z"), receivedContext?.workerRequest?.startDeadline)
        assertEquals("tool-call-1", receivedContext?.getString("toolCallId"))
        assertFalse(receivedContext!!.asMap().values.contains(receivedContext!!.workerRequest))
    }

    @Test
    fun `gateway refuses tool request targeting another worker`() = runBlocking<Unit> {
        val handler = operationHandler(
            object : AiToolCallback {
                override val definition = AiToolDefinition(
                    name = "test_worker_tool",
                    description = "Test worker tool",
                    inputSchema = """{"type":"object"}""",
                )
                override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.WORKER)

                override fun call(toolInput: String, context: ToolExecutionContext?): String =
                    error("Tool must not execute")
            }
        )
        val response = handler.execute(
            identity = workerIdentity("worker-1"),
            request = toolRequest(
                requestId = "request-2",
                targetWorkerId = ConversationRuntimeWorkerId("worker-2"),
            ),
        )

        assertEquals(WorkerGatewayMessage.Response.Status.FAILED, response.status)
        assertEquals("IllegalArgumentException", response.errorCode)
        assertEquals(null, response.payload)
    }

    @Test
    fun `gateway does not convert request cancellation into a tool failure`() = runBlocking<Unit> {
        val handler = operationHandler(
            object : AiToolCallback {
                override val definition = AiToolDefinition(
                    name = "cancelled_worker_tool",
                    description = "Cancelled worker tool",
                    inputSchema = """{"type":"object"}""",
                )
                override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.WORKER)

                override fun call(toolInput: String, context: ToolExecutionContext?): String =
                    throw CancellationException("gateway disconnected")
            }
        )
        val identity = workerIdentity("worker-1")

        assertFailsWith<CancellationException> {
            handler.execute(
                identity = identity,
                request = toolRequest(
                    requestId = "request-cancelled",
                    targetWorkerId = identity.workerId,
                    toolName = "cancelled_worker_tool",
                ),
            )
        }
    }

    @Test
    fun `gateway wire preserves binary structured content and explicit failure together`() = runBlocking<Unit> {
        val structured = buildJsonObject { put("code", "synthetic_error") }
        val tool = object : AiToolCallback {
            override val definition = AiToolDefinition("test_worker_tool", "Typed", """{"type":"object"}""")
            override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.WORKER)
            override fun call(toolInput: String, context: ToolExecutionContext?): String = error("Typed path required")
            override suspend fun callResult(toolInput: String, context: ToolExecutionContext?) = com.gromozeka.domain.tool.AiToolCallResult(
                listOf(com.gromozeka.domain.tool.AiToolResult.Text("details"),
                    com.gromozeka.domain.tool.AiToolResult.Binary(byteArrayOf(1, 2, 3), "file.bin", "application/octet-stream")),
                structuredContent = structured, isError = true)
        }
        val identity = workerIdentity("worker-1")
        val response = operationHandler(tool).execute(identity, toolRequest("typed-request", identity.workerId))
        assertEquals(WorkerGatewayMessage.Response.Status.SUCCEEDED, response.status)
        val result = json.decodeFromString<WorkerToolExecutionResponse>(assertNotNull(response.payload).decodeToString())
        assertEquals(structured, result.structuredContentByCallId["tool-call-1"])
        assertEquals(true, result.results.single().isError)
        val binary = result.results.single().result.last() as Conversation.Message.ContentItem.ToolResult.Data.Base64Data
        assertEquals("AQID", binary.data); assertEquals("file.bin", binary.fileName)
        assertEquals("application/octet-stream", binary.mediaType.value)
    }

    @Test
    fun `queued MCP call cannot execute a changed native contract under the same logical name`() = runBlocking<Unit> {
        var calls = 0
        val tool = object : AiToolCallback {
            override val definition = AiToolDefinition("test_worker_tool", "Changed descriptor", """{"type":"object"}""")
            override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.WORKER)
            override fun call(toolInput: String, context: ToolExecutionContext?): String { calls++; return "wrong revision" }
        }
        val identity = workerIdentity("worker-1")
        val request = toolRequest("stale-contract", identity.workerId)
        val input = json.decodeFromString<WorkerToolExecutionRequest>(request.payload.decodeToString())
        val bound = input.copy(toolContext = input.toolContext +
            (com.gromozeka.application.service.EXPECTED_TOOL_FINGERPRINTS_CONTEXT_KEY to
                buildJsonObject { put("tool-call-1", "0".repeat(64)) }.toString()))
        val response = operationHandler(tool).execute(identity, request.copy(payload = json.encodeToString(bound).encodeToByteArray()))
        assertEquals(WorkerGatewayMessage.Response.Status.FAILED, response.status)
        assertEquals("Tool contract changed before execution", response.errorMessage)
        assertEquals(0, calls)
    }

    private fun operationHandler(tool: AiToolCallback): WorkerGatewayOperationHandler =
        WorkerGatewayOperationHandler(
            workerControlHandler = WorkerControlHandler { error("Unused worker control request") },
            aiRequestResponseHandler = UnusedAiRequestResponseHandler,
            workerAudioCaptureHandler = object : WorkerAudioCaptureHandler {
                override suspend fun handle(request: WorkerAudioCaptureRequest): WorkerAudioCaptureResult =
                    error("Unused Worker audio capture request")
            },
            workerWorkspaceFileHandler = object : WorkerWorkspaceFileHandler {
                override suspend fun read(request: WorkerWorkspaceFileReadRequest): WorkspaceFile =
                    error("Unused workspace text file request")
            },
            visualRuntime = org.mockito.Mockito.mock(VisualWorkerRuntime::class.java),
            parallelToolExecutor = ParallelToolExecutor(
                aiToolProvider = object : AiToolProvider {
                    override fun getTools(): List<AiToolCallback> = listOf(tool)
                },
                toolApprovalService = AutoApproveToolApprovalService(),
            ),
        )

    private fun toolRequest(
        requestId: String,
        targetWorkerId: ConversationRuntimeWorkerId,
        toolName: String = "test_worker_tool",
    ): WorkerGatewayMessage.Request {
        val target = ConversationRuntimeTaskTarget.Worker(targetWorkerId)
        val payload = WorkerToolExecutionRequest(
            executionTarget = target,
            toolCalls = listOf(
                Conversation.Message.ContentItem.ToolCall(
                    id = Conversation.Message.ContentItem.ToolCall.Id("tool-call-1"),
                    call = Conversation.Message.ContentItem.ToolCall.Data(
                        name = toolName,
                        input = buildJsonObject {
                            put("path", "README.md")
                            putJsonObject(AI_TOOL_INVOCATION_CONTEXT_FIELD) {
                                put(AI_TOOL_EXECUTION_WORKER_ID_FIELD, targetWorkerId.value)
                            }
                        },
                    ),
                )
            ),
            toolContext = mapOf(
                "context-key" to "context-value",
                TOOL_CONTEXT_INVOCATION_SURFACE to AiToolInvocationSurface.SYSTEM.contextValue,
            ),
        )
        return WorkerGatewayMessage.Request(
            id = requestId,
            operation = WorkerGatewayOperation.TOOL_EXECUTION,
            payload = json.encodeToString(payload).encodeToByteArray(),
            delivery = com.gromozeka.domain.service.WorkerRequestDelivery(kotlin.time.Instant.parse("2099-01-01T00:00:30Z"), 30_000),
        )
    }

    private fun workerIdentity(workerId: String): ConversationRuntimeWorkerIdentity =
        ConversationRuntimeWorkerIdentity(
            workerId = ConversationRuntimeWorkerId(workerId),
            sessionId = ConversationRuntimeWorkerSessionId("session-$workerId"),
        )

    private fun Conversation.Message.ContentItem.ToolResult.Data.textContent(): String =
        (this as Conversation.Message.ContentItem.ToolResult.Data.Text).content
}

private object UnusedAiRequestResponseHandler : AiRequestResponseExecutionHandler {
        override suspend fun inspectContext(runtime: com.gromozeka.domain.service.ResolvedAiRuntime, workspaceRootPath: String?,
            request: com.gromozeka.domain.model.ai.AiRuntimeRequest, allowProviderCount: Boolean): com.gromozeka.domain.model.ai.AiContextInspection = error("Unused inspectContext")
        override suspend fun compact(runtime: com.gromozeka.domain.service.ResolvedAiRuntime, workspaceRootPath: String?,
            request: com.gromozeka.domain.model.ai.AiRuntimeRequest): com.gromozeka.domain.model.ai.AiRuntimeResponse = error("Unused compact")

        override suspend fun listModels(connection: com.gromozeka.domain.model.ai.AiConnection, deadline: kotlin.time.Instant):
            com.gromozeka.domain.model.ai.AiConnectionModels = error("Unused model listing")

    override suspend fun call(
        runtime: ResolvedAiRuntime,
        workspaceRootPath: String?,
        request: AiRuntimeRequest,
    ): AiRuntimeResponse = error("Unused AI call")

    override suspend fun embed(
        runtime: ResolvedAiRuntime,
        request: AiEmbeddingRequest,
    ): AiEmbeddingResponse =
        error("Unused embedding call")

    override suspend fun transcribe(
        target: SpeechTranscriptionTarget,
        request: AiSpeechTranscriptionRequest,
    ): String =
        error("Unused speech transcription")

    override suspend fun synthesize(
        runtime: ResolvedAiRuntime,
        request: AiSpeechSynthesisRequest,
    ): AiSpeechSynthesisResponse =
        error("Unused speech synthesis")

    override suspend fun readSubscriptionQuota(
        request: AiSubscriptionQuotaRequest,
    ): AiSubscriptionQuotaSnapshot = error("Unused subscription quota")
}

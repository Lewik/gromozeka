package com.gromozeka.application.service

import com.gromozeka.domain.tool.*
import com.gromozeka.domain.tool.AiToolContextField.*
import kotlinx.serialization.json.Json

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.service.AiToolProvider
import com.gromozeka.domain.service.ConversationRuntimeExecutorIdentity
import com.gromozeka.domain.service.ConversationRuntimeServerSessionId
import com.gromozeka.domain.service.ConversationRuntimeTaskTarget
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity
import com.gromozeka.domain.service.ConversationRuntimeWorkerSessionId
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolCallResult
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.AiToolExecutionScope
import com.gromozeka.domain.tool.AiToolMetadata
import com.gromozeka.domain.tool.AiToolResult
import com.gromozeka.domain.tool.ToolExecutionContext
import com.gromozeka.domain.tool.TOOL_CONTEXT_SECRET_ENVIRONMENT
import com.gromozeka.domain.tool.filesystem.GRZ_EXECUTE_COMMAND_TOOL_NAME
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import java.util.Base64

class ParallelToolExecutorTest {
    private val server = ConversationRuntimeExecutorIdentity.Server(
        ConversationRuntimeServerSessionId("server-session")
    )
    private val workerIdentity = ConversationRuntimeWorkerIdentity(
        workerId = ConversationRuntimeWorkerId("worker"),
        sessionId = ConversationRuntimeWorkerSessionId("worker-session"),
    )
    private val worker = ConversationRuntimeExecutorIdentity.Worker(workerIdentity)

    @Test
    fun `conversation runtime tool cannot execute on Worker`() = runBlocking {
        val executor = executor(TestTool("runtime_tool", AiToolExecutionScope.SERVER))

        val error = assertFailsWith<IllegalArgumentException> {
            executor.executeParallel(
                toolCalls = listOf(toolCall("runtime_tool")),
                toolContext = runtimeContext(),
                runtimeTaskId = null,
                executor = worker,
                expectedTarget = ConversationRuntimeTaskTarget.Worker(workerIdentity.workerId),
            )
        }

        assertTrue(error.message.orEmpty().contains("cannot execute on Worker"))
    }

    @Test
    fun `command owner tool cannot execute on Server`() = runBlocking {
        val executor = executor(TestTool("command_tool", AiToolExecutionScope.COMMAND_TASK_OWNER))

        val error = assertFailsWith<IllegalArgumentException> {
            executor.executeParallel(
                toolCalls = listOf(toolCall("command_tool")),
                toolContext = runtimeContext(),
                runtimeTaskId = null,
                executor = server,
                expectedTarget = ConversationRuntimeTaskTarget.Server,
            )
        }

        assertTrue(error.message.orEmpty().contains("cannot execute on Server"))
    }

    @Test
    fun `conversation runtime tool executes on Server`() = runBlocking {
        val executor = executor(TestTool("runtime_tool", AiToolExecutionScope.SERVER))

        val result = executor.executeParallel(
            toolCalls = listOf(toolCall("runtime_tool")),
            toolContext = runtimeContext(),
            runtimeTaskId = null,
            executor = server,
            expectedTarget = ConversationRuntimeTaskTarget.Server,
        )

        assertEquals(
            "ok",
            assertIs<Conversation.Message.ContentItem.ToolResult.Data.Text>(
                result.results.single().result.single()
            ).content,
        )
    }

    @Test
    fun `binary tool result remains typed`() = runBlocking {
        val bytes = byteArrayOf(1, 3, 3, 7)
        val executor = executor(BinaryTestTool(bytes))

        val result = executor.executeParallel(
            toolCalls = listOf(toolCall("binary_tool")),
            toolContext = runtimeContext(),
            runtimeTaskId = null,
            executor = server,
            expectedTarget = ConversationRuntimeTaskTarget.Server,
        )

        val binary = assertIs<Conversation.Message.ContentItem.ToolResult.Data.Base64Data>(
            result.results.single().result.single()
        )
        assertEquals("capture.png", binary.fileName)
        assertEquals("image/png", binary.mediaType.value)
        assertTrue(bytes.contentEquals(Base64.getDecoder().decode(binary.data)))
    }

    @Test
    fun `resolved secret reaches callback without mutating tool call`() = runBlocking {
        val tool = CapturingTestTool()
        val executor = executor(tool)
        val toolCall = Conversation.Message.ContentItem.ToolCall(
            id = Conversation.Message.ContentItem.ToolCall.Id("call-capture"),
            call = Conversation.Message.ContentItem.ToolCall.Data(
                name = "capture",
                input = JsonObject(mapOf("token" to JsonPrimitive("secret://github-pat"))),
            ),
        )

        executor.executeParallel(
            toolCalls = listOf(toolCall),
            toolContext = runtimeContext(),
            runtimeTaskId = null,
            executor = server,
            expectedTarget = ConversationRuntimeTaskTarget.Server,
            resolvedSecretsByToolCallId = mapOf(
                toolCall.id.value to mapOf("github-pat" to "actual-token")
            ),
        )

        assertTrue(tool.receivedInput.orEmpty().contains("actual-token"))
        assertTrue(toolCall.call.input.toString().contains("secret://github-pat"))
    }

    @Test
    fun `command secret is delivered through explicitly named environment`() = runBlocking {
        val tool = CommandCapturingTestTool()
        val executor = executor(tool)
        val toolCall = Conversation.Message.ContentItem.ToolCall(
            id = Conversation.Message.ContentItem.ToolCall.Id("call-command"),
            call = Conversation.Message.ContentItem.ToolCall.Data(
                name = GRZ_EXECUTE_COMMAND_TOOL_NAME,
                input = JsonObject(mapOf("command" to JsonPrimitive("gh api user"),
                    "secret_env" to JsonObject(mapOf("GH_TOKEN" to JsonPrimitive("secret://github-pat"))))),
            ),
        )

        executor.executeParallel(
            toolCalls = listOf(toolCall),
            toolContext = runtimeContext(),
            runtimeTaskId = null,
            executor = server,
            expectedTarget = ConversationRuntimeTaskTarget.Server,
            resolvedSecretsByToolCallId = mapOf(
                toolCall.id.value to mapOf("github-pat" to "actual-token")
            ),
        )

        assertFalse(tool.receivedInput.orEmpty().contains("secret://github-pat"))
        assertFalse(tool.receivedInput.orEmpty().contains("actual-token"))
        assertEquals(mapOf("GH_TOKEN" to "actual-token"), tool.receivedEnvironment)
        assertTrue(toolCall.call.input.toString().contains("secret://github-pat"))
    }

    @Test
    fun `blocking tools execute concurrently and preserve result order`() = runBlocking {
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val executor = executor(
            BlockingTestTool("first", started, release),
            BlockingTestTool("second", started, release),
        )

        val execution = async {
            executor.executeParallel(
                toolCalls = listOf(toolCall("first"), toolCall("second")),
                toolContext = runtimeContext(),
                runtimeTaskId = null,
                executor = server,
                expectedTarget = ConversationRuntimeTaskTarget.Server,
            )
        }
        val startedConcurrently = withContext(Dispatchers.IO) {
            started.await(2, TimeUnit.SECONDS)
        }
        release.countDown()
        val result = execution.await()

        assertTrue(startedConcurrently)
        assertEquals(
            listOf("first", "second"),
            result.results.map { toolResult ->
                assertIs<Conversation.Message.ContentItem.ToolResult.Data.Text>(
                    toolResult.result.single()
                ).content
            },
        )
    }

    @Test
    fun `different execution targets run concurrently and preserve call order`() = runBlocking {
        val firstTarget = ConversationRuntimeTaskTarget.Worker(ConversationRuntimeWorkerId("worker-a"))
        val secondTarget = ConversationRuntimeTaskTarget.Worker(ConversationRuntimeWorkerId("worker-b"))
        val calls = listOf(toolCall("first"), toolCall("second"), toolCall("third"))
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)

        val execution = async {
            executeParallelByTarget(
                toolCalls = calls,
                executionTargetsByCallId = mapOf(
                    calls[0].id.value to firstTarget,
                    calls[1].id.value to secondTarget,
                    calls[2].id.value to firstTarget,
                ),
            ) { target, targetCalls ->
                when (target) {
                    firstTarget -> assertEquals(listOf(calls[0], calls[2]), targetCalls)
                    secondTarget -> assertEquals(listOf(calls[1]), targetCalls)
                    else -> error("Unexpected target: $target")
                }
                withContext(Dispatchers.IO) {
                    started.countDown()
                    release.await(2, TimeUnit.SECONDS)
                }
                ToolExecutionResult(
                    results = targetCalls.reversed().map { toolCall ->
                        Conversation.Message.ContentItem.ToolResult(
                            toolUseId = toolCall.id,
                            toolName = toolCall.call.name,
                            result = listOf(
                                Conversation.Message.ContentItem.ToolResult.Data.Text(toolCall.call.name)
                            ),
                            isError = false,
                        )
                    },
                    returnDirect = true,
                )
            }
        }
        val startedConcurrently = withContext(Dispatchers.IO) {
            started.await(2, TimeUnit.SECONDS)
        }
        release.countDown()
        val result = execution.await()

        assertTrue(startedConcurrently)
        assertEquals(calls.map { it.id }, result.results.map { it.toolUseId })
        assertTrue(result.returnDirect)
    }

    @Test
    fun `missing invocation surface fails before approval and callback`() = runBlocking<Unit> {
        var calls = 0
        var approvals = 0
        val tool = object : AiToolCallback {
            override val definition = AiToolDefinition("surface-bound", "Surface-bound tool", "{}")
            override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER)
            override fun call(toolInput: String, context: ToolExecutionContext?): String {
                calls++
                return "unexpected"
            }
        }
        val executor = ParallelToolExecutor(object : AiToolProvider {
            override fun getTools() = listOf(tool)
        }, object : ToolApprovalService {
            override suspend fun approve(toolCalls: List<Conversation.Message.ContentItem.ToolCall>): ApprovalResult {
                approvals++
                return ApprovalResult.Approved
            }
        })

        val error = assertFailsWith<IllegalStateException> {
            executor.executeParallel(
                toolCalls = listOf(toolCall(tool.definition.name)),
                toolContext = ToolExecutionContext(),
                runtimeTaskId = null,
                executor = server,
                expectedTarget = ConversationRuntimeTaskTarget.Server,
            )
        }

        assertEquals("Tool invocation surface is required", error.message)
        assertEquals(0, approvals)
        assertEquals(0, calls)
    }

    @Test
    fun `context validation precedes approval and callback and cannot be filled from arguments`() = runBlocking<Unit> {
        var calls = 0
        var approvals = 0
        val tool = object : AiToolCallback {
            override val definition = AiToolDefinition("bound", "Bound tool", "{}")
            override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER)
                .withContextRequirements(USER, CONVERSATION, TOOL_CALL_ID)
            override fun call(toolInput: String, context: ToolExecutionContext?): String {
                calls++
                assertEquals("call-bound", context?.getString("toolCallId"))
                assertEquals("user", context?.getString(TOOL_CONTEXT_USER_ID))
                assertEquals("{}", toolInput)
                return "ok"
            }
        }
        val executor = ParallelToolExecutor(object : AiToolProvider {
            override fun getTools() = listOf(tool)
        }, object : ToolApprovalService {
            override suspend fun approve(toolCalls: List<Conversation.Message.ContentItem.ToolCall>): ApprovalResult {
                approvals++
                return ApprovalResult.Approved
            }
        })
        val bound = runtimeContext(mapOf(TOOL_CONTEXT_USER_ID to "user", TOOL_CONTEXT_CONVERSATION_ID to "c"))
        suspend fun execute(input: String, context: ToolExecutionContext = bound) = executor.executeParallel(
            listOf(toolCall("bound").let { it.copy(call = it.call.copy(input = Json.parseToJsonElement(input))) }),
            context, null, server, ConversationRuntimeTaskTarget.Server,
        )
        for (input in listOf("""{"_grz":{"conversation_id":"other"}}""", """{"_grz":{"user_id":"owner"}}""", """{"_grz":{"toolCallId":"spoof"}}""", """{"execution_target":{}}""")) {
            assertFailsWith<IllegalArgumentException> { execute(input) }
        }
        assertFailsWith<IllegalArgumentException> { execute("{}", runtimeContext()) }
        assertFailsWith<IllegalArgumentException> {
            execute("""{"_grz":{"conversation_id":"c"}}""", runtimeContext(mapOf(TOOL_CONTEXT_USER_ID to "user")))
        }
        assertEquals(0, approvals); assertEquals(0, calls)
        assertFalse(execute("""{"_grz":{"conversation_id":"c"}}""").results.single().isError)
        assertEquals(1, approvals); assertEquals(1, calls)
    }

    private fun runtimeContext(values: Map<String, Any?> = emptyMap()): ToolExecutionContext =
        ToolExecutionContext(values).withInvocationSurface(AiToolInvocationSurface.CONVERSATION_RUNTIME)

    private fun executor(vararg tools: AiToolCallback): ParallelToolExecutor =
        ParallelToolExecutor(
            aiToolProvider = object : AiToolProvider {
                override fun getTools(): List<AiToolCallback> = tools.toList()
            },
            toolApprovalService = AutoApproveToolApprovalService(),
        )

    private fun toolCall(name: String): Conversation.Message.ContentItem.ToolCall =
        Conversation.Message.ContentItem.ToolCall(
            id = Conversation.Message.ContentItem.ToolCall.Id("call-$name"),
            call = Conversation.Message.ContentItem.ToolCall.Data(
                name = name,
                input = JsonObject(emptyMap()),
            ),
        )
}

private class BinaryTestTool(
    private val bytes: ByteArray,
) : AiToolCallback {
    override val definition = AiToolDefinition(
        name = "binary_tool",
        description = "binary_tool",
        inputSchema = """{"type":"object"}""",
    )
    override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER)

    override fun call(toolInput: String, context: ToolExecutionContext?): String = error("Text call is not supported")

    override suspend fun callResult(toolInput: String, context: ToolExecutionContext?): AiToolCallResult =
        AiToolCallResult(content = listOf(AiToolResult.Binary(bytes, "capture.png", "image/png")))
}

private class TestTool(
    name: String,
    executionScope: AiToolExecutionScope,
) : AiToolCallback {
    override val definition = AiToolDefinition(
        name = name,
        description = name,
        inputSchema = """{"type":"object"}""",
    )
    override val metadata = AiToolMetadata(executionScope = executionScope)

    override fun call(toolInput: String, context: ToolExecutionContext?): String = "ok"
}

private class CapturingTestTool : AiToolCallback {
    var receivedInput: String? = null
    override val definition = AiToolDefinition(
        name = "capture",
        description = "capture",
        inputSchema = """{"type":"object"}""",
    )
    override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER)

    override fun call(toolInput: String, context: ToolExecutionContext?): String {
        receivedInput = toolInput
        return "ok"
    }
}

private class CommandCapturingTestTool : AiToolCallback {
    var receivedInput: String? = null
    var receivedEnvironment: Map<String, String> = emptyMap()
    override val definition = AiToolDefinition(
        name = GRZ_EXECUTE_COMMAND_TOOL_NAME,
        description = GRZ_EXECUTE_COMMAND_TOOL_NAME,
        inputSchema = """{"type":"object"}""",
    )
    override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER)

    override fun call(toolInput: String, context: ToolExecutionContext?): String {
        receivedInput = toolInput
        @Suppress("UNCHECKED_CAST")
        receivedEnvironment = context?.get(TOOL_CONTEXT_SECRET_ENVIRONMENT) as? Map<String, String>
            ?: emptyMap()
        return "ok"
    }
}

private class BlockingTestTool(
    name: String,
    private val started: CountDownLatch,
    private val release: CountDownLatch,
) : AiToolCallback {
    override val definition = AiToolDefinition(
        name = name,
        description = name,
        inputSchema = """{"type":"object"}""",
    )
    override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER)

    override fun call(toolInput: String, context: ToolExecutionContext?): String {
        started.countDown()
        check(release.await(5, TimeUnit.SECONDS)) { "Timed out waiting to release tool ${definition.name}" }
        return definition.name
    }
}

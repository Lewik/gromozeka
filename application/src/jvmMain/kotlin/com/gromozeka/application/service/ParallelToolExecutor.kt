package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation.Message.ContentItem
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.service.AiToolProvider
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeTaskTarget
import com.gromozeka.domain.service.ConversationRuntimeToolExecution
import com.gromozeka.domain.service.ConversationRuntimeExecutorIdentity
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolInvocationSurface
import com.gromozeka.domain.tool.requiredInvocationSurface
import com.gromozeka.domain.tool.parseInvocationInput
import com.gromozeka.domain.tool.requireInvocationContext
import com.gromozeka.domain.tool.AiToolExecutionScope
import com.gromozeka.domain.tool.AiToolResult
import com.gromozeka.domain.tool.contractFingerprint
import com.gromozeka.domain.tool.ToolCancellationSignal
import com.gromozeka.domain.tool.TOOL_CONTEXT_TOOL_NAME
import com.gromozeka.domain.tool.TOOL_CONTEXT_SECRET_ENVIRONMENT
import klog.KLoggers
import kotlinx.coroutines.*
import com.gromozeka.domain.tool.ToolExecutionContext
import kotlin.time.Clock
import org.springframework.stereotype.Service
import kotlin.coroutines.coroutineContext
import java.util.Base64

/** Trusted Server binding, never an argument selector. Pins native callback revisions across queued delivery. */
const val EXPECTED_TOOL_FINGERPRINTS_CONTEXT_KEY = "expectedToolFingerprints"

/**
 * Result of parallel tool execution.
 */
data class ToolExecutionResult(
    val results: List<ContentItem.ToolResult>,
    val returnDirect: Boolean,
    val structuredContentByCallId: Map<String, kotlinx.serialization.json.JsonObject> = emptyMap(),
)

/**
 * Executes tool calls in parallel using coroutines.
 *
 * Each tool is executed independently, allowing Claude's parallel tool calls
 * to actually run concurrently. Errors in one tool don't affect others.
 */
@Service
class ParallelToolExecutor(
    private val aiToolProvider: AiToolProvider,
    private val toolApprovalService: ToolApprovalService,
) {
    private val log = KLoggers.logger(this)
    private val secretArgumentSubstitutor = SecretArgumentSubstitutor()

    /**
     * Execute multiple tool calls in parallel.
     *
     * @param toolCalls tool calls requested by the model
     * @param toolContext exact project, workspace, worker, and cancellation context
     * @return ToolExecutionResult with results and returnDirect flag
     */
    suspend fun executeParallel(
        toolCalls: List<ContentItem.ToolCall>,
        toolContext: ToolExecutionContext,
        runtimeTaskId: ConversationRuntimeTask.Id?,
        executor: ConversationRuntimeExecutorIdentity,
        expectedTarget: ConversationRuntimeTaskTarget,
        resolvedSecretsByToolCallId: Map<String, Map<String, String>> = emptyMap(),
        preapprovedFingerprints: Map<String, String> = emptyMap(),
        onToolExecutionChanged: suspend (ConversationRuntimeToolExecution) -> Unit = {},
    ): ToolExecutionResult {
        if (toolCalls.isEmpty()) return ToolExecutionResult(emptyList(), false)
        val invocationSurface = toolContext.requiredInvocationSurface()

        require(expectedTarget.matches(executor)) {
            "Runtime task target $expectedTarget does not match executor $executor"
        }
        require(preapprovedFingerprints.keys.all { id -> toolCalls.any { it.id.value == id } }) { "Approval proof refers to another invocation" }
        val callbackMap = buildCallbackMap()
        val expectedFingerprints = toolContext.getString(EXPECTED_TOOL_FINGERPRINTS_CONTEXT_KEY)?.let {
            kotlinx.serialization.json.Json.decodeFromString<Map<String, String>>(it)
        }
        toolCalls.forEach { toolCall ->
            val callback = callbackMap[toolCall.call.name]
                ?: error("Runtime executor does not provide requested tool: ${toolCall.call.name}")
            preapprovedFingerprints[toolCall.id.value]?.let { approved ->
                require(approved == com.gromozeka.domain.tool.AiToolDescriptor(callback.definition, callback.metadata).contractFingerprint()) {
                    "Approved async tool contract changed before execution"
                }
            }
            if (expectedFingerprints != null) {
                require(expectedFingerprints[toolCall.id.value] ==
                    com.gromozeka.domain.tool.AiToolDescriptor(callback.definition, callback.metadata).contractFingerprint()) {
                    "Tool contract changed before execution"
                }
            }
            val invocation = callback.metadata.parseInvocationInput(
                toolCall.call.input,
                toolContext,
                invocationSurface,
            )
            require(!invocation.async) { "Async calls must be admitted through their durable conversation tool boundary" }
            invocation.requireResolvedSelectors(toolContext)
            // Runtime-supplied call identity is never accepted from _grz.
            callback.metadata.requireInvocationContext(toolContext.withValue("toolCallId", toolCall.id.value))
            when (callback.metadata.executionScope) {
                AiToolExecutionScope.SERVER -> {
                    require(expectedTarget == ConversationRuntimeTaskTarget.Server) {
                        "Conversation runtime tool ${toolCall.call.name} cannot execute on Worker"
                    }
                }
                AiToolExecutionScope.WORKER -> {
                    val requestedTarget = checkNotNull(invocation.executionTarget)
                    val workerTarget = expectedTarget as? ConversationRuntimeTaskTarget.Worker
                        ?: error("Worker tool ${toolCall.call.name} cannot execute on Server")
                    require(requestedTarget.workerId == workerTarget.workerId) {
                        "Tool ${toolCall.call.name} targets worker ${requestedTarget.workerId?.value}, " +
                            "but runtime task targets ${workerTarget.workerId.value}"
                    }
                }
                AiToolExecutionScope.WORKSPACE -> {
                    val requestedTarget = checkNotNull(invocation.executionTarget)
                    val workerTarget = expectedTarget as? ConversationRuntimeTaskTarget.Worker
                        ?: error("Workspace tool ${toolCall.call.name} cannot execute on Server")
                    require(requestedTarget.workspaceMountId == workerTarget.workspaceMountId) {
                        "Tool ${toolCall.call.name} targets workspace mount " +
                            "${requestedTarget.workspaceMountId?.value}, but runtime task targets " +
                            "${workerTarget.workspaceMountId?.value}"
                    }
                }
                AiToolExecutionScope.COMMAND_TASK_OWNER,
                AiToolExecutionScope.COMMAND_MONITOR_OWNER -> require(
                    expectedTarget is ConversationRuntimeTaskTarget.Worker
                ) {
                    "Command owner tool ${toolCall.call.name} cannot execute on Server"
                }
            }
        }

        val structured = java.util.concurrent.ConcurrentHashMap<String, kotlinx.serialization.json.JsonObject>()
        val results = coroutineScope {
            val deferreds: List<Deferred<ContentItem.ToolResult>> = toolCalls.map { toolCall ->
                async {
                    executeSingleToolWithProgress(
                        toolCall = toolCall,
                        callbackMap = callbackMap,
                        toolContext = toolContext,
                        invocationSurface = invocationSurface,
                        runtimeTaskId = runtimeTaskId,
                        executor = executor,
                        onToolExecutionChanged = onToolExecutionChanged,
                        resolvedSecrets = resolvedSecretsByToolCallId[toolCall.id.value].orEmpty(),
                        onStructuredContent = { structured[toolCall.id.value] = it },
                        preapproved = toolCall.id.value in preapprovedFingerprints,
                    )
                }
            }
            deferreds.awaitAll()
        }

        // Check if all executed tools have returnDirect=true
        val returnDirect = toolCalls.all { toolCall ->
            callbackMap[toolCall.call.name]?.metadata?.returnDirect == true
        }

        return ToolExecutionResult(results, returnDirect, structured.toMap())
    }

    private suspend fun executeSingleToolWithProgress(
        toolCall: ContentItem.ToolCall,
        callbackMap: Map<String, AiToolCallback>,
        toolContext: ToolExecutionContext,
        invocationSurface: AiToolInvocationSurface,
        runtimeTaskId: ConversationRuntimeTask.Id?,
        executor: ConversationRuntimeExecutorIdentity,
        onToolExecutionChanged: suspend (ConversationRuntimeToolExecution) -> Unit,
        resolvedSecrets: Map<String, String>,
        onStructuredContent: (kotlinx.serialization.json.JsonObject) -> Unit,
        preapproved: Boolean,
    ): ContentItem.ToolResult {
        return try {
            val started = ConversationRuntimeToolExecution(
                toolCallId = toolCall.id,
                toolName = toolCall.call.name,
                status = ConversationRuntimeToolExecution.Status.RUNNING,
                runtimeTaskId = runtimeTaskId,
                executor = executor,
                startedAt = Clock.System.now(),
            )
            onToolExecutionChanged(started)
            val result = executeSingleTool(
                toolCall,
                callbackMap,
                toolContext,
                invocationSurface,
                resolvedSecrets,
                onStructuredContent,
                preapproved,
            )
            onToolExecutionChanged(
                started.copy(
                    status = if (result.isError) {
                        ConversationRuntimeToolExecution.Status.FAILED
                    } else {
                        ConversationRuntimeToolExecution.Status.COMPLETED
                    },
                    completedAt = Clock.System.now(),
                    isError = result.isError,
                )
            )
            result
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val failed = ConversationRuntimeToolExecution(
                toolCallId = toolCall.id,
                toolName = toolCall.call.name,
                status = ConversationRuntimeToolExecution.Status.FAILED,
                runtimeTaskId = runtimeTaskId,
                executor = executor,
                startedAt = Clock.System.now(),
                completedAt = Clock.System.now(),
                isError = true,
            )
            onToolExecutionChanged(failed)
            throw error
        }
    }

    /**
     * Build callback map dynamically from the aggregated AI tool provider.
     */
    private fun buildCallbackMap(): Map<String, AiToolCallback> {
        return aiToolProvider.getTools().associateBy { it.definition.name }
    }

    private fun ConversationRuntimeTaskTarget.matches(executor: ConversationRuntimeExecutorIdentity): Boolean =
        when (this) {
            ConversationRuntimeTaskTarget.Server -> executor is ConversationRuntimeExecutorIdentity.Server
            is ConversationRuntimeTaskTarget.Worker ->
                executor is ConversationRuntimeExecutorIdentity.Worker &&
                    executor.identity.workerId == workerId
        }

    private suspend fun executeSingleTool(
        toolCall: ContentItem.ToolCall,
        callbackMap: Map<String, AiToolCallback>,
        toolContext: ToolExecutionContext,
        invocationSurface: AiToolInvocationSurface,
        resolvedSecrets: Map<String, String>,
        onStructuredContent: (kotlinx.serialization.json.JsonObject) -> Unit,
        preapproved: Boolean,
    ): ContentItem.ToolResult {
        val toolId = toolCall.id
        val toolName = toolCall.call.name
        val arguments = callbackMap.getValue(toolName).metadata.parseInvocationInput(
            toolCall.call.input,
            toolContext,
            invocationSurface,
        ).arguments.toString()

        log.debug { "Executing tool: $toolName (${toolCall.id.value})" }

        try {
            // Check approval
            val approvalResult = if (preapproved) ApprovalResult.Approved else toolApprovalService.approve(listOf(toolCall))
            if (approvalResult is ApprovalResult.Rejected) {
                log.warn { "Tool rejected: $toolName - ${approvalResult.reason}" }
                return ContentItem.ToolResult(
                    toolUseId = toolId,
                    toolName = toolName,
                    result = listOf(
                        ContentItem.ToolResult.Data.Text("Tool rejected: ${approvalResult.reason}")
                    ),
                    isError = true
                )
            }

            // Find callback
            val callback = callbackMap[toolName]
                ?: return ContentItem.ToolResult(
                    toolUseId = toolId,
                    toolName = toolName,
                    result = listOf(
                        ContentItem.ToolResult.Data.Text("Tool not found: $toolName")
                    ),
                    isError = true
                )
            val loggedArguments = if (callback.metadata.logInput) arguments else "[redacted]"

            // Validate JSON arguments before execution
            try {
                kotlinx.serialization.json.Json.parseToJsonElement(arguments)
            } catch (e: Exception) {
                log.error(e) { "Invalid JSON arguments for $toolName: $loggedArguments" }
                return ContentItem.ToolResult(
                    toolUseId = toolId,
                    toolName = toolName,
                    result = listOf(
                        ContentItem.ToolResult.Data.Text("Failed to parse tool arguments: ${e.message}")
                    ),
                    isError = true
                )
            }

            // Log tool call arguments for debugging
            log.info { "Executing tool: $toolName with arguments: $loggedArguments" }

            val parentJob = coroutineContext[Job]
            val cancellableToolContext = toolContext
                .withValue(TOOL_CONTEXT_TOOL_NAME, toolName)
                .withValue("toolCallId", toolCall.id.value)
                .withCancellationSignal(
                    object : ToolCancellationSignal {
                        override val job = parentJob
                        override fun throwIfCancellationRequested() {
                            if (parentJob?.isActive == false) throw CancellationException("Tool execution cancelled: $toolName")
                        }
                    }
                )

            // Execute on IO dispatcher (blocking call)
            val result = withContext(Dispatchers.IO) {
                val prepared = secretArgumentSubstitutor.prepare(toolName, arguments, resolvedSecrets)
                val invocationContext = prepared.secretEnvironment
                    .takeIf(Map<String, String>::isNotEmpty)
                    ?.let { cancellableToolContext.withValue(TOOL_CONTEXT_SECRET_ENVIRONMENT, it) }
                    ?: cancellableToolContext
                callback.callResult(
                    prepared.arguments,
                    invocationContext,
                )
            }

            result.structuredContent?.let(onStructuredContent)
            log.debug { "Tool $toolName completed: isError=${result.isError}" }

            return ContentItem.ToolResult(
                toolUseId = toolId,
                toolName = toolName,
                result = result.contentForModel().map { item ->
                    when (item) {
                        is AiToolResult.Text -> ContentItem.ToolResult.Data.Text(item.content)
                        is AiToolResult.Binary -> ContentItem.ToolResult.Data.Base64Data(
                            data = Base64.getEncoder().encodeToString(item.content),
                            mediaType = Conversation.Message.MediaType.parse(item.mediaType),
                            fileName = item.fileName,
                        )
                    }
                },
                isError = result.isError
            )

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val loggedArguments = callbackMap[toolName]
                ?.takeIf { it.metadata.logInput }
                ?.let { arguments }
                ?: "[redacted]"
            log.error(e) { "Tool execution failed: $toolName with arguments: $loggedArguments" }
            return ContentItem.ToolResult(
                toolUseId = toolId,
                toolName = toolName,
                result = listOf(
                    ContentItem.ToolResult.Data.Text("Error: ${e.message ?: e::class.simpleName}")
                ),
                isError = true
            )
        }
    }
}

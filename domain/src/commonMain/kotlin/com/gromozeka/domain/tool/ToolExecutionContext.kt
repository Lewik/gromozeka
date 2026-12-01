package com.gromozeka.domain.tool

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.Workspace
import com.gromozeka.domain.model.WorkspaceMount
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import kotlin.time.Clock
import kotlin.time.Instant

/** Trusted transport metadata. Never decoded from tool arguments or the public context map. */
data class WorkerRequestExecutionContext(val requestId: String, val startDeadline: Instant)

const val TOOL_CONTEXT_CONVERSATION_ID = "conversationId"
const val TOOL_CONTEXT_THREAD_ID = "threadId"
const val TOOL_CONTEXT_TARGET_MESSAGE_ID = "targetMessageId"
const val TOOL_CONTEXT_PROJECT_ID = "projectId"
const val TOOL_CONTEXT_WORKSPACE_ID = "workspaceId"
const val TOOL_CONTEXT_WORKSPACE_MOUNT_ID = "workspaceMountId"
const val TOOL_CONTEXT_WORKSPACE_ROOT_PATH = "workspaceRootPath"
const val TOOL_CONTEXT_WORKER_ID = "workerId"
const val TOOL_CONTEXT_AGENT_DEFINITION_ID = "agentDefinitionId"
const val TOOL_CONTEXT_USER_ID = "userId"
const val TOOL_CONTEXT_TOOL_NAME = "toolName"
const val TOOL_CONTEXT_VISUAL_ID = "visualId"
const val TOOL_CONTEXT_MEMORY_RESULT_DELIVERY = "memoryResultDelivery"
const val TOOL_CONTEXT_MEMORY_NAMESPACE = "memoryNamespace"
const val TOOL_CONTEXT_SECRET_ENVIRONMENT = "secretEnvironment"
const val TOOL_CONTEXT_INVOCATION_SURFACE = "invocationSurface"

const val TOOL_CONTEXT_MEMORY_RESULT_DELIVERY_AUTOMATIC = "conversation_runtime"

/**
 * Framework-agnostic execution context for AI tools.
 */
data class ToolExecutionContext(
    private val values: Map<String, Any?> = emptyMap(),
    val cancellationSignal: ToolCancellationSignal = ToolCancellationSignal.None,
    val workerRequest: WorkerRequestExecutionContext? = null,
    val asyncOrigin: com.gromozeka.domain.model.AsyncToolOrigin? = null,
    val modelVisibleToolNames: Set<String> = emptySet(),
) {
    /** Only a start fence: never apply the delivery TTL to an already running command. */
    fun checkStartAllowed(now: Instant = Clock.System.now()) {
        cancellationSignal.throwIfCancellationRequested()
        check(workerRequest?.let { now < it.startDeadline } != false) {
            "Worker request start deadline expired before process launch"
        }
    }

    fun get(key: String): Any? = values[key]

    fun getString(key: String): String? = values[key] as? String

    fun getContext(): Map<String, Any?> = values

    fun asMap(): Map<String, Any?> = values

    fun withCancellationSignal(signal: ToolCancellationSignal): ToolExecutionContext =
        copy(cancellationSignal = signal)

    fun withValue(key: String, value: Any?): ToolExecutionContext =
        copy(values = values + (key to value))

    fun withInvocationSurface(surface: AiToolInvocationSurface): ToolExecutionContext {
        getString(TOOL_CONTEXT_INVOCATION_SURFACE)?.let {
            require(it == surface.contextValue) { "Tool invocation surface conflicts with its trusted entry point" }
        }
        return withValue(TOOL_CONTEXT_INVOCATION_SURFACE, surface.contextValue)
    }
}

fun ToolExecutionContext?.invocationSurfaceOrNull(): AiToolInvocationSurface? =
    this?.getString(TOOL_CONTEXT_INVOCATION_SURFACE)?.let { value ->
        AiToolInvocationSurface.entries.singleOrNull { it.contextValue == value }
            ?: error("Unknown tool invocation surface")
    }

fun ToolExecutionContext?.requiredInvocationSurface(): AiToolInvocationSurface =
    invocationSurfaceOrNull() ?: error("Tool invocation surface is required")

/** Server resolves this correlation against its stored request; it is not an actor assertion. */
fun ToolExecutionContext.backgroundActivityLaunchReference(): com.gromozeka.domain.service.BackgroundActivityLaunchReference? =
    workerRequest?.let { request ->
        val callId = if (getString(TOOL_CONTEXT_VISUAL_ID) != null) null else {
            requireNotNull(getString("toolCallId")?.takeIf(String::isNotBlank)) {
                "Worker tool launch requires its trusted tool call id"
            }
        }
        com.gromozeka.domain.service.BackgroundActivityLaunchReference(request.requestId, callId)
    }

fun ToolExecutionContext?.requiredProjectId(): Project.Id =
    requiredString(TOOL_CONTEXT_PROJECT_ID, "Project id").let(Project::Id)

fun ToolExecutionContext?.requiredWorkspaceId(): Workspace.Id =
    requiredString(TOOL_CONTEXT_WORKSPACE_ID, "Workspace id").let(Workspace::Id)

fun ToolExecutionContext?.requiredWorkspaceMountId(): WorkspaceMount.Id =
    requiredString(TOOL_CONTEXT_WORKSPACE_MOUNT_ID, "Workspace mount id").let(WorkspaceMount::Id)

fun ToolExecutionContext?.requiredWorkspaceRootPath(): String =
    requiredString(TOOL_CONTEXT_WORKSPACE_ROOT_PATH, "Workspace root path")

fun ToolExecutionContext?.requiredAgentDefinitionId(): AgentDefinition.Id =
    requiredString(TOOL_CONTEXT_AGENT_DEFINITION_ID, "Agent definition id").let(AgentDefinition::Id)

fun ToolExecutionContext?.requiredWorkerId(): ConversationRuntimeWorkerId =
    requiredString(TOOL_CONTEXT_WORKER_ID, "Worker id").let(::ConversationRuntimeWorkerId)

fun ToolExecutionContext?.requiredUserId(): User.Id =
    requiredString(TOOL_CONTEXT_USER_ID, "User id").let(User::Id)

private fun ToolExecutionContext?.requiredString(key: String, label: String): String =
    this?.getString(key)?.takeIf { it.isNotBlank() }
        ?: error("$label is required in tool execution context")

fun interface ToolCancellationSignal {
    val job: kotlinx.coroutines.Job? get() = null
    fun throwIfCancellationRequested()

    companion object {
        val None = ToolCancellationSignal {}
    }
}

package com.gromozeka.server

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolCallResult
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.AiToolExecutionScope
import com.gromozeka.domain.tool.AiToolMetadata
import com.gromozeka.domain.tool.AiToolResult
import com.gromozeka.domain.tool.TOOL_CONTEXT_CONVERSATION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_THREAD_ID
import com.gromozeka.domain.tool.ToolExecutionContext
import com.gromozeka.domain.tool.requiredAgentDefinitionId
import com.gromozeka.domain.tool.requiredUserId
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.springframework.stereotype.Service

@Service
class LiveScreenTool(
    private val live: LiveVoiceApplicationService,
    private val clients: ClientPresentationRegistry,
) : AiToolCallback {
    override val definition = AiToolDefinition(
        name = "grz_live_screen",
        description = "Read the latest image from the screen the caller chose to share with Live in this thread. " +
            "Set after_action=true after an action to allow 500 ms for the UI to settle before taking a new frame. " +
            "This is a view, not a Worker display or a coordinate reference for computer actions.",
        inputSchema = """{"type":"object","properties":{"after_action":{"type":"boolean"}},"additionalProperties":false}""",
        annotations = AiToolAnnotations(readOnlyHint = true, destructiveHint = false),
    )
    override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER, visibleToMemoryPipeline = false)

    override fun call(toolInput: String, context: ToolExecutionContext?): String = runBlocking {
        callResult(toolInput, context).renderText()
    }

    override suspend fun callResult(toolInput: String, context: ToolExecutionContext?): AiToolCallResult {
        require(context.requiredAgentDefinitionId() == RuntimeCatalogTemplateDefaults.operatorAgentId) { "Only Operator can read its Live screen" }
        val caller = context.requiredUserId()
        val scope = requireNotNull(context)
        val conversation = Conversation.Id(requireNotNull(scope.getString(TOOL_CONTEXT_CONVERSATION_ID)))
        val thread = Conversation.Thread.Id(requireNotNull(scope.getString(TOOL_CONTEXT_THREAD_ID)))
        val args = Json.parseToJsonElement(toolInput).jsonObject
        require(args.keys.all { it == "after_action" }) { "Unexpected Live screen arguments" }
        if (args["after_action"]?.jsonPrimitive?.boolean == true) delay(500)
        scope.cancellationSignal.throwIfCancellationRequested()
        val screen = live.captureScreen(caller, conversation, thread) { connection, request ->
            clients.requestLiveScreen(caller, connection, request)
        } ?: return AiToolCallResult(content = listOf(AiToolResult.Text("No current shared Live screen in this thread.")), isError = true)
        return AiToolCallResult(content = listOf(AiToolResult.Binary(screen, "Live screen.jpg", "image/jpeg")))
    }
}

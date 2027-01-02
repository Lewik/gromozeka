package com.gromozeka.application.service.memory

import com.gromozeka.application.service.ConversationArtifactApplicationService.Companion.MAX_TOOL_PREVIEW_CHARACTERS
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.memory.semantic.DuplicateMemoryRecordException
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.safeToolOutputText
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemoryRevision
import com.gromozeka.domain.model.memory.semantic.MemoryWriteWarning
import com.gromozeka.domain.tool.AiToolAccessPolicy
import com.gromozeka.domain.tool.AiToolCallResult
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolContextField
import com.gromozeka.domain.tool.ServerToolMetadata
import com.gromozeka.domain.tool.TOOL_CONTEXT_AGENT_DEFINITION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_PROJECT_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_USER_ID
import com.gromozeka.domain.tool.ToolExecutionContext
import com.gromozeka.domain.tool.requireInvocationContext
import com.gromozeka.domain.tool.withContextRequirements
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

val semanticMemoryToolNames = setOf(
    MEMORY_ENTITY_CREATE_TOOL_NAME, MEMORY_ENTITY_GET_TOOL_NAME, MEMORY_ENTITY_SEARCH_TOOL_NAME, MEMORY_ENTITY_RENAME_TOOL_NAME,
    MEMORY_ASSERTION_RECORD_TOOL_NAME, MEMORY_ASSERTION_CHANGE_TOOL_NAME, MEMORY_ASSERTION_LIST_TOOL_NAME,
    MEMORY_ASSERTION_SEARCH_TOOL_NAME, MEMORY_ASSERTION_REINDEX_TOOL_NAME,
    MEMORY_FRAME_SEARCH_TOOL_NAME, MEMORY_FRAME_GET_TOOL_NAME, MEMORY_FRAME_REINDEX_TOOL_NAME,
    MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME,
    MEMORY_REVISION_UNDO_TOOL_NAME,
)

abstract class SemanticMemoryToolCallback : AiToolCallback {
    final override val metadata = ServerToolMetadata.withContextRequirements(AiToolContextField.USER, AiToolContextField.PROJECT)
        .copy(accessPolicy = AiToolAccessPolicy.AUTHENTICATED, visibleToMemoryPipeline = false, logInput = false)

    final override fun call(toolInput: String, context: ToolExecutionContext?): String =
        runBlocking { callResult(toolInput, context).renderText() }

    final override suspend fun callResult(toolInput: String, context: ToolExecutionContext?): AiToolCallResult {
        metadata.requireInvocationContext(context)
        val trustedContext = checkNotNull(context)
        val caller = SemanticMemoryCaller(
            projectId = Project.Id(checkNotNull(trustedContext.getString(TOOL_CONTEXT_PROJECT_ID))),
            actor = MemoryRevision.Actor(
                userId = User.Id(checkNotNull(trustedContext.getString(TOOL_CONTEXT_USER_ID))),
                agentDefinitionId = trustedContext.getString(TOOL_CONTEXT_AGENT_DEFINITION_ID)?.let(AgentDefinition::Id),
            ),
        )
        val result = try {
            invoke(toolInput, caller)
        } catch (duplicate: DuplicateMemoryRecordException) {
            if (duplicate.suppressedExceptions.isNotEmpty()) throw duplicate
            buildJsonObject {
                put("status", "duplicate")
                put("record_type", duplicate.recordType.name.lowercase())
                put("existing_id", duplicate.existingId)
                put("revision", duplicate.snapshot.revision)
            }
        }
        return AiToolCallResult(structuredContent = result)
    }

    protected abstract suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject
}

internal fun MemoryWriteWarning.toToolText(): String = when (this) {
    MemoryWriteWarning.FRAME_EMBEDDINGS_NOT_UPDATED ->
        "More than ${FrameSearchRepository.RENAME_EMBEDDING_LIMIT} active Frames reference this Entity. " +
            "Their embeddings were not updated; context search may miss them under the current name."
}

internal val semanticMemoryEntityIdSchema = semanticMemoryStringSchema(Entity.MAX_ENTITY_ID_LENGTH, "Stable Entity ID returned by memory tools.")

internal fun JsonObject.fitsToolPreview() = toString().safeToolOutputText().length <= MAX_TOOL_PREVIEW_CHARACTERS

internal fun semanticMemoryStringSchema(maxLength: Int, description: String) = buildJsonObject {
    put("type", "string")
    put("minLength", 1)
    put("maxLength", maxLength)
    put("description", description)
}

internal fun semanticMemoryObjectSchema(vararg required: String, description: String? = null, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
    put("type", "object")
    description?.let { put("description", it) }
    put("additionalProperties", false)
    put("required", JsonArray(required.map(::JsonPrimitive)))
    putJsonObject("properties", fields)
}

internal fun semanticMemoryToolSchema(required: List<String>, snapshot: Boolean = false, fields: JsonObjectBuilder.() -> Unit): String =
    buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        put("required", JsonArray(required.map(::JsonPrimitive)))
        putJsonObject("properties") {
            fields()
            if (snapshot) {
                putJsonObject("revision") {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "Exact published bank revision. Zero is the empty bank. Do not combine with known_at.")
                }
                putJsonObject("known_at") {
                    put("type", "string")
                    put("format", "date-time")
                    put("description", "Select the last revision whose server-assigned recording time is at or before this instant. Include a UTC offset. This is not commit time. Do not combine with revision.")
                }
            }
        }
    }.toString()

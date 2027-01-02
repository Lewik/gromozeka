package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.FrameReadApplicationService
import com.gromozeka.application.service.memory.semantic.FrameSearchApplicationService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MEMORY_RECORD_ID_MAX_LENGTH
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolDefinition
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.springframework.stereotype.Component

const val MEMORY_FRAME_SEARCH_TOOL_NAME = "memory_frame_search"
const val MEMORY_FRAME_GET_TOOL_NAME = "memory_frame_get"
const val MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME = "memory_frame_definition_search"

@Component
class MemoryFrameSearchToolCallback(
    private val frames: FrameReadApplicationService,
    private val contextSearch: FrameSearchApplicationService,
) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_FRAME_SEARCH_TOOL_NAME,
        description = "Find Frames with active Assertions in the selected project. Pass context as a short text fragment to enrich, " +
            "for example 'Atlas staging: connection parameters and deployment restrictions'. This uses the embedding model, " +
            "returns up to ${FrameSearchRepository.CANDIDATE_LIMIT} cards at the latest revision, and cannot be combined with exact, cursor, revision or known_at. " +
            "If index_complete is false, some active Frames are not indexed with the selected model. A semantic miss does not prove absence. " +
            "Use exact for typed values or a definition ID without any model call. Omit role_id to match a value in any role. " +
            "All filters must match the same Frame. Exact search accepts revision or known_at; pass next_cursor as cursor " +
            "instead of exact and snapshot selectors. No quotes or generated answer; read chosen IDs with memory_frame_get on the returned revision.",
        inputSchema = semanticMemoryToolSchema(emptyList(), snapshot = true) {
            put("context", semanticMemoryStringSchema(FrameSearchApplicationService.MAX_CONTEXT_LENGTH,
                "Short text to enrich with related Frames, not an instruction. Latest revision only, no cursor."))
            put("exact", frameExactSchema)
            put("cursor", frameCursorSchema)
            putJsonObject("limit") {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", FrameReadApplicationService.MAX_SEARCH_LIMIT)
                put("description", "Exact: default 20, max 50. Context: default and max 10, no continuation.")
            }
        },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("Frame search", "expected context, exact filters or a continuation cursor") {
            decodeFromString<SearchInput>(toolInput)
        }
        input.context?.let { context ->
            require(input.exact == null && input.cursor == null && input.revision == null && input.knownAt == null) {
                "Use context without exact, cursor, revision or known_at"
            }
            return frameContextJson(contextSearch.enrich(caller, context, input.limit ?: FrameSearchRepository.CANDIDATE_LIMIT))
        }
        val selection = frameSnapshot(input.revision, input.knownAt)
        val limit = input.limit ?: FrameReadApplicationService.DEFAULT_SEARCH_LIMIT
        val result = frames.search(caller, input.exact?.toExact(), selection, limit, input.cursor?.toCursor())
        return framePageJson(caller.projectId, limit, result)
    }

    @Serializable
    private data class SearchInput(
        val context: String? = null,
        val exact: FrameExactInput? = null,
        val cursor: CursorInput? = null,
        val limit: Int? = null,
        val revision: Long? = null,
        @SerialName("known_at") val knownAt: String? = null,
    )

    @Serializable
    private data class CursorInput(
        @SerialName("project_id") val projectId: String,
        val exact: FrameExactInput,
        val revision: Long,
        @SerialName("after_frame_id") val afterFrameId: String,
    ) {
        fun toCursor() = FrameReadApplicationService.Cursor(Project.Id(projectId), exact.toExact(), revision, Frame.Id(afterFrameId))
    }
}

@Component
class MemoryFrameDefinitionSearchToolCallback(
    private val frames: FrameReadApplicationService,
    private val contextSearch: FrameSearchApplicationService,
) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME,
        description = "Find reusable Frame definitions in the selected project, even if they have no active Frames. " +
            "Pass either name or context. Use name for an exact lookup without a model, oldest first. Only name accepts revision or known_at. " +
            "Use context when the name is unknown or exact lookup found no suitable schema. Describe the relation and roles. " +
            "Context uses embeddings and returns up to ${FrameSearchRepository.CANDIDATE_LIMIT} candidates at the latest revision. " +
            "If index_complete is false, some definitions are not indexed with the selected model. A semantic miss does not prove absence. " +
            "Compare the returned descriptions and roles before reusing an ID in memory_assertion_record.",
        inputSchema = semanticMemoryToolSchema(emptyList(), snapshot = true) {
            put("context", semanticMemoryStringSchema(FrameSearchApplicationService.MAX_CONTEXT_LENGTH,
                "Describe the relation and roles you are looking for, not examples from the Source. Latest revision only."))
            putJsonObject("name") {
                put("type", "string")
                put("pattern", FrameDefinition.NAME_PATTERN)
                put("description", "Exact definition name in lower snake case, for example service_port.")
            }
            putJsonObject("limit") {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", FrameReadApplicationService.MAX_SEARCH_LIMIT)
                put("description", "Name: default 20, max 50. Context: default and max 10.")
            }
        },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("Frame definition search", "expected name or context, with an optional limit") {
            decodeFromString<Input>(toolInput)
        }
        input.context?.let { context ->
            require(input.name == null && input.revision == null && input.knownAt == null) {
                "Use context without name, revision or known_at"
            }
            return frameDefinitionContextJson(contextSearch.searchDefinitions(caller, context, input.limit ?: FrameSearchRepository.CANDIDATE_LIMIT))
        }
        val name = requireNotNull(input.name) { "Specify a definition name or context" }
        val limit = input.limit ?: FrameReadApplicationService.DEFAULT_SEARCH_LIMIT
        val result = frames.searchDefinitions(caller, frameSnapshot(input.revision, input.knownAt), name, limit)
        return frameDefinitionSearchJson(result, limit)
    }

    @Serializable
    private data class Input(
        val name: String? = null,
        val context: String? = null,
        val limit: Int? = null,
        val revision: Long? = null,
        @SerialName("known_at") val knownAt: String? = null,
    )
}

@Component
class MemoryFrameGetToolCallback(private val frames: FrameReadApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_FRAME_GET_TOOL_NAME,
        description = "Read selected Frames by ID, in input order, within the selected project. Pass revision from Frame search to read the same snapshot. Only Frames with active Assertions are visible; unavailable IDs are listed in not_found_ids. Quotes are not loaded by default. Set include_quotes to true only when short samples of exact Source quotes and their provenance are needed. No model call.",
        inputSchema = semanticMemoryToolSchema(listOf("frame_ids"), snapshot = true) {
            putJsonObject("frame_ids") {
                put("type", "array")
                put("minItems", 1)
                put("maxItems", FrameReadApplicationService.MAX_GET_IDS)
                put("uniqueItems", true)
                put("items", frameIdSchema)
            }
            putJsonObject("include_quotes") {
                put("type", "boolean")
                put("default", false)
                put("description", "Include a bounded sample of active exact quotes with Source references.")
            }
        },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("Frame get", "expected frame_ids and optional include_quotes and snapshot selector") {
            decodeFromString<GetInput>(toolInput)
        }
        val ids = input.frameIds.map { Frame.Id(it) }
        val result = frames.get(caller, frameSnapshot(input.revision, input.knownAt), ids, input.includeQuotes)
        return frameBatchJson(ids, result)
    }

    @Serializable
    private data class GetInput(
        @SerialName("frame_ids") val frameIds: List<String>,
        @SerialName("include_quotes") val includeQuotes: Boolean = false,
        val revision: Long? = null,
        @SerialName("known_at") val knownAt: String? = null,
    )
}

private fun frameSnapshot(revision: Long?, knownAt: String?) =
    MemorySnapshot.Selection(revision, knownAt?.let { parseMemoryToolInstant("known_at", it) })

@Serializable
private data class FrameExactInput(
    @SerialName("definition_id") val definitionId: String? = null,
    val filters: List<RoleFilterInput> = emptyList(),
) {
    fun toExact() = FrameReadRepository.Exact(definitionId?.let { FrameDefinition.Id(it) }, filters.map { filter ->
        FrameReadRepository.RoleFilter(filter.value.toFrameRoleValue("exact.filters.value"), filter.roleId?.let { FrameDefinition.Role.Id(it) })
    })

    @Serializable
    data class RoleFilterInput(val value: JsonElement, @SerialName("role_id") val roleId: String? = null)
}

private val frameIdSchema = semanticMemoryStringSchema(MEMORY_RECORD_ID_MAX_LENGTH, "Stable Frame ID returned by memory tools.")

private val frameExactSchema = semanticMemoryObjectSchema(description = "Specify a definition_id, at least one filter, or both.") {
    put("definition_id", semanticMemoryStringSchema(MEMORY_RECORD_ID_MAX_LENGTH, "Only match this definition. Omit to search all definitions."))
    putJsonObject("filters") {
        put("type", "array")
        put("maxItems", FrameReadRepository.MAX_FILTERS)
        put("items", semanticMemoryObjectSchema("value") {
            put("value", frameRoleValueSchema)
            putJsonObject("role_id") {
                put("type", "string")
                put("pattern", FrameDefinition.NAME_PATTERN)
                put("description", "Omit to match the typed value in any role.")
            }
        })
    }
}

private val frameCursorSchema = semanticMemoryObjectSchema("project_id", "exact", "revision", "after_frame_id",
    description = "Copy next_cursor from the preceding page. Omit exact, revision and known_at at the top level.",
) {
    put("project_id", semanticMemoryStringSchema(MEMORY_RECORD_ID_MAX_LENGTH, "Project from the preceding page."))
    put("exact", frameExactSchema)
    putJsonObject("revision") { put("type", "integer"); put("minimum", 1) }
    put("after_frame_id", frameIdSchema)
}

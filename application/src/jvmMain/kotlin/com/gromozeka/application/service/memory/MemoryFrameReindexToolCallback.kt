package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.FrameSearchApplicationService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolDefinition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.springframework.stereotype.Component

const val MEMORY_FRAME_REINDEX_TOOL_NAME = "memory_frame_reindex"

@Component
class MemoryFrameReindexToolCallback(private val search: FrameSearchApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_FRAME_REINDEX_TOOL_NAME,
        description = "On request, fill missing Frame and definition embeddings in the selected project, up to ${FrameSearchRepository.REINDEX_BATCH_SIZE} of each per call. " +
            "Use after an upgrade or model change. A model change replaces this project's Frame and definition vectors, not its records or quote index. " +
            "Call again while index_complete is false; stop on error. This does not refresh existing vectors after a large rename with the same model.",
        inputSchema = semanticMemoryToolSchema(emptyList()) {},
        annotations = AiToolAnnotations(readOnlyHint = false),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("Frame reindex input", "expected an empty object") { decodeFromString<JsonObject>(toolInput) }
        if (input.isNotEmpty()) invalidMemoryToolInput("Frame reindex input", "unexpected field")
        val result = search.reindex(caller)
        return buildJsonObject {
            put("indexed", result.indexed)
            put("definitions_indexed", result.definitionsIndexed)
            put("index_complete", result.indexComplete)
        }
    }
}

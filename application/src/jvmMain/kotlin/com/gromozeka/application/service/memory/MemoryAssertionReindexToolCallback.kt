package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.AssertionSearchApplicationService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolDefinition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component

const val MEMORY_ASSERTION_REINDEX_TOOL_NAME = "memory_assertion_reindex"

@Component
@ConditionalOnProperty(name = ["gromozeka.runtime.server.enabled"], havingValue = "true", matchIfMissing = true)
class MemoryAssertionReindexToolCallback(private val search: AssertionSearchApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ASSERTION_REINDEX_TOOL_NAME,
        description = "Fill up to ${AssertionSearchRepository.REINDEX_BATCH_SIZE} missing quote embeddings in the selected project. " +
            "Use on request after an upgrade or model change. Changing the model replaces that project's old quote index, not its Assertions. " +
            "Only active Assertion quotes are sent to the configured model. Call again if index_complete is false; stop on error.",
        inputSchema = semanticMemoryToolSchema(emptyList()) {},
        annotations = AiToolAnnotations(readOnlyHint = false),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("Assertion reindex input", "expected an empty object") { decodeFromString<JsonObject>(toolInput) }
        if (input.isNotEmpty()) invalidMemoryToolInput("Assertion reindex input", "unexpected field")
        val result = search.reindex(caller)
        return buildJsonObject {
            put("indexed", result.indexed)
            put("index_complete", result.indexComplete)
        }
    }
}

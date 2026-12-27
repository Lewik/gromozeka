package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.AssertionSearchApplicationService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolDefinition
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component

const val MEMORY_ASSERTION_SEARCH_TOOL_NAME = "memory_assertion_search"

@Component
@ConditionalOnProperty(name = ["gromozeka.runtime.server.enabled"], havingValue = "true", matchIfMissing = true)
class MemoryAssertionSearchToolCallback(private val search: AssertionSearchApplicationService) : SemanticMemoryToolCallback() {
    override val available: Boolean get() = search.available

    override val definition = AiToolDefinition(
        name = MEMORY_ASSERTION_SEARCH_TOOL_NAME,
        description = "Find up to five active Assertions by similarity to their saved Source quotes in the selected project. Use a short clue when the Entity is unknown. Results are candidates, not an answer. Check the quotes, follow Entity IDs at the returned revision, and do not treat an incomplete index as evidence of absence.",
        inputSchema = semanticMemoryToolSchema(listOf("query")) {
            put("query", semanticMemoryStringSchema(AssertionSearchApplicationService.MAX_QUERY_LENGTH, "Short clue to look for in saved quotes."))
        },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("Assertion search", "expected a query string") { decodeFromString<Input>(toolInput) }
        return assertionSearchJson(search.search(caller, input.query))
    }

    @Serializable
    private data class Input(val query: String)
}

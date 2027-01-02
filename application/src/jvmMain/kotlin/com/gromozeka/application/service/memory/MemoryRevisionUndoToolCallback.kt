package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.MemoryRevisionUndoService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolDefinition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.springframework.stereotype.Component

const val MEMORY_REVISION_UNDO_TOOL_NAME = "memory_revision_undo"

@Component
class MemoryRevisionUndoToolCallback(private val revisions: MemoryRevisionUndoService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_REVISION_UNDO_TOOL_NAME,
        description = "Destructive and irreversible. Permanently remove the effects of the latest live revision from the selected project memory bank. There is no redo. Use only in an emergency when the user directly asks for this Undo after a mistaken write. Never call it on your own initiative. Do not use it for ordinary corrections or retractions. If Undo restores an Assertion or a previous Entity name, relevant search vectors are prepared before publication. Undo of a name change affecting more than ${FrameSearchRepository.RENAME_EMBEDDING_LIMIT} active Frames leaves their vectors unchanged and returns a warning.",
        inputSchema = semanticMemoryToolSchema(listOf("expected_revision")) {
            putJsonObject("expected_revision") {
                put("type", "integer")
                put("minimum", 1)
                put("description", "Exact revision to undo. If it is not the current live revision, nothing is removed.")
            }
        },
        annotations = AiToolAnnotations(destructiveHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("Undo input", "expected an object with expected_revision") {
            decodeFromString<JsonObject>(toolInput)
        }
        if (input.keys.any { it != "expected_revision" }) invalidMemoryToolInput("Undo input", "unexpected field")
        val value = input["expected_revision"] ?: invalidMemoryToolInput("expected_revision", "required field is missing")
        val expected = (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
            ?: invalidMemoryToolInput("expected_revision", "expected a positive integer")
        val result = revisions.undo(caller, expected)
        return buildJsonObject {
            put("status", "undone")
            put("undone_revision", result.undoneRevision)
            put("revision", result.snapshot.revision)
            result.warning?.let { put("warning", it.toToolText()) }
        }
    }
}

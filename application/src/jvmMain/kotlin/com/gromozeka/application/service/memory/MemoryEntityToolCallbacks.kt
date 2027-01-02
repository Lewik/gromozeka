package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.EntityApplicationService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntityRepository
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolDefinition
import kotlinx.serialization.json.*
import org.springframework.stereotype.Component

const val MEMORY_ENTITY_CREATE_TOOL_NAME = "memory_entity_create"
const val MEMORY_ENTITY_GET_TOOL_NAME = "memory_entity_get"
const val MEMORY_ENTITY_SEARCH_TOOL_NAME = "memory_entity_search"
const val MEMORY_ENTITY_RENAME_TOOL_NAME = "memory_entity_rename"

@Component
class MemoryEntityCreateToolCallback(private val entities: EntityApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_CREATE_TOOL_NAME,
        description = "Create an Entity in the selected project's semantic memory and publish its first name version. Search first to reuse the same referent. An occupied canonical name returns duplicate with the existing Entity ID. Names are lookup metadata, not facts. No model call.",
        inputSchema = semanticMemoryToolSchema(listOf("canonical_name")) {
            put("canonical_name", canonicalNameSchema)
            putJsonObject("aliases") {
                put("type", "array")
                put("maxItems", Entity.MAX_ENTITY_ALIASES)
                put("uniqueItems", true)
                put("items", semanticMemoryStringSchema(Entity.MAX_ENTITY_NAME_LENGTH, "Alternative lookup name."))
            }
        },
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = entityToolInput(toolInput, "canonical_name", "aliases")
        val result = entities.create(caller, input.requiredText("canonical_name"), input.aliases())
        return buildJsonObject {
            put("status", "created")
            put("revision", result.snapshot.revision)
            put("entity", result.entity.toToolJson())
        }
    }
}

@Component
class MemoryEntityRenameToolCallback(private val entities: EntityApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_RENAME_TOOL_NAME,
        description = "Rename an Entity in the current revision of the selected project, preserving its ID and name history. The old canonical name is not added as an alias. If the new name was an alias, it becomes the canonical name. An unchanged name does not publish a revision. A name taken by another Entity returns duplicate and leaves both names unchanged. Updates vectors for up to ${FrameSearchRepository.RENAME_EMBEDDING_LIMIT} active Frames; above that limit, the rename succeeds with a warning and leaves their vectors unchanged.",
        inputSchema = semanticMemoryToolSchema(listOf("entity_id", "canonical_name")) {
            put("entity_id", semanticMemoryEntityIdSchema)
            put("canonical_name", canonicalNameSchema)
        },
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = entityToolInput(toolInput, "entity_id", "canonical_name")
        val result = entities.rename(caller, Entity.Id(input.requiredText("entity_id")), input.requiredText("canonical_name"))
        return buildJsonObject {
            put("status", if (result.changed) "renamed" else "unchanged")
            put("revision", result.snapshot.revision)
            put("entity", result.entity.toToolJson())
            result.warning?.let { put("warning", it.toToolText()) }
        }
    }
}

@Component
class MemoryEntityGetToolCallback(private val entities: EntityApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_GET_TOOL_NAME,
        description = "Read an Entity by ID in the selected project's semantic memory. Use revision or known_at to read past names, or omit both for the latest snapshot.",
        inputSchema = semanticMemoryToolSchema(listOf("entity_id"), snapshot = true) { put("entity_id", semanticMemoryEntityIdSchema) },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = entityToolInput(toolInput, "entity_id", "revision", "known_at")
        val result = entities.find(caller, Entity.Id(input.requiredText("entity_id")), input.snapshotSelection())
        return buildJsonObject {
            put("status", if (result.entity == null) "not_found" else "found")
            put("revision", result.snapshot.revision)
            result.entity?.let { put("entity", it.toToolJson()) }
        }
    }
}

@Component
class MemoryEntitySearchToolCallback(private val entities: EntityApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_SEARCH_TOOL_NAME,
        description = "Find Entities by an exact canonical name or alias in one snapshot of the selected project. Matching ignores case and repeated whitespace. Returns IDs, canonical names, and match kinds, with canonical matches first. An alias can match more than one Entity. If has_more is true, try a more specific name. Use memory_entity_get at the returned revision for aliases. Use revision or known_at, or omit both for the latest snapshot.",
        inputSchema = semanticMemoryToolSchema(listOf("query"), snapshot = true) {
            put("query", semanticMemoryStringSchema(Entity.MAX_ENTITY_NAME_LENGTH, "Full canonical name or alias."))
            putJsonObject("limit") {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", EntityApplicationService.MAX_SEARCH_LIMIT)
                put("default", EntityApplicationService.DEFAULT_SEARCH_LIMIT)
            }
        },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = entityToolInput(toolInput, "query", "limit", "revision", "known_at")
        val query = input.requiredText("query")
        val limit = input.searchLimit()
        val result = entities.search(caller, query, limit, input.snapshotSelection())
        return result.toSearchToolJson(query, limit)
    }
}

private val canonicalNameSchema = semanticMemoryStringSchema(Entity.MAX_ENTITY_NAME_LENGTH, "Primary lookup and display name, not a fact.")

private fun entityToolInput(toolInput: String, vararg allowedFields: String): JsonObject =
    decodeMemoryToolInput("Entity input", "expected a JSON object") {
        decodeFromString<JsonObject>(toolInput)
    }.also { input ->
        if (input.keys.any { it !in allowedFields }) invalidMemoryToolInput("Entity input", "unexpected field")
    }

private fun JsonObject.requiredText(field: String): String =
    (this[field] ?: invalidMemoryToolInput(field, "required field is missing")).text(field)

private fun JsonElement.text(field: String): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalidMemoryToolInput(field, "expected a string")

private fun JsonObject.aliases(): List<String> {
    val input = this["aliases"] ?: return emptyList()
    if (input !is JsonArray || input.any { it !is JsonPrimitive || !it.isString }) {
        invalidMemoryToolInput("aliases", "expected an array of strings")
    }
    return input.map { it.jsonPrimitive.content }
}

private fun JsonObject.snapshotSelection() = MemorySnapshot.Selection(
    revision = this["revision"]?.takeUnless { it == JsonNull }?.let {
        it.unquotedPrimitive()?.longOrNull ?: invalidMemoryToolInput("revision", "expected an integer")
    },
    knownAt = this["known_at"]?.takeUnless { it == JsonNull }?.let { parseMemoryToolInstant("known_at", it.text("known_at")) },
)

private fun JsonObject.searchLimit(): Int = this["limit"]?.let {
    it.unquotedPrimitive()?.intOrNull ?: invalidMemoryToolInput("limit", "expected an integer")
} ?: EntityApplicationService.DEFAULT_SEARCH_LIMIT

private fun JsonElement.unquotedPrimitive(): JsonPrimitive? = (this as? JsonPrimitive)?.takeUnless { it.isString }

private fun EntityRepository.SearchResult.toSearchToolJson(query: String, limit: Int): JsonObject {
    val revision = snapshot.revision
    if (matches.isEmpty()) return entitySearchJson(query, revision, emptyList(), hasMore = false)
    val page = mutableListOf<JsonObject>()
    var accepted: JsonObject? = null
    for ((index, hit) in matches.take(limit).withIndex()) {
        page.add(buildJsonObject {
            put("match", hit.match.name.lowercase())
            putJsonObject("entity") {
                put("id", hit.entityId.value)
                put("canonical_name", hit.canonicalName)
            }
        })
        val candidate = entitySearchJson(query, revision, page.toList(), hasMore = index + 1 < matches.size)
        if (!candidate.fitsToolPreview()) break
        accepted = candidate
    }
    return checkNotNull(accepted) { "A compact Entity match must fit the tool preview" }
}

private fun entitySearchJson(query: String, revision: Long, matches: List<JsonObject>, hasMore: Boolean) = buildJsonObject {
    put("query", query)
    put("revision", revision)
    put("count", matches.size)
    put("matches", JsonArray(matches))
    put("has_more", hasMore)
}

private fun Entity.State.toToolJson() = buildJsonObject {
    put("id", entity.id.value)
    put("canonical_name", canonicalName)
    put("aliases", JsonArray(aliases.sorted().map(::JsonPrimitive)))
    put("created_at", createdAt.toString())
    put("created_in_revision", entity.createdInRevision)
    put("from_revision", fromRevision)
}

package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.EntityApplicationService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntitySearchHit
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolDefinition
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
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
        description = "Create an Entity in the selected project's semantic memory and publish its first name version. Search first to reuse the same referent. Names are lookup metadata, not facts. No model call.",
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
        val input = Json.decodeFromString<Input>(toolInput)
        val result = entities.create(caller, input.canonicalName, input.aliases)
        return buildJsonObject {
            put("status", "created")
            put("revision", result.snapshot.revision)
            put("entity", result.entity.toToolJson())
        }
    }

    @Serializable
    private data class Input(@SerialName("canonical_name") val canonicalName: String, val aliases: List<String> = emptyList())
}

@Component
class MemoryEntityRenameToolCallback(private val entities: EntityApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_RENAME_TOOL_NAME,
        description = "Rename an Entity in the current revision of the selected project, preserving its ID and name history. The old canonical name is not added as an alias. If the new name was an alias, it becomes the canonical name. An unchanged name does not publish a revision.",
        inputSchema = semanticMemoryToolSchema(listOf("entity_id", "canonical_name")) {
            put("entity_id", semanticMemoryEntityIdSchema)
            put("canonical_name", canonicalNameSchema)
        },
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = Json.decodeFromString<Input>(toolInput)
        val result = entities.rename(caller, Entity.Id(input.entityId), input.canonicalName)
        return buildJsonObject {
            put("status", if (result.changed) "renamed" else "unchanged")
            put("revision", result.snapshot.revision)
            put("entity", result.entity.toToolJson())
        }
    }

    @Serializable
    private data class Input(@SerialName("entity_id") val entityId: String, @SerialName("canonical_name") val canonicalName: String)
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
        val input = Json.decodeFromString<Input>(toolInput)
        val result = entities.find(caller, Entity.Id(input.entityId), MemorySnapshot.Selection(input.revision, input.knownAt))
        return buildJsonObject {
            put("status", if (result.value == null) "not_found" else "found")
            put("revision", result.snapshot.revision)
            result.value?.let { put("entity", it.toToolJson()) }
        }
    }

    @Serializable
    private data class Input(
        @SerialName("entity_id") val entityId: String,
        val revision: Long? = null,
        @SerialName("known_at") val knownAt: Instant? = null,
    )
}

@Component
class MemoryEntitySearchToolCallback(private val entities: EntityApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_SEARCH_TOOL_NAME,
        description = "Search Entity names and aliases in one snapshot of the selected project's semantic memory. Results contain IDs, canonical names, and match kinds. Use memory_entity_get at the returned revision for aliases. If truncated_by_size is true, narrow the query. Matches are lexical, not evidence of identical referents. Use revision or known_at, or omit both for the latest snapshot.",
        inputSchema = semanticMemoryToolSchema(listOf("query"), snapshot = true) {
            put("query", semanticMemoryStringSchema(Entity.MAX_ENTITY_NAME_LENGTH, "Name or alias search text."))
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
        val input = Json.decodeFromString<Input>(toolInput)
        val result = entities.search(caller, input.query, input.limit, MemorySnapshot.Selection(input.revision, input.knownAt))
        return result.toSearchToolJson(input.query)
    }

    @Serializable
    private data class Input(
        val query: String,
        val limit: Int = EntityApplicationService.DEFAULT_SEARCH_LIMIT,
        val revision: Long? = null,
        @SerialName("known_at") val knownAt: Instant? = null,
    )
}

private val canonicalNameSchema = semanticMemoryStringSchema(Entity.MAX_ENTITY_NAME_LENGTH, "Primary lookup and display name, not a fact.")

private fun EntityApplicationService.Read<List<EntitySearchHit>>.toSearchToolJson(query: String): JsonObject {
    val revision = snapshot.revision
    if (value.isEmpty()) return entitySearchJson(query, revision, emptyList(), truncatedBySize = false)
    val matches = mutableListOf<JsonObject>()
    var bounded: JsonObject? = null
    for ((index, hit) in value.withIndex()) {
        matches.add(buildJsonObject {
            put("match", hit.match.name.lowercase())
            putJsonObject("entity") {
                put("id", hit.entity.entity.id.value)
                put("canonical_name", hit.entity.canonicalName)
            }
        })
        val candidate = entitySearchJson(query, revision, matches.toList(), truncatedBySize = index + 1 < value.size)
        if (!candidate.fitsToolPreview()) break
        bounded = candidate
    }
    return checkNotNull(bounded) { "A compact Entity match must fit the tool preview" }
}

private fun entitySearchJson(query: String, revision: Long, matches: List<JsonObject>, truncatedBySize: Boolean) = buildJsonObject {
    put("query", query)
    put("revision", revision)
    put("count", matches.size)
    put("matches", JsonArray(matches))
    if (truncatedBySize) put("truncated_by_size", true)
}

private fun Entity.State.toToolJson() = buildJsonObject {
    put("id", entity.id.value)
    put("canonical_name", canonicalName)
    put("aliases", JsonArray(aliases.sorted().map(::JsonPrimitive)))
    put("created_at", createdAt.toString())
    put("created_in_revision", entity.createdInRevision)
    put("from_revision", fromRevision)
}

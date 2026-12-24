package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.EntityApplicationService
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.MemoryRevision
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.tool.AiToolAccessPolicy
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolCallResult
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolContextField
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.ServerToolMetadata
import com.gromozeka.domain.tool.TOOL_CONTEXT_AGENT_DEFINITION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_PROJECT_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_USER_ID
import com.gromozeka.domain.tool.ToolExecutionContext
import com.gromozeka.domain.tool.requireInvocationContext
import com.gromozeka.domain.tool.withContextRequirements
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.springframework.stereotype.Component

const val MEMORY_ENTITY_CREATE_TOOL_NAME = "memory_entity_create"
const val MEMORY_ENTITY_GET_TOOL_NAME = "memory_entity_get"
const val MEMORY_ENTITY_SEARCH_TOOL_NAME = "memory_entity_search"
const val MEMORY_ENTITY_RENAME_TOOL_NAME = "memory_entity_rename"

val semanticMemoryEntityToolNames = setOf(
    MEMORY_ENTITY_CREATE_TOOL_NAME, MEMORY_ENTITY_GET_TOOL_NAME, MEMORY_ENTITY_SEARCH_TOOL_NAME, MEMORY_ENTITY_RENAME_TOOL_NAME,
)

abstract class MemoryEntityToolCallback : AiToolCallback {
    final override val metadata = ServerToolMetadata.withContextRequirements(AiToolContextField.USER, AiToolContextField.PROJECT)
        .copy(accessPolicy = AiToolAccessPolicy.AUTHENTICATED, visibleToMemoryPipeline = false, logInput = false)

    final override fun call(toolInput: String, context: ToolExecutionContext?): String =
        runBlocking { callResult(toolInput, context).renderText() }

    final override suspend fun callResult(toolInput: String, context: ToolExecutionContext?): AiToolCallResult {
        metadata.requireInvocationContext(context)
        val trustedContext = checkNotNull(context)
        val caller = EntityApplicationService.Caller(
            projectId = Project.Id(checkNotNull(trustedContext.getString(TOOL_CONTEXT_PROJECT_ID))),
            actor = MemoryRevision.Actor(
                userId = User.Id(checkNotNull(trustedContext.getString(TOOL_CONTEXT_USER_ID))),
                agentDefinitionId = trustedContext.getString(TOOL_CONTEXT_AGENT_DEFINITION_ID)?.let(AgentDefinition::Id),
            ),
        )
        return AiToolCallResult(structuredContent = invoke(toolInput, caller))
    }

    protected abstract suspend fun invoke(toolInput: String, caller: EntityApplicationService.Caller): JsonObject
}

@Component
class MemoryEntityCreateToolCallback(private val entities: EntityApplicationService) : MemoryEntityToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_CREATE_TOOL_NAME,
        description = "Create an Entity in the selected project's semantic memory and publish its first name version. Search first to reuse the same referent. Names are lookup metadata, not facts. No model call.",
        inputSchema = entitySchema(listOf("canonical_name")) {
            put("canonical_name", canonicalNameSchema)
            putJsonObject("aliases") {
                put("type", "array")
                put("maxItems", Entity.MAX_ENTITY_ALIASES)
                put("uniqueItems", true)
                put("items", stringSchema(Entity.MAX_ENTITY_NAME_LENGTH, "Alternative lookup name."))
            }
        },
    )

    override suspend fun invoke(toolInput: String, caller: EntityApplicationService.Caller): JsonObject {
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
class MemoryEntityRenameToolCallback(private val entities: EntityApplicationService) : MemoryEntityToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_RENAME_TOOL_NAME,
        description = "Rename an Entity in the current revision of the selected project, preserving its ID and name history. The old canonical name is not added as an alias. If the new name was an alias, it becomes the canonical name. An unchanged name does not publish a revision.",
        inputSchema = entitySchema(listOf("entity_id", "canonical_name")) {
            put("entity_id", entityIdSchema)
            put("canonical_name", canonicalNameSchema)
        },
    )

    override suspend fun invoke(toolInput: String, caller: EntityApplicationService.Caller): JsonObject {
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
class MemoryEntityGetToolCallback(private val entities: EntityApplicationService) : MemoryEntityToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_GET_TOOL_NAME,
        description = "Read an Entity by ID in the selected project's semantic memory. Use revision or known_at to read past names, or omit both for the latest snapshot.",
        inputSchema = entitySchema(listOf("entity_id"), snapshot = true) { put("entity_id", entityIdSchema) },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: EntityApplicationService.Caller): JsonObject {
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
class MemoryEntitySearchToolCallback(private val entities: EntityApplicationService) : MemoryEntityToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ENTITY_SEARCH_TOOL_NAME,
        description = "Search Entity names and aliases in one snapshot of the selected project's semantic memory. Matches are lexical, not evidence of identical referents. Use revision or known_at, or omit both for the latest snapshot.",
        inputSchema = entitySchema(listOf("query"), snapshot = true) {
            put("query", stringSchema(Entity.MAX_ENTITY_NAME_LENGTH, "Name or alias search text."))
            putJsonObject("limit") {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", EntityApplicationService.MAX_SEARCH_LIMIT)
                put("default", EntityApplicationService.DEFAULT_SEARCH_LIMIT)
            }
        },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: EntityApplicationService.Caller): JsonObject {
        val input = Json.decodeFromString<Input>(toolInput)
        val result = entities.search(caller, input.query, input.limit, MemorySnapshot.Selection(input.revision, input.knownAt))
        return buildJsonObject {
            put("query", input.query)
            put("revision", result.snapshot.revision)
            put("count", result.value.size)
            putJsonArray("matches") {
                result.value.forEach { hit ->
                    add(buildJsonObject {
                        put("match", hit.match.name.lowercase())
                        put("entity", hit.entity.toToolJson())
                    })
                }
            }
        }
    }

    @Serializable
    private data class Input(
        val query: String,
        val limit: Int = EntityApplicationService.DEFAULT_SEARCH_LIMIT,
        val revision: Long? = null,
        @SerialName("known_at") val knownAt: Instant? = null,
    )
}

private val canonicalNameSchema = stringSchema(Entity.MAX_ENTITY_NAME_LENGTH, "Primary lookup and display name, not a fact.")
private val entityIdSchema = stringSchema(Entity.MAX_ENTITY_ID_LENGTH, "Stable Entity ID returned by memory tools.")

private fun stringSchema(maxLength: Int, description: String) = buildJsonObject {
    put("type", "string")
    put("minLength", 1)
    put("maxLength", maxLength)
    put("description", description)
}

private fun entitySchema(required: List<String>, snapshot: Boolean = false, fields: JsonObjectBuilder.() -> Unit): String =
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

private fun Entity.State.toToolJson() = buildJsonObject {
    put("id", entity.id.value)
    put("canonical_name", canonicalName)
    put("aliases", JsonArray(aliases.sorted().map(::JsonPrimitive)))
    put("created_at", createdAt.toString())
    put("created_in_revision", entity.createdInRevision)
    put("from_revision", fromRevision)
}

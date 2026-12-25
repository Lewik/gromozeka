package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.AssertionApplicationService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.MEMORY_RECORD_ID_MAX_LENGTH
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.memory.semantic.Source
import com.gromozeka.domain.tool.AiToolAnnotations
import com.gromozeka.domain.tool.AiToolDefinition
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.springframework.stereotype.Component

const val MEMORY_ASSERTION_RECORD_TOOL_NAME = "memory_assertion_record"
const val MEMORY_ASSERTION_LIST_TOOL_NAME = "memory_assertion_list"

@Component
class MemoryAssertionRecordToolCallback(private val assertions: AssertionApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ASSERTION_RECORD_TOOL_NAME,
        description = "Record that a Source presents the content of a Frame. Supply original text or a Source ID, an exact quote or UTF-16 offsets, and a Frame ID or a definition and roles filled with existing Entity IDs. New records are published together in one project bank revision. No model call; the server verifies the excerpt, not the truth or external locator.",
        inputSchema = semanticMemoryToolSchema(listOf("source", "anchor", "frame")) {
            put("source", alternatives(referenceSchema("Source"), sourceSchema))
            put("anchor", alternatives(quoteSchema, rangeSchema))
            put("frame", alternatives(referenceSchema("Frame"), frameSchema))
        },
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val result = assertions.record(caller, Json.decodeFromString<RecordingInput>(toolInput).toRecording())
        return buildJsonObject {
            put("status", "recorded")
            put("revision", result.snapshot.revision)
            put("evidence", result.evidence.toToolJson())
        }
    }
}

@Component
class MemoryAssertionListToolCallback(private val assertions: AssertionApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ASSERTION_LIST_TOOL_NAME,
        description = "List Assertions whose Frames use an Entity in any role in the selected project. Results include exact Source quotes, newest first. Use revision or known_at, or omit both for the latest snapshot. No model call.",
        inputSchema = semanticMemoryToolSchema(listOf("entity_id"), snapshot = true) {
            put("entity_id", semanticMemoryEntityIdSchema)
            putJsonObject("limit") {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", AssertionApplicationService.MAX_LIST_LIMIT)
                put("default", AssertionApplicationService.DEFAULT_LIST_LIMIT)
            }
        },
        annotations = AiToolAnnotations(readOnlyHint = true),
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = Json.decodeFromString<ListInput>(toolInput)
        val result = assertions.list(caller, Entity.Id(input.entityId), input.limit, MemorySnapshot.Selection(input.revision, input.knownAt))
        return buildJsonObject {
            put("entity_id", input.entityId)
            put("revision", result.snapshot.revision)
            put("count", result.assertions.size)
            put("assertions", JsonArray(result.assertions.map { it.toToolJson() }))
        }
    }

    @Serializable
    private data class ListInput(
        @SerialName("entity_id") val entityId: String,
        val limit: Int = AssertionApplicationService.DEFAULT_LIST_LIMIT,
        val revision: Long? = null,
        @SerialName("known_at") val knownAt: Instant? = null,
    )
}

@Serializable
private data class RecordingInput(val source: JsonObject, val anchor: JsonObject, val frame: JsonObject) {
    fun toRecording(): AssertionRepository.Recording = AssertionRepository.Recording(
        source = if ("id" in source) {
            AssertionRepository.SourceInput.Existing(Source.Id(Json.decodeFromJsonElement<ReferenceInput>(source).id))
        } else {
            val input = Json.decodeFromJsonElement<NewSourceInput>(source)
            AssertionRepository.SourceInput.New(input.content,
                input.locator?.let { Source.Locator(it.kind, it.externalId) }, input.observedAt)
        },
        anchor = if ("quote" in anchor) {
            AssertionRepository.AnchorInput.Quote(Json.decodeFromJsonElement<QuoteInput>(anchor).quote)
        } else {
            val input = Json.decodeFromJsonElement<RangeInput>(anchor)
            AssertionRepository.AnchorInput.Range(input.startOffset, input.endOffset)
        },
        frame = if ("id" in frame) {
            AssertionRepository.FrameInput.Existing(Frame.Id(Json.decodeFromJsonElement<ReferenceInput>(frame).id))
        } else {
            Json.decodeFromJsonElement<NewFrameInput>(frame).toFrameInput()
        },
    )
}

@Serializable
private data class ReferenceInput(val id: String)

@Serializable
private data class NewSourceInput(
    val content: String,
    val locator: LocatorInput? = null,
    @SerialName("observed_at") val observedAt: Instant? = null,
) {
    @Serializable
    data class LocatorInput(val kind: String, @SerialName("external_id") val externalId: String)
}

@Serializable
private data class QuoteInput(val quote: String)

@Serializable
private data class RangeInput(@SerialName("start_offset") val startOffset: Int, @SerialName("end_offset") val endOffset: Int)

@Serializable
private data class NewFrameInput(val definition: JsonObject, @SerialName("role_values") val roleValues: Map<String, List<String>>) {
    fun toFrameInput(): AssertionRepository.FrameInput.New {
        val input = if ("id" in definition) {
            AssertionRepository.DefinitionInput.Existing(FrameDefinition.Id(Json.decodeFromJsonElement<ReferenceInput>(definition).id))
        } else {
            val schema = Json.decodeFromJsonElement<NewDefinitionInput>(definition)
            val roles = schema.roles.map { (key, description) -> FrameDefinition.Role(FrameDefinition.Role.Id(key), description) }
            AssertionRepository.DefinitionInput.New(schema.name, schema.description, roles.associateBy(FrameDefinition.Role::id))
        }
        return AssertionRepository.FrameInput.New(input, roleValues.map { (role, ids) ->
            FrameDefinition.Role.Id(role) to ids.map(Entity::Id)
        }.toMap())
    }
}

@Serializable
private data class NewDefinitionInput(val name: String, val description: String, val roles: Map<String, String>)

private fun Assertion.Evidence.toToolJson() = buildJsonObject {
    put("quote", quote)
    putJsonObject("assertion") {
        put("id", assertion.id.value)
        put("frame_id", assertion.frameId.value)
        put("created_in_revision", assertion.createdInRevision)
        putJsonObject("source_anchor") {
            put("source_id", assertion.sourceAnchor.sourceId.value)
            put("start_offset", assertion.sourceAnchor.startOffset)
            put("end_offset", assertion.sourceAnchor.endOffset)
        }
    }
    putJsonObject("source") {
        put("id", source.id.value)
        put("created_in_revision", source.createdInRevision)
        source.observedAt?.let { put("observed_at", it.toString()) }
        source.locator?.let { locator -> putJsonObject("locator") {
            put("kind", locator.kind)
            put("external_id", locator.externalId)
        } }
    }
    putJsonObject("frame") {
        put("id", frame.id.value)
        put("definition_id", frame.definitionId.value)
        put("created_in_revision", frame.createdInRevision)
        putJsonObject("role_values") {
            frame.roleValues.forEach { (role, ids) -> put(role.value, JsonArray(ids.map { JsonPrimitive(it.value) })) }
        }
    }
    putJsonObject("definition") {
        put("id", definition.id.value)
        put("name", definition.name)
        put("description", definition.description)
        put("created_in_revision", definition.createdInRevision)
        putJsonObject("roles") { definition.roles.values.forEach { put(it.id.value, it.description) } }
    }
}

private fun objectSchema(vararg required: String, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
    put("type", "object")
    put("additionalProperties", false)
    put("required", JsonArray(required.map(::JsonPrimitive)))
    putJsonObject("properties", fields)
}

private fun alternatives(vararg alternatives: JsonObject) = buildJsonObject {
    put("type", "object")
    put("oneOf", JsonArray(alternatives.toList()))
}

private fun referenceSchema(record: String) = objectSchema("id") {
    put("id", semanticMemoryStringSchema(MEMORY_RECORD_ID_MAX_LENGTH, "Existing $record ID in this project bank."))
}

private val sourceSchema = objectSchema("content") {
    put("content", semanticMemoryStringSchema(Source.MAX_CONTENT_LENGTH, "Original Source text, stored without rewriting."))
    put("locator", objectSchema("kind", "external_id") {
        put("kind", semanticMemoryStringSchema(Source.Locator.MAX_KIND_LENGTH, "Kind of source, such as document."))
        put("external_id", semanticMemoryStringSchema(Source.Locator.MAX_EXTERNAL_ID_LENGTH, "Reference in the original system."))
    })
    putJsonObject("observed_at") {
        put("type", "string")
        put("format", "date-time")
        put("description", "Time of the Source, not when it entered the memory bank.")
    }
}

private val quoteSchema = objectSchema("quote") {
    put("quote", semanticMemoryStringSchema(Source.Anchor.MAX_QUOTE_LENGTH, "Exact excerpt appearing once in the Source."))
}

private val rangeSchema = objectSchema("start_offset", "end_offset") {
    putJsonObject("start_offset") {
        put("type", "integer"); put("minimum", 0); put("description", "Zero-based inclusive UTF-16 offset.")
    }
    putJsonObject("end_offset") {
        put("type", "integer"); put("minimum", 1); put("description", "Zero-based exclusive UTF-16 offset.")
    }
}

private fun rolesSchema(values: JsonObject) = buildJsonObject {
    put("type", "object")
    put("minProperties", 1)
    put("maxProperties", FrameDefinition.MAX_ROLES)
    putJsonObject("propertyNames") { put("pattern", FrameDefinition.NAME_PATTERN) }
    put("additionalProperties", values)
}

private val definitionSchema = objectSchema("name", "description", "roles") {
    putJsonObject("name") { put("type", "string"); put("pattern", FrameDefinition.NAME_PATTERN) }
    put("description", semanticMemoryStringSchema(FrameDefinition.MAX_DESCRIPTION_LENGTH, "Source-independent meaning of the Frame."))
    put("roles", rolesSchema(semanticMemoryStringSchema(FrameDefinition.MAX_DESCRIPTION_LENGTH, "Meaning of this role.")))
}

private val frameSchema = objectSchema("definition", "role_values") {
    put("definition", alternatives(referenceSchema("FrameDefinition"), definitionSchema))
    put("role_values", rolesSchema(buildJsonObject {
        put("type", "array")
        put("minItems", 1)
        put("maxItems", Frame.MAX_ENTITIES_PER_ROLE)
        put("uniqueItems", true)
        put("items", semanticMemoryEntityIdSchema)
    }))
}

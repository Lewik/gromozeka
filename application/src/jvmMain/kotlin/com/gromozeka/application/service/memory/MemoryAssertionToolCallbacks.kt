package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.AssertionApplicationService
import com.gromozeka.application.service.memory.semantic.SemanticMemoryCaller
import com.gromozeka.domain.model.Project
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
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.springframework.stereotype.Component

const val MEMORY_ASSERTION_RECORD_TOOL_NAME = "memory_assertion_record"
const val MEMORY_ASSERTION_CHANGE_TOOL_NAME = "memory_assertion_change"
const val MEMORY_ASSERTION_LIST_TOOL_NAME = "memory_assertion_list"

@Component
class MemoryAssertionRecordToolCallback(private val assertions: AssertionApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ASSERTION_RECORD_TOOL_NAME,
        description = "Record that a Source presents the content of a Frame. Supply original text or a Source ID, an exact quote or UTF-16 offsets, and a Frame ID or a definition and role values. Role values can be Entity IDs, text literals, or integer literals; include at least one Entity. The server verifies the excerpt, not the truth or external locator. It embeds the quote with the configured manual memory model before publishing the Assertion and its search vector together. A duplicate returns its record_type and existing_id without any write.",
        inputSchema = semanticMemoryToolSchema(listOf("source", "anchor", "frame")) { assertionRecordingFields() },
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("recording", "expected source, anchor, and frame objects") {
            decodeFromString<RecordingInput>(toolInput)
        }.toRecording()
        val result = assertions.record(caller, input) { it.requireToolResultFits(caller.projectId) }
        return assertionRecordedJson(result)
    }
}

@Component
class MemoryAssertionChangeToolCallback(private val assertions: AssertionApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ASSERTION_CHANGE_TOOL_NAME,
        description = "Revise or retract one active Assertion by ID in the selected project. Revise creates a replacement from source, anchor, and frame. Retract has no replacement; it can cite an exact Source excerpt. The change takes effect in a new bank revision and does not alter earlier snapshots or other Assertions. Revise embeds the replacement quote before publishing. Retract does not call the model. A duplicate leaves the target active and returns the existing ID.",
        inputSchema = semanticMemoryToolSchema(listOf("assertion_id", "action")) {
            put("assertion_id", semanticMemoryStringSchema(MEMORY_RECORD_ID_MAX_LENGTH, "ID of the Assertion to change, not its Frame."))
            putJsonObject("action") {
                put("type", "string")
                put("enum", JsonArray(listOf(JsonPrimitive("revise"), JsonPrimitive("retract"))))
            }
            put("replacement", objectSchema("source", "anchor", "frame", description = "Required for revise; omit for retract.") {
                assertionRecordingFields()
            })
            put("evidence", objectSchema("source", "anchor", description = "Optional evidence for retract; omit for revise.") {
                assertionExcerptFields()
            })
        },
    )

    override suspend fun invoke(toolInput: String, caller: SemanticMemoryCaller): JsonObject {
        val input = decodeMemoryToolInput("Assertion change", "expected assertion_id, action, and fields for that action") {
            decodeFromString<Input>(toolInput)
        }
        val result = assertions.change(caller, input.toRequest()) { it.requireToolResultFits(caller.projectId) }
        return assertionChangeJson(result)
    }

    @Serializable
    private data class Input(
        @SerialName("assertion_id") val assertionId: String,
        val action: Action,
        val replacement: RecordingInput? = null,
        val evidence: ExcerptInput? = null,
    ) {
        fun toRequest(): AssertionRepository.ChangeRequest {
            val id = Assertion.Id(assertionId)
            return when (action) {
                Action.REVISE -> {
                    if (evidence != null) invalidMemoryToolInput("evidence", "use the replacement's evidence for revise")
                    val recording = replacement ?: invalidMemoryToolInput("replacement", "required for revise")
                    AssertionRepository.ChangeRequest.Revise(id, recording.toRecording())
                }
                Action.RETRACT -> {
                    if (replacement != null) invalidMemoryToolInput("replacement", "not allowed for retract")
                    AssertionRepository.ChangeRequest.Retract(id, evidence?.toExcerpt())
                }
            }
        }
    }

    @Serializable
    private enum class Action {
        @SerialName("revise") REVISE,
        @SerialName("retract") RETRACT,
    }
}

@Component
class MemoryAssertionListToolCallback(private val assertions: AssertionApplicationService) : SemanticMemoryToolCallback() {
    override val definition = AiToolDefinition(
        name = MEMORY_ASSERTION_LIST_TOOL_NAME,
        description = "List active Assertions whose Frames use an Entity in any role in the selected project. Results include exact Source quotes, newest first. Use revision or known_at, or omit both for the latest snapshot. If next_cursor is returned, pass it as cursor with the same entity_id and no snapshot selector. A page may contain fewer records than limit. No model call.",
        inputSchema = semanticMemoryToolSchema(listOf("entity_id"), snapshot = true) {
            put("entity_id", semanticMemoryEntityIdSchema)
            put("cursor", cursorSchema)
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
        val input = decodeMemoryToolInput("list input", "expected an entity_id with optional limit, snapshot selector, or cursor") {
            decodeFromString<ListInput>(toolInput)
        }
        val entityId = Entity.Id(input.entityId)
        val knownAt = input.knownAt?.let { parseMemoryToolInstant("known_at", it) }
        val selection = MemorySnapshot.Selection(input.revision, knownAt)
        val result = assertions.list(caller, entityId, input.limit, selection, input.cursor?.toCursor())
        return assertionPageJson(caller.projectId, entityId, input.limit, result)
    }

    @Serializable
    private data class ListInput(
        @SerialName("entity_id") val entityId: String,
        val limit: Int = AssertionApplicationService.DEFAULT_LIST_LIMIT,
        val revision: Long? = null,
        @SerialName("known_at") val knownAt: String? = null,
        val cursor: CursorInput? = null,
    )

    @Serializable
    private data class CursorInput(
        @SerialName("project_id") val projectId: String,
        @SerialName("entity_id") val entityId: String,
        val revision: Long,
        @SerialName("after_revision") val afterRevision: Long,
        @SerialName("after_assertion_id") val afterAssertionId: String,
    ) {
        fun toCursor() = AssertionApplicationService.Cursor(Project.Id(projectId), Entity.Id(entityId), revision,
            AssertionRepository.Position(afterRevision, Assertion.Id(afterAssertionId)))
    }
}

@Serializable
private data class RecordingInput(val source: JsonObject, val anchor: JsonObject, val frame: JsonObject) {
    fun toRecording(): AssertionRepository.Recording = AssertionRepository.Recording(
        source = source.toSourceInput("source"),
        anchor = anchor.toAnchorInput("anchor"),
        frame = if ("id" in frame) {
            AssertionRepository.FrameInput.Existing(Frame.Id(assertionReferenceId("frame", frame)))
        } else {
            decodeMemoryToolInput("frame", "expected a definition and role_values") {
                decodeFromJsonElement<NewFrameInput>(frame)
            }.toFrameInput()
        },
    )
}

@Serializable
private data class ExcerptInput(val source: JsonObject, val anchor: JsonObject) {
    fun toExcerpt() = AssertionRepository.ExcerptInput(source.toSourceInput("evidence.source"), anchor.toAnchorInput("evidence.anchor"))
}

private fun JsonObject.toSourceInput(field: String): AssertionRepository.SourceInput {
    if ("id" in this) return AssertionRepository.SourceInput.Existing(Source.Id(assertionReferenceId(field, this)))
    val input = decodeMemoryToolInput(field, "expected content with an optional locator and observed_at") {
        decodeFromJsonElement<NewSourceInput>(this@toSourceInput)
    }
    return AssertionRepository.SourceInput.New(input.content, input.locator?.let { Source.Locator(it.kind, it.externalId) },
        input.observedAt?.let { parseMemoryToolInstant("$field.observed_at", it) })
}

private fun JsonObject.toAnchorInput(field: String): AssertionRepository.AnchorInput {
    if ("quote" in this) return AssertionRepository.AnchorInput.Quote(decodeMemoryToolInput(field, "expected a quote string") {
        decodeFromJsonElement<QuoteInput>(this@toAnchorInput).quote
    })
    val input = decodeMemoryToolInput(field, "expected integer start_offset and end_offset") {
        decodeFromJsonElement<RangeInput>(this@toAnchorInput)
    }
    return AssertionRepository.AnchorInput.Range(input.startOffset, input.endOffset)
}

private fun assertionReferenceId(field: String, input: JsonObject): String = decodeMemoryToolInput(field, "expected only an id string") {
    decodeFromJsonElement<ReferenceInput>(input).id
}

@Serializable
private data class ReferenceInput(val id: String)

@Serializable
private data class NewSourceInput(
    val content: String,
    val locator: LocatorInput? = null,
    @SerialName("observed_at") val observedAt: String? = null,
) {
    @Serializable
    data class LocatorInput(val kind: String, @SerialName("external_id") val externalId: String)
}

@Serializable
private data class QuoteInput(val quote: String)

@Serializable
private data class RangeInput(@SerialName("start_offset") val startOffset: Int, @SerialName("end_offset") val endOffset: Int)

@Serializable
private data class NewFrameInput(
    val definition: JsonObject,
    @SerialName("role_values") val roleValues: Map<String, List<JsonElement>>,
) {
    fun toFrameInput(): AssertionRepository.FrameInput.New {
        val input = if ("id" in definition) {
            AssertionRepository.DefinitionInput.Existing(FrameDefinition.Id(assertionReferenceId("frame.definition", definition)))
        } else {
            val schema = decodeMemoryToolInput("frame.definition", "expected name, description, and a map of role descriptions") {
                decodeFromJsonElement<NewDefinitionInput>(definition)
            }
            val roles = schema.roles.map { (key, description) -> FrameDefinition.Role(FrameDefinition.Role.Id(key), description) }
            AssertionRepository.DefinitionInput.New(schema.name, schema.description, roles.associateBy(FrameDefinition.Role::id))
        }
        val roles = roleValues.map { (role, values) -> FrameDefinition.Role.Id(role) to values.map(JsonElement::toFrameRoleValue) }
        return AssertionRepository.FrameInput.New(input, roles.toMap())
    }
}

private fun JsonElement.toFrameRoleValue(): Frame.RoleValue {
    if (this is JsonPrimitive && isString) return Frame.RoleValue.EntityReference(Entity.Id(content))
    if (this is JsonObject && size == 1) {
        this["text"]?.let { value ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: invalidMemoryToolInput("frame.role_values.text", "expected a string")
            return Frame.RoleValue.Text(text)
        }
        this["integer"]?.let { value ->
            val integer = (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBigDecimalOrNull()
            val exact = try { integer?.longValueExact() } catch (_: ArithmeticException) { null }
            return Frame.RoleValue.Integer(exact ?: invalidMemoryToolInput("frame.role_values.integer", "expected a signed 64-bit integer"))
        }
    }
    invalidMemoryToolInput("frame.role_values", "expected an Entity ID string, a text literal, or an integer literal")
}

@Serializable
private data class NewDefinitionInput(val name: String, val description: String, val roles: Map<String, String>)

private fun JsonObjectBuilder.assertionExcerptFields() {
    put("source", alternatives(referenceSchema("Source"), sourceSchema))
    put("anchor", alternatives(quoteSchema, rangeSchema))
}

private fun JsonObjectBuilder.assertionRecordingFields() {
    assertionExcerptFields()
    put("frame", alternatives(referenceSchema("Frame"), frameSchema))
}

private fun objectSchema(vararg required: String, description: String? = null, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
    put("type", "object")
    description?.let { put("description", it) }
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

private val cursorSchema = objectSchema("project_id", "entity_id", "revision", "after_revision", "after_assertion_id",
    description = "Copy next_cursor from the preceding page. Keep the same entity_id; do not specify revision or known_at.",
) {
    put("project_id", semanticMemoryStringSchema(MEMORY_RECORD_ID_MAX_LENGTH, "Project from the preceding page."))
    put("entity_id", semanticMemoryEntityIdSchema)
    putJsonObject("revision") { put("type", "integer"); put("minimum", 1) }
    putJsonObject("after_revision") { put("type", "integer"); put("minimum", 1) }
    put("after_assertion_id", semanticMemoryStringSchema(MEMORY_RECORD_ID_MAX_LENGTH, "Last Assertion from the preceding page."))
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

private val frameRoleValueSchema = buildJsonObject {
    putJsonArray("oneOf") {
        add(semanticMemoryEntityIdSchema)
        add(objectSchema("text", description = "Literal text, not an Entity reference.") {
            put("text", semanticMemoryStringSchema(Frame.RoleValue.Text.MAX_CODE_POINTS, "Text stored as provided."))
        })
        add(objectSchema("integer", description = "Literal signed 64-bit integer.") {
            putJsonObject("integer") {
                put("type", "integer")
            }
        })
    }
}

private val frameSchema = objectSchema("definition", "role_values") {
    put("definition", alternatives(referenceSchema("FrameDefinition"), definitionSchema))
    put("role_values", rolesSchema(buildJsonObject {
        put("type", "array")
        put("minItems", 1)
        put("maxItems", Frame.MAX_VALUES_PER_ROLE)
        put("uniqueItems", true)
        put("items", frameRoleValueSchema)
    }))
}

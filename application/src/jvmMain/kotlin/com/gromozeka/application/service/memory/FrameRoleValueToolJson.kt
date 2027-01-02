package com.gromozeka.application.service.memory

import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.Frame
import kotlinx.serialization.json.*

internal fun JsonElement.toFrameRoleValue(field: String): Frame.RoleValue {
    if (this is JsonPrimitive && isString) return Frame.RoleValue.EntityReference(Entity.Id(content))
    if (this is JsonObject && size == 1) {
        this["text"]?.let { value ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: invalidMemoryToolInput("$field.text", "expected a string")
            return Frame.RoleValue.Text(text)
        }
        this["integer"]?.let { value ->
            val integer = (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBigDecimalOrNull()
            val exact = try { integer?.longValueExact() } catch (_: ArithmeticException) { null }
            return Frame.RoleValue.Integer(exact ?: invalidMemoryToolInput("$field.integer", "expected a signed 64-bit integer"))
        }
    }
    invalidMemoryToolInput(field, "expected an Entity ID string, a text literal, or an integer literal")
}

internal val frameRoleValueSchema = buildJsonObject {
    putJsonArray("oneOf") {
        add(semanticMemoryEntityIdSchema)
        add(semanticMemoryObjectSchema("text", description = "Literal text, not an Entity reference.") {
            put("text", semanticMemoryStringSchema(Frame.RoleValue.Text.MAX_CODE_POINTS, "Text stored as provided."))
        })
        add(semanticMemoryObjectSchema("integer", description = "Literal signed 64-bit integer.") {
            putJsonObject("integer") {
                put("type", "integer")
            }
        })
    }
}

internal fun Frame.RoleValue.toToolJson(): JsonElement = when (this) {
    is Frame.RoleValue.EntityReference -> JsonPrimitive(entityId.value)
    is Frame.RoleValue.Text -> buildJsonObject { put("text", value) }
    is Frame.RoleValue.Integer -> buildJsonObject { put("integer", value) }
}

package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.jvm.JvmInline
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Immutable content; creating a Frame does not say that it is true or identify a Source. */
@Serializable
data class Frame(
    val namespace: MemoryNamespace,
    val id: Id,
    val definitionId: FrameDefinition.Id,
    val roleValues: Map<FrameDefinition.Role.Id, List<RoleValue>>,
    val createdInRevision: Long,
) {
    init {
        require(namespace.value.isNotBlank() && createdInRevision > 0) { "Invalid Frame publication" }
        require(roleValues.size in 1..FrameDefinition.MAX_ROLES) { "Frame needs between 1 and ${FrameDefinition.MAX_ROLES} populated roles" }
        require(roleValues.values.all { it.size in 1..MAX_VALUES_PER_ROLE && it.toSet().size == it.size }) {
            "Each populated Frame role needs between 1 and $MAX_VALUES_PER_ROLE distinct values"
        }
        require(referencedEntityIds.isNotEmpty()) { "Frame must reference at least one Entity" }
    }

    val referencedEntityIds: Set<Entity.Id>
        get() = roleValues.values.asSequence().flatten().filterIsInstance<RoleValue.EntityReference>().map { it.entityId }.toSet()

    fun requireDefinedRoles(definition: FrameDefinition) {
        require(definition.namespace == namespace && definition.id == definitionId && definition.createdInRevision <= createdInRevision) {
            "Frame must use its exact available definition"
        }
        val unknownRoles = roleValues.keys - definition.roles.keys
        require(unknownRoles.isEmpty()) { "Frame uses undefined roles: ${unknownRoles.joinToString { it.value }}" }
    }

    @Serializable
    @JvmInline
    value class Id(val value: String) {
        init { value.requireMemoryRecordId("Frame ID") }
    }

    @Serializable
    sealed interface RoleValue {
        @Serializable
        @SerialName("entity")
        data class EntityReference(val entityId: Entity.Id) : RoleValue

        @Serializable
        @SerialName("text")
        data class Text(val value: String) : RoleValue {
            init {
                value.requireMemoryText("Frame text literal", MAX_CODE_POINTS * 2)
                require(value.count { !it.isLowSurrogate() } <= MAX_CODE_POINTS) {
                    "Frame text literal exceeds $MAX_CODE_POINTS Unicode code points"
                }
            }

            companion object {
                const val MAX_CODE_POINTS = 512
            }
        }

        @Serializable
        @SerialName("integer")
        data class Integer(val value: Long) : RoleValue
    }

    companion object {
        const val MAX_VALUES_PER_ROLE = 32
    }
}

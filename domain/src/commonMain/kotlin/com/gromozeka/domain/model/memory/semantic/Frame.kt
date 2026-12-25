package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

/** Immutable content; creating a Frame does not say that it is true or identify a Source. */
@Serializable
data class Frame(
    val namespace: MemoryNamespace,
    val id: Id,
    val definitionId: FrameDefinition.Id,
    val roleValues: Map<FrameDefinition.Role.Id, List<Entity.Id>>,
    val createdInRevision: Long,
) {
    init {
        require(namespace.value.isNotBlank() && createdInRevision > 0) { "Invalid Frame publication" }
        require(roleValues.size in 1..FrameDefinition.MAX_ROLES) { "Frame needs at least one populated role" }
        require(roleValues.values.all { it.size in 1..MAX_ENTITIES_PER_ROLE && it.toSet().size == it.size }) {
            "Each populated Frame role needs between 1 and $MAX_ENTITIES_PER_ROLE distinct Entities"
        }
    }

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

    companion object {
        const val MAX_ENTITIES_PER_ROLE = 32
    }
}

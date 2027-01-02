package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

/** An immutable, reusable role schema in one memory bank. */
@Serializable
data class FrameDefinition(
    val namespace: MemoryNamespace,
    val id: Id,
    val name: String,
    val description: String,
    val roles: Map<Role.Id, Role>,
    val createdInRevision: Long,
) {
    init {
        require(namespace.value.isNotBlank() && createdInRevision > 0) { "Invalid FrameDefinition publication" }
        requireValidName(name)
        description.requireMemoryText("FrameDefinition description", MAX_DESCRIPTION_LENGTH)
        require(roles.size in 1..MAX_ROLES) { "FrameDefinition needs between 1 and $MAX_ROLES roles" }
        require(roles.all { (id, role) -> id == role.id }) { "FrameDefinition role keys must match their IDs" }
    }

    @Serializable
    @JvmInline
    value class Id(val value: String) {
        init { value.requireMemoryRecordId("FrameDefinition ID") }
    }

    @Serializable
    data class Role(val id: Id, val description: String) {
        init { description.requireMemoryText("FrameDefinition role description", MAX_DESCRIPTION_LENGTH) }

        @Serializable
        @JvmInline
        value class Id(val value: String) {
            init { require(frameNamePattern.matches(value)) { "Frame role ID must be lower snake case (max $MAX_NAME_LENGTH characters)" } }
        }
    }

    companion object {
        const val MAX_NAME_LENGTH = 64
        const val MAX_DESCRIPTION_LENGTH = 512
        const val MAX_ROLES = 32
        const val NAME_PATTERN = "^[a-z][a-z0-9_]{0,63}$"

        fun requireValidName(name: String) {
            require(frameNamePattern.matches(name)) { "FrameDefinition name must be lower snake case (max $MAX_NAME_LENGTH characters)" }
        }
    }
}

private val frameNamePattern = Regex(FrameDefinition.NAME_PATTERN)

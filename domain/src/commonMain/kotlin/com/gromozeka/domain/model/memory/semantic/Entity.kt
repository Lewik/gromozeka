package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.jvm.JvmInline
import kotlin.time.Instant
import kotlinx.serialization.Serializable

/** Stable identity independently of its current lookup names. */
@Serializable
data class Entity(
    val namespace: MemoryNamespace,
    val id: Id,
    val createdInRevision: Long,
) {
    init {
        require(namespace.value.isNotBlank()) { "Entity namespace must not be blank" }
        require(createdInRevision > 0) { "An Entity must be created in a published revision" }
    }

    @Serializable
    @JvmInline
    value class Id(val value: String) {
        init {
            require(value.isNotBlank() && value == value.trim() && '\u0000' !in value) { "Invalid Entity id" }
            require(value.length <= MAX_ENTITY_ID_LENGTH) { "Entity id is too long" }
        }
    }

    /** Lookup and display metadata, not assertions about the referent. */
    @Serializable
    data class Version(
        val namespace: MemoryNamespace,
        val entityId: Id,
        val canonicalName: String,
        val aliases: Set<String>,
        val fromRevision: Long,
        val toRevision: Long? = null,
    ) {
        init {
            require(namespace.value.isNotBlank()) { "Entity version namespace must not be blank" }
            require(fromRevision > 0 && (toRevision == null || toRevision > fromRevision)) {
                "Entity version must have a nonempty visibility interval"
            }
            requireValidNames(canonicalName, aliases)
        }
    }

    /** State visible at a selected revision. It does not expose a later replacement. */
    data class State(
        val entity: Entity,
        val canonicalName: String,
        val aliases: Set<String>,
        val fromRevision: Long,
        val createdAt: Instant,
    ) {
        init {
            require(fromRevision >= entity.createdInRevision) { "Names cannot precede Entity creation" }
            requireValidNames(canonicalName, aliases)
        }
    }

    companion object {
        const val MAX_ENTITY_ID_LENGTH = 256
        const val MAX_ENTITY_NAME_LENGTH = 512
        const val MAX_ENTITY_ALIASES = 64

        fun requireValidName(value: String, subject: String = "canonical name") {
            require(value.isNotBlank() && '\u0000' !in value) { "Invalid Entity $subject" }
            require(value == value.trim() && value == value.replace(lookupWhitespace, " ")) {
                "Entity $subject must use single spaces without surrounding whitespace"
            }
            require(value.length <= MAX_ENTITY_NAME_LENGTH) { "Entity $subject is too long" }
        }

        fun requireValidNames(canonicalName: String, aliases: Set<String>) {
            requireValidName(canonicalName)
            require(aliases.size <= MAX_ENTITY_ALIASES) { "Entity has too many aliases" }
            aliases.forEach { requireValidName(it, "alias") }
            val keys = aliases.map(String::entityNameKey)
            require(keys.distinct().size == keys.size) { "Entity aliases must be unique ignoring case" }
            require(canonicalName.entityNameKey() !in keys) { "Entity aliases must not repeat its canonical name" }
        }
    }
}

private val lookupWhitespace = Regex("\\s+")

fun String.normalizeEntityLookupWhitespace(): String = trim().replace(lookupWhitespace, " ")

fun String.entityNameKey(): String = normalizeEntityLookupWhitespace().lowercase()

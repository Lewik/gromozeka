package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace

interface EntityRepository {
    /** @throws DuplicateMemoryRecordException if the canonical name is occupied in this bank. */
    suspend fun create(
        namespace: MemoryNamespace,
        id: Entity.Id,
        canonicalName: String,
        aliases: Set<String>,
        actor: MemoryRevision.Actor,
    ): WriteResult

    /** @throws DuplicateMemoryRecordException if another Entity uses the new canonical name. */
    suspend fun rename(
        namespace: MemoryNamespace,
        id: Entity.Id,
        canonicalName: String,
        actor: MemoryRevision.Actor,
    ): WriteResult

    suspend fun find(snapshot: MemorySnapshot, id: Entity.Id): Entity.State?

    suspend fun search(snapshot: MemorySnapshot, query: String, limit: Int): List<EntitySearchHit>

    data class WriteResult(val snapshot: MemorySnapshot, val entity: Entity.State, val changed: Boolean)
}

data class EntitySearchHit(val entity: Entity.State, val match: Match) {
    enum class Match {
        EXACT_CANONICAL_NAME,
        EXACT_ALIAS,
        PREFIX,
        SUBSTRING,
    }
}

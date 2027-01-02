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
        frameEmbedder: FrameSearchRepository.Embedder,
    ): WriteResult

    /** Select the bank snapshot and read the Entity from that same database view. */
    suspend fun find(namespace: MemoryNamespace, selection: MemorySnapshot.Selection, id: Entity.Id): FindResult

    /** Match a normalized name key exactly on one bank snapshot. */
    suspend fun search(namespace: MemoryNamespace, selection: MemorySnapshot.Selection, nameKey: String, limit: Int): SearchResult

    data class FindResult(val snapshot: MemorySnapshot, val entity: Entity.State?)
    data class SearchResult(val snapshot: MemorySnapshot, val matches: List<EntitySearchHit>)
    data class WriteResult(
        val snapshot: MemorySnapshot,
        val entity: Entity.State,
        val changed: Boolean,
        val warning: MemoryWriteWarning? = null,
    )
}

data class EntitySearchHit(val entityId: Entity.Id, val canonicalName: String, val match: Match) {
    enum class Match { EXACT_CANONICAL_NAME, EXACT_ALIAS }
}

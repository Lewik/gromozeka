package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntityRepository
import com.gromozeka.domain.model.memory.semantic.EntitySearchHit
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.memory.semantic.normalizeEntityLookupWhitespace
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.shared.uuid.uuid7
import org.springframework.stereotype.Service

@Service
class EntityApplicationService(
    private val entities: EntityRepository,
    private val revisions: MemoryRevisionService,
    private val projects: ProjectAccessService,
) {
    data class Read<T>(val snapshot: MemorySnapshot, val value: T)

    suspend fun create(caller: SemanticMemoryCaller, canonicalName: String, aliases: List<String>): EntityRepository.WriteResult {
        val namespace = caller.bank(projects, ProjectPermission.WRITE)
        require(aliases.size <= Entity.MAX_ENTITY_ALIASES) {
            "Entity can have at most ${Entity.MAX_ENTITY_ALIASES} aliases"
        }
        val names = aliases.toSet()
        require(names.size == aliases.size) { "Entity aliases must not contain duplicates" }
        Entity.requireValidNames(canonicalName, names)
        return entities.create(namespace, Entity.Id("entity:${uuid7()}"), canonicalName, names, caller.actor)
    }

    suspend fun rename(caller: SemanticMemoryCaller, id: Entity.Id, canonicalName: String): EntityRepository.WriteResult {
        val namespace = caller.bank(projects, ProjectPermission.WRITE)
        Entity.requireValidName(canonicalName)
        return entities.rename(namespace, id, canonicalName, caller.actor)
    }

    suspend fun find(caller: SemanticMemoryCaller, id: Entity.Id, selection: MemorySnapshot.Selection): Read<Entity.State?> {
        val snapshot = revisions.snapshot(caller.bank(projects, ProjectPermission.READ), selection)
        return Read(snapshot, entities.find(snapshot, id))
    }

    suspend fun search(
        caller: SemanticMemoryCaller,
        query: String,
        limit: Int,
        selection: MemorySnapshot.Selection,
    ): Read<List<EntitySearchHit>> {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        require(query.length <= Entity.MAX_ENTITY_NAME_LENGTH) { "Entity search query is too long" }
        require(limit in 1..MAX_SEARCH_LIMIT) { "Entity search limit must be between 1 and $MAX_SEARCH_LIMIT" }
        val normalizedQuery = query.normalizeEntityLookupWhitespace()
        require(normalizedQuery.isNotEmpty()) { "Entity search query must not be blank" }
        val snapshot = revisions.snapshot(namespace, selection)
        return Read(snapshot, entities.search(snapshot, normalizedQuery, limit))
    }

    companion object {
        const val DEFAULT_SEARCH_LIMIT = 20
        const val MAX_SEARCH_LIMIT = 100
    }
}

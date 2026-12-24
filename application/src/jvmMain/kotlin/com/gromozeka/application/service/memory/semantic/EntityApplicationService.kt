package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntityRepository
import com.gromozeka.domain.model.memory.semantic.EntitySearchHit
import com.gromozeka.domain.model.memory.semantic.MemoryRevision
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
    data class Caller(val projectId: Project.Id, val actor: MemoryRevision.Actor)

    data class Read<T>(val snapshot: MemorySnapshot, val value: T)

    suspend fun create(caller: Caller, canonicalName: String, aliases: List<String>): EntityRepository.WriteResult {
        val namespace = authorize(caller, ProjectPermission.WRITE)
        require(aliases.size <= Entity.MAX_ENTITY_ALIASES) { "Entity has too many aliases" }
        val names = aliases.toSet()
        require(names.size == aliases.size) { "Entity aliases must not contain duplicates" }
        Entity.requireValidNames(canonicalName, names)
        return entities.create(namespace, Entity.Id("entity:${uuid7()}"), canonicalName, names, caller.actor)
    }

    suspend fun rename(caller: Caller, id: Entity.Id, canonicalName: String): EntityRepository.WriteResult {
        val namespace = authorize(caller, ProjectPermission.WRITE)
        Entity.requireValidName(canonicalName)
        return entities.rename(namespace, id, canonicalName, caller.actor)
    }

    suspend fun find(caller: Caller, id: Entity.Id, selection: MemorySnapshot.Selection): Read<Entity.State?> {
        val snapshot = revisions.snapshot(authorize(caller, ProjectPermission.READ), selection)
        return Read(snapshot, entities.find(snapshot, id))
    }

    suspend fun search(
        caller: Caller,
        query: String,
        limit: Int,
        selection: MemorySnapshot.Selection,
    ): Read<List<EntitySearchHit>> {
        val namespace = authorize(caller, ProjectPermission.READ)
        require(query.length <= Entity.MAX_ENTITY_NAME_LENGTH) { "Entity search query is too long" }
        require(limit in 1..MAX_SEARCH_LIMIT) { "Entity search limit must be between 1 and $MAX_SEARCH_LIMIT" }
        val normalizedQuery = query.normalizeEntityLookupWhitespace()
        require(normalizedQuery.isNotEmpty()) { "Entity search query must not be blank" }
        val snapshot = revisions.snapshot(namespace, selection)
        return Read(snapshot, entities.search(snapshot, normalizedQuery, limit))
    }

    private suspend fun authorize(caller: Caller, permission: ProjectPermission): MemoryNamespace {
        projects.requirePermission(caller.actor.userId, caller.projectId, permission)
        return MemoryNamespace.forProject(caller.projectId)
    }

    companion object {
        const val DEFAULT_SEARCH_LIMIT = 20
        const val MAX_SEARCH_LIMIT = 100
    }
}

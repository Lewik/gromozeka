package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.service.ProjectAccessService
import org.springframework.stereotype.Service

@Service
class AssertionApplicationService(
    private val assertions: AssertionRepository,
    private val revisions: MemoryRevisionService,
    private val projects: ProjectAccessService,
) {
    suspend fun record(caller: SemanticMemoryCaller, recording: AssertionRepository.Recording): AssertionRepository.WriteResult =
        assertions.record(caller.bank(projects, ProjectPermission.WRITE), recording, caller.actor)

    suspend fun list(caller: SemanticMemoryCaller, entityId: Entity.Id, limit: Int, selection: MemorySnapshot.Selection): Read {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        require(limit in 1..MAX_LIST_LIMIT) { "Assertion list limit must be between 1 and $MAX_LIST_LIMIT" }
        val snapshot = revisions.snapshot(namespace, selection)
        return Read(snapshot, assertions.list(snapshot, entityId, limit))
    }

    data class Read(val snapshot: MemorySnapshot, val assertions: List<Assertion.Evidence>)

    companion object {
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 50
    }
}

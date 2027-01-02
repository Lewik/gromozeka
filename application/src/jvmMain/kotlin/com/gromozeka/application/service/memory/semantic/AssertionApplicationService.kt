package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.service.ProjectAccessService
import org.springframework.stereotype.Service

@Service
class AssertionApplicationService(
    private val assertions: AssertionRepository,
    private val projects: ProjectAccessService,
    private val quotes: AssertionSearchRepository.QuoteEmbedder,
    private val frames: FrameSearchRepository.Embedder,
) {
    suspend fun record(
        caller: SemanticMemoryCaller,
        recording: AssertionRepository.Recording,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ): AssertionRepository.WriteResult =
        assertions.record(caller.bank(projects, ProjectPermission.WRITE), recording, caller.actor, quotes, frames, validateEvidence)

    suspend fun change(
        caller: SemanticMemoryCaller,
        request: AssertionRepository.ChangeRequest,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ): AssertionRepository.ChangeResult =
        assertions.change(caller.bank(projects, ProjectPermission.WRITE), request, caller.actor, quotes, frames, validateEvidence)

    suspend fun list(
        caller: SemanticMemoryCaller,
        entityId: Entity.Id,
        limit: Int,
        selection: MemorySnapshot.Selection,
        cursor: Cursor?,
    ): AssertionRepository.ListResult {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        require(limit in 1..MAX_LIST_LIMIT) { "Assertion list limit must be between 1 and $MAX_LIST_LIMIT" }
        val selected = if (cursor == null) selection else {
            require(cursor.projectId == caller.projectId && cursor.entityId == entityId) { "Cursor belongs to a different project or Entity" }
            require(selection.revision == null && selection.knownAt == null) { "Use cursor without revision or known_at" }
            MemorySnapshot.Selection(revision = cursor.revision)
        }
        return assertions.list(namespace, selected, entityId, limit + 1, cursor?.after)
    }

    data class Cursor(
        val projectId: Project.Id,
        val entityId: Entity.Id,
        val revision: Long,
        val after: AssertionRepository.Position,
    ) {
        init { require(revision >= after.revision) { "Cursor position is newer than its snapshot" } }
    }

    companion object {
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 50
    }
}

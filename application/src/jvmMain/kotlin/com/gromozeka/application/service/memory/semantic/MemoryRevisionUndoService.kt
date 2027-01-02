package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemoryRevisionUndoRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.service.ProjectAccessService
import org.springframework.stereotype.Service

@Service
class MemoryRevisionUndoService(
    private val revisions: MemoryRevisionUndoRepository,
    private val projects: ProjectAccessService,
    private val quotes: AssertionSearchRepository.QuoteEmbedder,
    private val frames: FrameSearchRepository.Embedder,
) {
    suspend fun undo(caller: SemanticMemoryCaller, expectedRevision: Long) =
        revisions.undo(MemorySnapshot(caller.bank(projects, ProjectPermission.WRITE), expectedRevision), caller.actor, quotes, frames)
}

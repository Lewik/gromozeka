package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.service.ProjectAccessService
import org.springframework.stereotype.Service

@Service
class FrameReadApplicationService(
    private val frames: FrameReadRepository,
    private val projects: ProjectAccessService,
) {
    suspend fun search(
        caller: SemanticMemoryCaller,
        exact: FrameReadRepository.Exact?,
        selection: MemorySnapshot.Selection,
        limit: Int,
        cursor: Cursor?,
    ): SearchPage {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        require(limit in 1..MAX_SEARCH_LIMIT) { "Frame search limit must be between 1 and $MAX_SEARCH_LIMIT" }
        val (query, selected) = if (cursor == null) {
            requireNotNull(exact) { "Specify exact or a continuation cursor" } to selection
        } else {
            require(exact == null && selection == MemorySnapshot.Selection()) { "Use cursor without exact, revision or known_at" }
            require(cursor.projectId == caller.projectId) { "Cursor belongs to a different project" }
            cursor.exact to MemorySnapshot.Selection(revision = cursor.revision)
        }
        return SearchPage(query, frames.searchFrames(namespace, selected, query, limit + 1, cursor?.afterFrameId))
    }

    suspend fun searchDefinitions(
        caller: SemanticMemoryCaller,
        selection: MemorySnapshot.Selection,
        name: String,
        limit: Int,
    ): FrameReadRepository.DefinitionSearchResult {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        FrameDefinition.requireValidName(name)
        require(limit in 1..MAX_SEARCH_LIMIT) { "Frame definition search limit must be between 1 and $MAX_SEARCH_LIMIT" }
        return frames.searchDefinitions(namespace, selection, name, limit + 1)
    }

    suspend fun get(
        caller: SemanticMemoryCaller,
        selection: MemorySnapshot.Selection,
        ids: List<Frame.Id>,
        includeQuotes: Boolean,
    ): FrameReadRepository.Result {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        require(ids.size in 1..MAX_GET_IDS && ids.distinct().size == ids.size) { "Supply 1 to $MAX_GET_IDS distinct Frame IDs" }
        return frames.getFrames(namespace, selection, ids, includeQuotes)
    }

    data class Cursor(
        val projectId: Project.Id,
        val exact: FrameReadRepository.Exact,
        val revision: Long,
        val afterFrameId: Frame.Id,
    ) {
        init { require(revision > 0) { "Frame search cursor must point to a published revision" } }
    }

    data class SearchPage(val exact: FrameReadRepository.Exact, val result: FrameReadRepository.Result)

    companion object {
        const val DEFAULT_SEARCH_LIMIT = 20
        const val MAX_SEARCH_LIMIT = 50
        const val MAX_GET_IDS = 10
    }
}

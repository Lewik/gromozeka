package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace

interface FrameReadRepository {
    /** A Frame is visible when at least one of its Assertions is active on the selected snapshot. */
    suspend fun searchFrames(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        exact: Exact,
        limit: Int,
        after: Frame.Id?,
    ): Result

    /** The same visibility rule as search. Read the requested IDs in input order, omitting unavailable IDs. */
    suspend fun getFrames(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        ids: List<Frame.Id>,
        includeQuotes: Boolean,
    ): Result

    /** Exact schema name, oldest first. Includes definitions that have no active Frames. */
    suspend fun searchDefinitions(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        name: String,
        limit: Int,
    ): DefinitionSearchResult

    data class DefinitionSearchResult(val snapshot: MemorySnapshot, val definitions: List<FrameDefinition>)

    data class Exact(
        val definitionId: FrameDefinition.Id? = null,
        val filters: List<RoleFilter> = emptyList(),
    ) {
        init {
            require(definitionId != null || filters.isNotEmpty()) { "Specify a Frame definition or a role value to search" }
            require(filters.size <= MAX_FILTERS) { "Use at most $MAX_FILTERS role filters" }
        }
    }

    /** A null role ID matches this value in any role. */
    data class RoleFilter(val value: Frame.RoleValue, val roleId: FrameDefinition.Role.Id? = null)

    data class Result(val snapshot: MemorySnapshot, val frames: List<Entry>)

    data class Entry(val frame: Frame, val definition: FrameDefinition, val quotes: QuoteSample? = null) {
        init { frame.requireDefinedRoles(definition) }
    }

    data class QuoteSample(val evidence: List<Assertion.Evidence>, val hasMore: Boolean) {
        init { require(evidence.size in 1..MAX_QUOTES_PER_FRAME) { "Invalid Frame quote sample size" } }
    }

    companion object {
        const val MAX_FILTERS = 4
        const val MAX_QUOTES_PER_FRAME = 3
    }
}

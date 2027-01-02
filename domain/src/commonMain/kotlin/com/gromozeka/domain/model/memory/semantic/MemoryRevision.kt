package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.time.Instant
import kotlinx.serialization.Serializable

/** [recordedAt] is the server-assigned recording timestamp, not the database commit time. */
@Serializable
data class MemoryRevision(
    val namespace: MemoryNamespace,
    val number: Long,
    val recordedAt: Instant,
    val actorUserId: User.Id,
    val agentDefinitionId: AgentDefinition.Id? = null,
) {
    init {
        require(namespace.value.isNotBlank() && number > 0) { "Invalid published memory revision" }
        require(actorUserId.value.isNotBlank() && agentDefinitionId?.value?.isBlank() != true) {
            "A memory publication needs a valid actor"
        }
    }

    data class Actor(val userId: User.Id, val agentDefinitionId: AgentDefinition.Id? = null)

    data class UndoResult(
        val undoneRevision: Long,
        val snapshot: MemorySnapshot,
        val warning: MemoryWriteWarning? = null,
    )
}

/** A fixed read point within one bank. Revision zero denotes the empty bank. */
@Serializable
data class MemorySnapshot(val namespace: MemoryNamespace, val revision: Long) {
    init {
        require(namespace.value.isNotBlank() && revision >= 0) { "Invalid memory snapshot" }
    }

    data class Selection(val revision: Long? = null, val knownAt: Instant? = null) {
        init {
            require(revision == null || revision >= 0) { "Memory revision must not be negative" }
            require(revision == null || knownAt == null) { "Use either revision or known_at, not both" }
        }

        inline fun resolve(namespace: MemoryNamespace, findRevision: () -> MemoryRevision?): MemorySnapshot {
            if (revision == 0L) return MemorySnapshot(namespace, 0)
            val selected = findRevision()
            require(revision == null || selected != null) { "Memory revision does not exist in this bank" }
            return MemorySnapshot(namespace, selected?.number ?: 0)
        }
    }
}

fun interface MemoryRevisionUndoRepository {
    /** Permanently remove the latest live revision if it matches [expected]. Reindex any reopened Assertion atomically. */
    suspend fun undo(
        expected: MemorySnapshot,
        actor: MemoryRevision.Actor,
        quoteEmbedder: AssertionSearchRepository.QuoteEmbedder,
        frameEmbedder: FrameSearchRepository.Embedder,
    ): MemoryRevision.UndoResult
}

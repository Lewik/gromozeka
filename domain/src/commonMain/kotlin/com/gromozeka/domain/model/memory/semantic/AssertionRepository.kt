package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.time.Instant

interface AssertionRepository {
    /** Validate, embed the quote outside a transaction, then publish both or reject [DuplicateMemoryRecordException]. */
    suspend fun record(
        namespace: MemoryNamespace,
        recording: Recording,
        actor: MemoryRevision.Actor,
        quoteEmbedder: AssertionSearchRepository.QuoteEmbedder,
        frameEmbedder: FrameSearchRepository.Embedder,
        validateEvidence: (Assertion.Evidence) -> Unit = {},
    ): WriteResult

    /**
     * Replace or retract an active Assertion. A repeated retraction returns its original change.
     * Only a replacement requires a new embedding. A duplicate leaves the target active.
     */
    suspend fun change(
        namespace: MemoryNamespace,
        request: ChangeRequest,
        actor: MemoryRevision.Actor,
        quoteEmbedder: AssertionSearchRepository.QuoteEmbedder,
        frameEmbedder: FrameSearchRepository.Embedder,
        validateEvidence: (Assertion.Evidence) -> Unit = {},
    ): ChangeResult

    /** Active Assertions for this Entity on one selected snapshot, newest first. [after] is exclusive. */
    suspend fun list(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        entityId: Entity.Id,
        limit: Int,
        after: Position? = null,
    ): ListResult

    data class ListResult(val snapshot: MemorySnapshot, val assertions: List<Assertion.Evidence>)

    data class Position(val revision: Long, val assertionId: Assertion.Id) {
        init { require(revision > 0) { "Assertion cursor position needs a published revision" } }
    }

    sealed interface ChangeRequest {
        val targetAssertionId: Assertion.Id

        data class Revise(override val targetAssertionId: Assertion.Id, val replacement: Recording) : ChangeRequest
        data class Retract(override val targetAssertionId: Assertion.Id, val evidence: ExcerptInput? = null) : ChangeRequest
    }

    data class ExcerptInput(val source: SourceInput, val anchor: AnchorInput)

    data class Recording(val source: SourceInput, val anchor: AnchorInput, val frame: FrameInput)

    sealed interface SourceInput {
        data class Existing(val id: Source.Id) : SourceInput
        data class New(val content: String, val locator: Source.Locator?, val observedAt: Instant?) : SourceInput
    }

    sealed interface AnchorInput {
        data class Quote(val text: String) : AnchorInput
        data class Range(val startOffset: Int, val endOffset: Int) : AnchorInput
    }

    sealed interface FrameInput {
        data class Existing(val id: Frame.Id) : FrameInput
        data class New(
            val definition: DefinitionInput,
            val roleValues: Map<FrameDefinition.Role.Id, List<Frame.RoleValue>>,
        ) : FrameInput
    }

    sealed interface DefinitionInput {
        data class Existing(val id: FrameDefinition.Id) : DefinitionInput
        data class New(val name: String, val description: String, val roles: Map<FrameDefinition.Role.Id, FrameDefinition.Role>) : DefinitionInput
    }

    data class WriteResult(val snapshot: MemorySnapshot, val evidence: Assertion.Evidence)
    data class ChangeResult(val change: Assertion.Change, val applied: Boolean) {
        init { require(applied || change.replacementAssertionId == null) { "Only a retraction can be reported as already applied" } }
    }
}

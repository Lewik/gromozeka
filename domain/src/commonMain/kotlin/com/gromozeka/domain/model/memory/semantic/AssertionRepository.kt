package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.time.Instant

interface AssertionRepository {
    /** Resolve at the current bank head, validate the prepared evidence, then publish it in one revision. */
    suspend fun record(
        namespace: MemoryNamespace,
        recording: Recording,
        actor: MemoryRevision.Actor,
        validateEvidence: (Assertion.Evidence) -> Unit = {},
    ): WriteResult

    /** Assertions whose Frames use this Entity, ordered by descending revision and ID. [after] is exclusive. */
    suspend fun list(
        snapshot: MemorySnapshot,
        entityId: Entity.Id,
        limit: Int,
        after: Position? = null,
    ): List<Assertion.Evidence>

    data class Position(val revision: Long, val assertionId: Assertion.Id) {
        init { require(revision > 0) { "Assertion cursor position needs a published revision" } }
    }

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
        data class New(val definition: DefinitionInput, val roleValues: Map<FrameDefinition.Role.Id, List<Entity.Id>>) : FrameInput
    }

    sealed interface DefinitionInput {
        data class Existing(val id: FrameDefinition.Id) : DefinitionInput
        data class New(val name: String, val description: String, val roles: Map<FrameDefinition.Role.Id, FrameDefinition.Role>) : DefinitionInput
    }

    data class WriteResult(val snapshot: MemorySnapshot, val evidence: Assertion.Evidence)
}

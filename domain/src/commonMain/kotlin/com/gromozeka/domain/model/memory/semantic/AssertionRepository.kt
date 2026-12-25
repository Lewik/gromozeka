package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.time.Instant

interface AssertionRepository {
    /** Resolve references at the current bank head and publish the Assertion and any new records in one revision. */
    suspend fun record(namespace: MemoryNamespace, recording: Recording, actor: MemoryRevision.Actor): WriteResult

    /** Assertions whose Frames directly reference this Entity in any role, newest publication first. */
    suspend fun list(snapshot: MemorySnapshot, entityId: Entity.Id, limit: Int): List<Assertion.Evidence>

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

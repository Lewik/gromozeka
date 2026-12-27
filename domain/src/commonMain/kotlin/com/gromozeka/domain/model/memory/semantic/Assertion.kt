package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

/** A Source presents the content of a Frame; this is not a judgment of truth. */
@Serializable
data class Assertion(
    val namespace: MemoryNamespace,
    val id: Id,
    val frameId: Frame.Id,
    val sourceAnchor: Source.Anchor,
    val createdInRevision: Long,
) {
    init { require(namespace.value.isNotBlank() && createdInRevision > 0) { "Invalid Assertion publication" } }

    @Serializable
    @JvmInline
    value class Id(val value: String) {
        init { value.requireMemoryRecordId("Assertion ID") }
    }

    /** Ends consideration of the target in this revision, without deleting its evidence. */
    @Serializable
    data class Change(
        val namespace: MemoryNamespace,
        val targetAssertionId: Id,
        val createdInRevision: Long,
        val replacementAssertionId: Id? = null,
        val sourceAnchor: Source.Anchor? = null,
    ) {
        init {
            require(namespace.value.isNotBlank() && createdInRevision > 0) { "Invalid Assertion change publication" }
            require(replacementAssertionId != targetAssertionId) { "An Assertion cannot replace itself" }
            require(replacementAssertionId == null || sourceAnchor == null) { "A correction uses the replacement's evidence" }
        }
    }

    data class Evidence(
        val assertion: Assertion,
        val frame: Frame,
        val definition: FrameDefinition,
        val source: Source.Metadata,
        val quote: String,
    ) {
        init {
            require(frame.namespace == assertion.namespace && source.namespace == assertion.namespace) { "Assertion crosses memory banks" }
            require(frame.id == assertion.frameId) { "Assertion evidence must use the recorded Frame" }
            require(maxOf(frame.createdInRevision, source.createdInRevision) <= assertion.createdInRevision) {
                "Assertion evidence cannot come from a future revision"
            }
            frame.requireDefinedRoles(definition)
            val anchor = assertion.sourceAnchor
            require(source.id == anchor.sourceId) { "Anchor belongs to a different Source" }
            require(quote.length == anchor.endOffset - anchor.startOffset && quote.isNotBlank()) {
                "Source quote must match its UTF-16 range"
            }
        }
    }
}

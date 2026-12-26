package com.gromozeka.domain.model.memory.semantic

/** The bank rejected the write without publishing a revision. */
class DuplicateMemoryRecordException(
    val snapshot: MemorySnapshot,
    val recordType: RecordType,
    val existingId: String,
) : RuntimeException("Memory record already exists") {
    enum class RecordType { ENTITY, SOURCE, FRAME_DEFINITION, FRAME, ASSERTION }
}

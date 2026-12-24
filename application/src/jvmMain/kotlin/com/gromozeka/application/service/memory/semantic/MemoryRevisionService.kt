package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.MemoryRevisionRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import org.springframework.stereotype.Service

@Service
class MemoryRevisionService(private val revisions: MemoryRevisionRepository) {
    suspend fun snapshot(namespace: MemoryNamespace, selection: MemorySnapshot.Selection): MemorySnapshot {
        if (selection.revision == 0L) return MemorySnapshot(namespace, revision = 0)
        val selected = revisions.findRevision(namespace, selection)
        require(selection.revision == null || selected != null) { "Memory revision does not exist in this bank" }
        return MemorySnapshot(namespace, selected?.number ?: 0)
    }
}

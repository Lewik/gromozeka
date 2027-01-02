package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.service.ProjectAccessService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(name = ["gromozeka.runtime.server.enabled"], havingValue = "true", matchIfMissing = true)
class AssertionSearchApplicationService(
    private val repository: AssertionSearchRepository,
    private val projects: ProjectAccessService,
    private val embeddings: ManualMemoryEmbeddingService,
) {
    val available: Boolean get() = embeddings.available

    suspend fun search(caller: SemanticMemoryCaller, query: String): AssertionSearchRepository.Result {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        require(query.isNotBlank() && query.length <= MAX_QUERY_LENGTH) { "Invalid Assertion search query length" }
        val runtime = embeddings.requireRuntime()
        val vector = embeddings.embed(runtime, listOf(query.trim())).single()
        return repository.searchAssertions(namespace, runtime.model, vector)
    }

    suspend fun reindex(caller: SemanticMemoryCaller): AssertionSearchRepository.ReindexResult {
        val namespace = caller.bank(projects, ProjectPermission.WRITE)
        val runtime = embeddings.requireRuntime()
        val batch = repository.prepareReindexBatch(namespace, runtime.model)
        val vectors = if (batch.excerpts.isEmpty()) {
            embeddings.requireCurrent(runtime)
            emptyList()
        } else embeddings.embedQuotes(runtime, batch.excerpts.map { it.quote })
        return repository.publishReindexBatch(batch, vectors)
    }

    companion object {
        const val MAX_QUERY_LENGTH = 1024
    }
}

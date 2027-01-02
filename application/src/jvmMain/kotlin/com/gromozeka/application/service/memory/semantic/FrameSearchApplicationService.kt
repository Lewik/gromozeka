package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemoryEmbedding
import com.gromozeka.domain.service.ProjectAccessService
import org.springframework.stereotype.Service

@Service
class FrameSearchApplicationService(
    private val repository: FrameSearchRepository,
    private val projects: ProjectAccessService,
    private val embeddings: ManualMemoryEmbeddingService,
) {
    suspend fun enrich(caller: SemanticMemoryCaller, context: String, limit: Int): FrameSearchRepository.Result =
        search(caller, context, limit, repository::searchFrameContext)

    suspend fun searchDefinitions(caller: SemanticMemoryCaller, context: String, limit: Int): FrameSearchRepository.DefinitionSearchResult =
        search(caller, context, limit, repository::searchFrameDefinitionContext)

    private suspend fun <T> search(
        caller: SemanticMemoryCaller,
        context: String,
        limit: Int,
        lookup: suspend (MemoryNamespace, MemoryEmbedding, Int) -> T,
    ): T {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        require(context.isNotBlank() && context.length <= MAX_CONTEXT_LENGTH) { "Supply a nonempty context fragment of up to $MAX_CONTEXT_LENGTH characters" }
        require(limit in 1..FrameSearchRepository.CANDIDATE_LIMIT) {
            "Context search limit must be between 1 and ${FrameSearchRepository.CANDIDATE_LIMIT}"
        }
        val runtime = embeddings.requireRuntime()
        val vector = embeddings.embed(runtime, listOf(context)).single()
        return lookup(namespace, MemoryEmbedding(runtime.model, vector), limit)
    }

    suspend fun reindex(caller: SemanticMemoryCaller): FrameSearchRepository.ReindexResult {
        val namespace = caller.bank(projects, ProjectPermission.WRITE)
        val runtime = embeddings.requireRuntime()
        val batch = repository.prepareFrameReindexBatch(namespace, runtime.model)
        val inputs = batch.documents.map { it.text } + batch.definitionDocuments.map { it.text }
        val vectors = if (inputs.isEmpty()) {
            embeddings.requireCurrent(runtime)
            emptyList()
        } else embeddings.embedFrameTexts(runtime, inputs)
        return repository.publishFrameReindexBatch(batch, vectors.take(batch.documents.size), vectors.drop(batch.documents.size))
    }

    companion object {
        const val MAX_CONTEXT_LENGTH = 2048
    }
}

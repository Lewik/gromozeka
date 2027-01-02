package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.ai.AiCallException
import com.gromozeka.domain.model.ai.AiCallFailure
import com.gromozeka.domain.model.ai.AiCatalogSnapshot
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.resolveEmbeddingDimensions
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.AiEmbeddingProvider
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.ResolvedAiRuntime
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(name = ["gromozeka.runtime.server.enabled"], havingValue = "true", matchIfMissing = true)
class AssertionSearchApplicationService(
    private val repository: AssertionSearchRepository,
    private val projects: ProjectAccessService,
    private val configuration: AiConfigurationProvider,
    private val embeddings: AiEmbeddingProvider,
) : AssertionSearchRepository.QuoteEmbedder {
    private val purpose = AiRuntimeAssignment.Purpose.MANUAL_MEMORY_EMBEDDINGS

    val available: Boolean
        get() = configuration.snapshotFlow.value?.availableRuntimeSelectionFor(purpose) != null

    suspend fun search(caller: SemanticMemoryCaller, query: String): AssertionSearchRepository.Result {
        val namespace = caller.bank(projects, ProjectPermission.READ)
        require(query.isNotBlank() && query.length <= MAX_QUERY_LENGTH) { "Invalid Assertion search query length" }
        val runtime = requireRuntime()
        val vector = embed(runtime, listOf(query.trim())).single()
        return repository.searchAssertions(namespace, runtime.model, vector)
    }

    override suspend fun embedQuote(quote: String): AssertionSearchRepository.Embedding {
        val runtime = requireRuntime()
        return AssertionSearchRepository.Embedding(runtime.model, embedQuotes(runtime, listOf(quote)).single())
    }

    suspend fun reindex(caller: SemanticMemoryCaller): AssertionSearchRepository.ReindexResult {
        val namespace = caller.bank(projects, ProjectPermission.WRITE)
        val runtime = requireRuntime()
        val batch = repository.prepareReindexBatch(namespace, runtime.model)
        val vectors = if (batch.excerpts.isEmpty()) {
            check(requireRuntime() == runtime) { "Manual memory embedding configuration changed; start the operation again" }
            emptyList()
        } else embedQuotes(runtime, batch.excerpts.map { it.quote })
        return repository.publishReindexBatch(batch, vectors)
    }

    private fun requireRuntime(): Runtime = checkNotNull(configuration.snapshotFlow.value?.let(::resolveRuntime)) {
        "Configure an enabled embedding model for Manual memory / Assertion search in AI Runtime settings"
    }

    private data class Runtime(
        val selection: AiRuntimeSelection,
        val resolved: ResolvedAiRuntime,
        val model: AssertionSearchRepository.Model,
    )

    private fun resolveRuntime(snapshot: AiCatalogSnapshot): Runtime? {
        val selection = snapshot.availableRuntimeSelectionFor(purpose) ?: return null
        val runtime = checkNotNull(snapshot.resolveRuntimeIfAvailable(selection))
        val spec = runtime.modelSpec
        val model = AssertionSearchRepository.Model(
            selection.modelConfigurationId.value, runtime.connection.id.value, runtime.modelConfiguration.providerModelId,
            runtime.modelConfiguration.resolveEmbeddingDimensions(spec),
        )
        return Runtime(selection, runtime, model)
    }

    private suspend fun embedQuotes(runtime: Runtime, quotes: List<String>): List<List<Float>> = try {
        embed(runtime, quotes)
    } catch (error: AiCallException) {
        if (error.failure.kind != AiCallFailure.Kind.INPUT_TOKEN_LIMIT) throw error
        throw IllegalArgumentException(
            "A quote is too long for the selected embedding model. Choose a shorter exact excerpt that preserves " +
                "the key fact and important qualifications, or reconsider what to record.",
            error,
        )
    }

    private suspend fun embed(runtime: Runtime, texts: List<String>): List<List<Float>> {
        // The search index already stores these vectors. The shared cache does not distinguish connections.
        val response = embeddings.embed(AiEmbeddingRequest(
            runtime.selection, texts, useCache = false,
        ))
        check(response.modelId == runtime.model.providerModelId && response.dimensions == runtime.model.dimensions) {
            "Assertion search received embeddings from a different model or dimension"
        }
        check(requireRuntime() == runtime) { "Manual memory embedding configuration changed; start the operation again" }
        val byIndex = response.vectors.sortedBy { it.index }
        check(byIndex.map { it.index } == texts.indices.toList()) { "Assertion search received the wrong embedding indexes" }
        return byIndex.map { it.values.also(runtime.model::requireVector) }
    }

    companion object {
        const val MAX_QUERY_LENGTH = 1024
    }
}

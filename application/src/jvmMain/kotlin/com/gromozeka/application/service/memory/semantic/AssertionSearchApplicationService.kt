package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.ProjectPermission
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
        val vector = embed(runtime, listOf(query)).single()
        return repository.searchAssertions(namespace, runtime.model, vector)
    }

    override suspend fun embedQuote(quote: String): AssertionSearchRepository.Embedding {
        val runtime = requireRuntime()
        return AssertionSearchRepository.Embedding(runtime.model, embed(runtime, listOf(quote)).single())
    }

    suspend fun reindex(caller: SemanticMemoryCaller): AssertionSearchRepository.ReindexResult {
        val namespace = caller.bank(projects, ProjectPermission.WRITE)
        val runtime = requireRuntime()
        val batch = repository.prepareReindexBatch(namespace, runtime.model)
        val vectors = if (batch.excerpts.isEmpty()) {
            check(requireRuntime() == runtime) { "Manual memory embedding configuration changed; start the operation again" }
            emptyList()
        } else embed(runtime, batch.excerpts.map { it.quote })
        return repository.publishReindexBatch(batch, vectors)
    }

    private fun requireRuntime(): Runtime = checkNotNull(configuration.snapshotFlow.value?.let(::resolveRuntime)) {
        "Configure an enabled embedding model for Manual memory / Assertion search in AI Runtime settings"
    }

    private data class Runtime(
        val selection: AiRuntimeSelection,
        val resolved: ResolvedAiRuntime,
        val model: AssertionSearchRepository.Model,
        val maxInputTokens: Int?,
    )

    private fun resolveRuntime(snapshot: AiCatalogSnapshot): Runtime? {
        val selection = snapshot.availableRuntimeSelectionFor(purpose) ?: return null
        val runtime = checkNotNull(snapshot.resolveRuntimeIfAvailable(selection))
        val spec = runtime.modelSpec
        val limits = checkNotNull(spec.limits.embeddings) { "Assertion search embedding model has no embedding limits" }
        val model = AssertionSearchRepository.Model(
            selection.modelConfigurationId.value, runtime.connection.id.value, runtime.modelConfiguration.providerModelId,
            runtime.modelConfiguration.resolveEmbeddingDimensions(spec),
        )
        return Runtime(selection, runtime, model, limits.maxInputTokens)
    }

    private suspend fun embed(runtime: Runtime, texts: List<String>): List<List<Float>> {
        // The search index already stores these vectors. The shared cache does not distinguish connections.
        val response = embeddings.embed(AiEmbeddingRequest(
            runtime.selection, texts.map { it.embeddingInput(runtime.maxInputTokens) }, useCache = false,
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

private fun String.embeddingInput(maxInputTokens: Int?): String {
    val text = trim()
    if (maxInputTokens == null) return text
    // A UTF-8 byte budget is conservative for the configured model's token limit.
    var bytes = 0
    var end = 0
    while (end < text.length) {
        val codePoint = text.codePointAt(end)
        val byteCount = when {
            codePoint <= 0x7f -> 1
            codePoint <= 0x7ff -> 2
            codePoint <= 0xffff -> 3
            else -> 4
        }
        if (bytes + byteCount > maxInputTokens) break
        bytes += byteCount
        end += Character.charCount(codePoint)
    }
    check(end > 0) { "Assertion search embedding token limit is too small" }
    return text.substring(0, end)
}

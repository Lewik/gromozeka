package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.ai.AiCallException
import com.gromozeka.domain.model.ai.AiCallFailure
import com.gromozeka.domain.model.ai.AiCatalogSnapshot
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.resolveEmbeddingDimensions
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemoryEmbedding
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.AiEmbeddingProvider
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(name = ["gromozeka.runtime.server.enabled"], havingValue = "true", matchIfMissing = true)
class ManualMemoryEmbeddingService(
    private val configuration: AiConfigurationProvider,
    private val embeddings: AiEmbeddingProvider,
) : AssertionSearchRepository.QuoteEmbedder, FrameSearchRepository.Embedder {
    private val purpose = AiRuntimeAssignment.Purpose.MANUAL_MEMORY_EMBEDDINGS

    val available: Boolean
        get() = configuration.snapshotFlow.value?.availableRuntimeSelectionFor(purpose) != null

    override suspend fun embedQuote(quote: String): MemoryEmbedding {
        val runtime = requireRuntime()
        return MemoryEmbedding(runtime.model, embedQuotes(runtime, listOf(quote)).single())
    }

    override suspend fun embedFrameTexts(texts: List<String>): List<MemoryEmbedding> = embedFrameTexts(requireRuntime(), texts)

    internal suspend fun embedFrameTexts(runtime: Runtime, texts: List<String>): List<MemoryEmbedding> = try {
        embed(runtime, texts).map { MemoryEmbedding(runtime.model, it) }
    } catch (error: AiCallException) {
        if (error.failure.kind != AiCallFailure.Kind.INPUT_TOKEN_LIMIT) throw error
        throw IllegalArgumentException(
            "A Frame search text is too long for the selected embedding model. Reduce Frame or definition details without losing " +
                "important qualifications, or use an appropriate embedding model.", error,
        )
    }

    internal fun requireCurrent(runtime: Runtime) {
        check(requireRuntime() == runtime) { "Manual memory embedding configuration changed; start the operation again" }
    }

    internal fun requireRuntime(): Runtime = checkNotNull(configuration.snapshotFlow.value?.let(::resolveRuntime)) {
        "Configure an enabled embedding model for Manual memory / Embeddings in AI Runtime settings"
    }

    internal data class Runtime(
        val selection: AiRuntimeSelection,
        val resolved: ResolvedAiRuntime,
        val model: MemoryEmbedding.Model,
    )

    private fun resolveRuntime(snapshot: AiCatalogSnapshot): Runtime? {
        val selection = snapshot.availableRuntimeSelectionFor(purpose) ?: return null
        val runtime = checkNotNull(snapshot.resolveRuntimeIfAvailable(selection))
        val spec = runtime.modelSpec
        val model = MemoryEmbedding.Model(
            selection.modelConfigurationId.value, runtime.connection.id.value, runtime.modelConfiguration.providerModelId,
            runtime.modelConfiguration.resolveEmbeddingDimensions(spec),
        )
        return Runtime(selection, runtime, model)
    }

    internal suspend fun embedQuotes(runtime: Runtime, quotes: List<String>): List<List<Float>> = try {
        embed(runtime, quotes)
    } catch (error: AiCallException) {
        if (error.failure.kind != AiCallFailure.Kind.INPUT_TOKEN_LIMIT) throw error
        throw IllegalArgumentException(
            "A quote is too long for the selected embedding model. Choose a shorter exact excerpt that preserves " +
                "the key fact and important qualifications, or reconsider what to record.",
            error,
        )
    }

    internal suspend fun embed(runtime: Runtime, texts: List<String>): List<List<Float>> {
        // The search index already stores these vectors. The shared cache does not distinguish connections.
        val response = embeddings.embed(AiEmbeddingRequest(
            runtime.selection, texts, useCache = false,
        ))
        check(response.modelId == runtime.model.providerModelId && response.dimensions == runtime.model.dimensions) {
            "Manual memory search received embeddings from a different model or dimension"
        }
        requireCurrent(runtime)
        val byIndex = response.vectors.sortedBy { it.index }
        check(byIndex.map { it.index } == texts.indices.toList()) { "Manual memory search received the wrong embedding indexes" }
        return byIndex.map { it.values.also(runtime.model::requireVector) }
    }
}

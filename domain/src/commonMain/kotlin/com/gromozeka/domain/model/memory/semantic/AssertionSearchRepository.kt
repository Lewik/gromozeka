package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace

interface AssertionSearchRepository {
    suspend fun searchAssertions(namespace: MemoryNamespace, model: Model, query: List<Float>): Result
    suspend fun prepareReindexBatch(namespace: MemoryNamespace, model: Model): ReindexBatch
    suspend fun publishReindexBatch(batch: ReindexBatch, vectors: List<List<Float>>): ReindexResult

    fun interface QuoteEmbedder {
        /** Called after any preliminary read and before the publishing transaction. */
        suspend fun embedQuote(quote: String): Embedding
    }

    data class Embedding(val model: Model, val values: List<Float>) {
        init { model.requireVector(values) }
    }

    data class Model(
        val configurationId: String,
        val connectionId: String,
        val providerModelId: String,
        val dimensions: Int,
    ) {
        init { require(dimensions in 1..4000) { "Assertion search needs an embedding model with at most 4000 dimensions" } }

        fun requireVector(vector: List<Float>) {
            require(vector.size == dimensions && vector.all { it.isFinite() && it in -65_504f..65_504f } &&
                vector.any { kotlin.math.abs(it) >= 5.960465e-8f }) { "Invalid Assertion search embedding" }
        }
    }

    data class Excerpt(val assertionId: Assertion.Id, val quote: String)

    data class ReindexBatch(
        val namespace: MemoryNamespace,
        val expectedGeneration: Long?,
        val model: Model,
        val excerpts: List<Excerpt>,
    )

    data class ReindexResult(val indexed: Int, val indexComplete: Boolean)

    data class Result(
        val snapshot: MemorySnapshot,
        val assertions: List<Assertion.Evidence>,
        val indexComplete: Boolean,
    )

    companion object {
        const val CANDIDATE_LIMIT = 5
        const val REINDEX_BATCH_SIZE = 32
    }
}

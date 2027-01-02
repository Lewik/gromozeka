package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace

interface AssertionSearchRepository {
    suspend fun searchAssertions(namespace: MemoryNamespace, model: MemoryEmbedding.Model, query: List<Float>): Result
    suspend fun prepareReindexBatch(namespace: MemoryNamespace, model: MemoryEmbedding.Model): ReindexBatch
    suspend fun publishReindexBatch(batch: ReindexBatch, vectors: List<List<Float>>): ReindexResult

    fun interface QuoteEmbedder {
        /** Called after any preliminary read and before the publishing transaction. */
        suspend fun embedQuote(quote: String): MemoryEmbedding
    }

    data class Excerpt(val assertionId: Assertion.Id, val quote: String)

    data class ReindexBatch(
        val namespace: MemoryNamespace,
        val expectedGeneration: Long?,
        val model: MemoryEmbedding.Model,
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

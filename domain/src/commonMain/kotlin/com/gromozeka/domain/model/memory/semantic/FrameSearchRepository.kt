package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace

interface FrameSearchRepository {
    /** Search the current live snapshot; historical Frame reads use FrameReadRepository. */
    suspend fun searchFrameContext(namespace: MemoryNamespace, context: MemoryEmbedding, limit: Int): Result

    suspend fun prepareFrameReindexBatch(namespace: MemoryNamespace, model: MemoryEmbedding.Model): ReindexBatch
    suspend fun publishFrameReindexBatch(batch: ReindexBatch, vectors: List<MemoryEmbedding>): ReindexResult

    fun interface Embedder {
        /** One vector per input in order, prepared before the publishing transaction. */
        suspend fun embedFrames(texts: List<String>): List<MemoryEmbedding>
    }

    data class Document(val frameId: Frame.Id, val text: String)

    data class ReindexBatch(
        val snapshot: MemorySnapshot,
        val expectedGeneration: Long?,
        val model: MemoryEmbedding.Model,
        val documents: List<Document>,
    )

    data class ReindexResult(val indexed: Int, val indexComplete: Boolean)

    data class Result(
        val snapshot: MemorySnapshot,
        val frames: List<FrameReadRepository.Entry>,
        val entityNames: Map<Entity.Id, String>,
        val indexComplete: Boolean,
    )

    companion object {
        const val CANDIDATE_LIMIT = 10
        const val REINDEX_BATCH_SIZE = 10
        const val RENAME_EMBEDDING_LIMIT = 10
    }
}

/** Returned by the mutation only; this is not a persisted flag or indexing job. */
enum class MemoryWriteWarning { FRAME_EMBEDDINGS_NOT_UPDATED }

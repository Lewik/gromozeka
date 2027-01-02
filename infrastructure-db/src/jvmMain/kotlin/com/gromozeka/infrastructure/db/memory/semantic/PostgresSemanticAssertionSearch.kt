package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemoryEmbedding
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import java.sql.Connection
import java.sql.PreparedStatement

internal class PostgresSemanticAssertionSearch(private val connection: Connection, private val namespace: MemoryNamespace) {
    private val generation = PostgresSemanticSearchGeneration(connection, namespace, PostgresSemanticSearchGeneration.Index.ASSERTION)

    fun search(
        snapshot: MemorySnapshot,
        model: MemoryEmbedding.Model,
        query: List<Float>,
    ): AssertionSearchRepository.Result {
        model.requireVector(query)
        val bank = generation.current()?.takeIf { it.model == model }
        if (bank == null) return AssertionSearchRepository.Result(snapshot, emptyList(), !hasItems())
        val ids = connection.prepareStatement("""
            SELECT assertion_id FROM semantic_memory_assertion_search_vectors
            WHERE generation = ?
            ORDER BY embedding::halfvec(${model.dimensions}) <=> ?::halfvec
            LIMIT ${AssertionSearchRepository.CANDIDATE_LIMIT}
        """.trimIndent()).use { statement ->
            statement.setLong(1, bank.generation)
            statement.setString(2, query.asHalfvec())
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(Assertion.Id(rows.getString(1)))
            } }
        }
        val assertions = PostgresSemanticAssertionRecords(connection).loadById(snapshot, ids)
        return AssertionSearchRepository.Result(snapshot, assertions, !hasMissingVectors(bank.generation))
    }

    fun generationForWrite(model: MemoryEmbedding.Model): Long = generation.forWrite(model)

    fun add(assertionId: Assertion.Id, generation: Long, embedding: MemoryEmbedding) {
        connection.prepareStatement("""
            WITH active AS (
                INSERT INTO semantic_memory_assertion_search_items (namespace, assertion_id, indexed_generation)
                VALUES (?, ?, ?) RETURNING namespace, assertion_id
            )
            INSERT INTO semantic_memory_assertion_search_vectors (generation, namespace, assertion_id, embedding)
            SELECT ?, namespace, assertion_id, ?::halfvec FROM active
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, assertionId.value)
            statement.setLong(3, generation)
            statement.setLong(4, generation)
            statement.setString(5, embedding.values.asHalfvec())
            check(statement.executeUpdate() == 1) { "A published Assertion must have a search vector" }
        }
    }

    fun remove(assertionId: Assertion.Id) {
        connection.prepareStatement("""
            DELETE FROM semantic_memory_assertion_search_items WHERE namespace = ? AND assertion_id = ?
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, assertionId.value)
            check(statement.executeUpdate() == 1) { "An active Assertion must have a search item" }
        }
    }

    fun prepareReindexBatch(model: MemoryEmbedding.Model): AssertionSearchRepository.ReindexBatch {
        val current = generation.current()
        val indexedBefore = current?.takeIf { it.model == model }?.generation ?: Long.MAX_VALUE
        val excerpts = connection.prepareStatement("""
            WITH missing AS MATERIALIZED (
                SELECT namespace, assertion_id, indexed_generation
                FROM semantic_memory_assertion_search_items
                WHERE namespace = ? AND indexed_generation < ?
                ORDER BY indexed_generation, assertion_id
                LIMIT ${AssertionSearchRepository.REINDEX_BATCH_SIZE}
            )
            SELECT p.assertion_id, s.quote
            FROM missing p
            CROSS JOIN LATERAL (
                SELECT a.source_id, a.quote_start_char, a.quote_char_length FROM semantic_memory_assertions a
                WHERE a.namespace = p.namespace AND a.assertion_id = p.assertion_id LIMIT 1
            ) a
            CROSS JOIN LATERAL (
                SELECT substring(s.content FROM a.quote_start_char FOR a.quote_char_length) AS quote
                FROM semantic_memory_sources s WHERE s.namespace = p.namespace AND s.source_id = a.source_id LIMIT 1
            ) s
            ORDER BY p.indexed_generation, p.assertion_id
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setLong(2, indexedBefore)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(AssertionSearchRepository.Excerpt(Assertion.Id(rows.getString(1)), rows.getString(2)))
            } }
        }
        return AssertionSearchRepository.ReindexBatch(namespace, current?.generation, model, excerpts)
    }

    fun publishReindexBatch(
        batch: AssertionSearchRepository.ReindexBatch,
        vectors: List<List<Float>>,
    ): AssertionSearchRepository.ReindexResult {
        require(batch.namespace == namespace && batch.excerpts.size <= AssertionSearchRepository.REINDEX_BATCH_SIZE &&
            batch.excerpts.size == vectors.size) { "Invalid Assertion reindex batch" }
        vectors.forEach(batch.model::requireVector)
        val current = generation.current()
        check(current?.generation == batch.expectedGeneration) { "Assertion search index changed; start the reindex batch again" }
        if (current == null && batch.excerpts.isEmpty()) {
            return AssertionSearchRepository.ReindexResult(indexed = 0, indexComplete = !hasItems())
        }
        val bank = current?.takeIf { it.model == batch.model } ?: generation.rotate(current, batch.model)
        val indexed = connection.prepareStatement("""
            WITH ready AS (
                UPDATE semantic_memory_assertion_search_items SET indexed_generation = ?
                WHERE namespace = ? AND assertion_id = ? AND indexed_generation < ?
                RETURNING namespace, assertion_id
            )
            INSERT INTO semantic_memory_assertion_search_vectors (generation, namespace, assertion_id, embedding)
            SELECT ?, namespace, assertion_id, ?::halfvec FROM ready
        """.trimIndent()).use { statement ->
            batch.excerpts.zip(vectors).sumOf { (excerpt, vector) ->
                statement.setLong(1, bank.generation)
                statement.setString(2, namespace.value)
                statement.setString(3, excerpt.assertionId.value)
                statement.setLong(4, bank.generation)
                statement.setLong(5, bank.generation)
                statement.setString(6, vector.asHalfvec())
                // A concurrent withdrawal or write may already have changed this item.
                statement.executeUpdate().also { check(it in 0..1) }
            }
        }
        return AssertionSearchRepository.ReindexResult(indexed, !hasMissingVectors(bank.generation))
    }

    private fun hasItems(): Boolean = exists("""
        SELECT EXISTS (SELECT 1 FROM semantic_memory_assertion_search_items WHERE namespace = ?)
    """.trimIndent()) { it.setString(1, namespace.value) }

    private fun hasMissingVectors(generation: Long): Boolean = exists("""
        SELECT EXISTS (
            SELECT 1 FROM semantic_memory_assertion_search_items
            WHERE namespace = ? AND indexed_generation < ?
        )
    """.trimIndent()) { statement ->
        statement.setString(1, namespace.value)
        statement.setLong(2, generation)
    }

    private fun exists(sql: String, bind: (PreparedStatement) -> Unit): Boolean = connection.prepareStatement(sql).use { statement ->
        bind(statement)
        statement.executeQuery().use { rows -> check(rows.next()); rows.getBoolean(1) }
    }
}

internal fun List<Float>.asHalfvec(): String = joinToString(prefix = "[", postfix = "]")

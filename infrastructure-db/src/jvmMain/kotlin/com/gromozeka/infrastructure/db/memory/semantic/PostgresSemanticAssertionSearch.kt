package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import java.sql.Connection
import java.sql.PreparedStatement

internal class PostgresSemanticAssertionSearch(private val connection: Connection, private val namespace: MemoryNamespace) {
    private data class Bank(val generation: Long, val model: AssertionSearchRepository.Model) {
        init { check(generation > 0) { "Invalid Assertion search generation" } }
        val partition get() = "semantic_assertion_vectors_g$generation"
    }

    fun search(
        snapshot: MemorySnapshot,
        model: AssertionSearchRepository.Model,
        query: List<Float>,
    ): AssertionSearchRepository.Result {
        model.requireVector(query)
        val bank = findBank()?.takeIf { it.model == model }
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
        return AssertionSearchRepository.Result(snapshot, assertions, !hasPending(bank.generation))
    }

    fun nextBatch(model: AssertionSearchRepository.Model): AssertionSearchRepository.Batch? {
        val current = findBank()
        // Model switches invalidate even the items indexed by the previous generation.
        val bank = if (current != null && current.model == model) current else {
            if (!hasItems()) return null
            rotate(current, model)
        }
        val excerpts = connection.prepareStatement("""
            WITH pending AS MATERIALIZED (
                SELECT namespace, assertion_id, indexed_generation
                FROM semantic_memory_assertion_search_items
                WHERE namespace = ? AND indexed_generation < ?
                ORDER BY indexed_generation, assertion_id
                LIMIT ${AssertionSearchRepository.INDEX_BATCH_SIZE}
            )
            SELECT p.assertion_id, s.quote
            FROM pending p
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
            statement.setLong(2, bank.generation)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(AssertionSearchRepository.Excerpt(Assertion.Id(rows.getString(1)), rows.getString(2)))
            } }
        }
        return if (excerpts.isEmpty()) null else AssertionSearchRepository.Batch(namespace, bank.generation, model, excerpts)
    }

    fun publish(batch: AssertionSearchRepository.Batch, vectors: List<List<Float>>) {
        require(batch.namespace == namespace && batch.excerpts.size in 1..AssertionSearchRepository.INDEX_BATCH_SIZE &&
            batch.excerpts.size == vectors.size) { "Invalid Assertion search batch" }
        vectors.forEach(batch.model::requireVector)
        val current = findBank()
        if (current == null || current.generation != batch.generation) return
        check(current.model == batch.model) { "Assertion search generation changed model" }
        connection.prepareStatement("""
            WITH ready AS (
                UPDATE semantic_memory_assertion_search_items SET indexed_generation = ?
                WHERE namespace = ? AND assertion_id = ? AND indexed_generation < ?
                RETURNING namespace, assertion_id
            )
            INSERT INTO semantic_memory_assertion_search_vectors (generation, namespace, assertion_id, embedding)
            SELECT ?, namespace, assertion_id, ?::halfvec FROM ready
        """.trimIndent()).use { statement ->
            batch.excerpts.zip(vectors).forEach { (excerpt, vector) ->
                statement.setLong(1, batch.generation)
                statement.setString(2, namespace.value)
                statement.setString(3, excerpt.assertionId.value)
                statement.setLong(4, batch.generation)
                statement.setLong(5, batch.generation)
                statement.setString(6, vector.asHalfvec())
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    private fun rotate(current: Bank?, model: AssertionSearchRepository.Model): Bank {
        connection.createStatement().use {
            // Mutations touch search items before their vectors. Keep the same lock order for partition DDL.
            it.execute("LOCK TABLE ONLY semantic_memory_assertion_search_items IN SHARE ROW EXCLUSIVE MODE")
            it.execute("LOCK TABLE ONLY semantic_memory_assertion_search_vectors IN ACCESS EXCLUSIVE MODE")
        }
        if (current != null) {
            connection.createStatement().use { it.execute("DROP TABLE ${current.partition}") }
            connection.prepareStatement("DELETE FROM semantic_memory_assertion_search_banks WHERE namespace = ?").use {
                it.setString(1, namespace.value)
                check(it.executeUpdate() == 1) { "Assertion search bank disappeared" }
            }
        }
        val generation = connection.prepareStatement("""
            INSERT INTO semantic_memory_assertion_search_banks
                (namespace, configuration_id, connection_id, provider_model_id, dimensions)
            VALUES (?, ?, ?, ?, ?) RETURNING generation
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, model.configurationId)
            statement.setString(3, model.connectionId)
            statement.setString(4, model.providerModelId)
            statement.setInt(5, model.dimensions)
            statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
        }
        val bank = Bank(generation, model)
        // Only the requested bank and model generation should participate in nearest-neighbor ranking.
        connection.createStatement().use { statement ->
            statement.execute("""
                CREATE TABLE ${bank.partition} PARTITION OF semantic_memory_assertion_search_vectors
                FOR VALUES IN (${bank.generation})
            """.trimIndent())
            statement.execute("""
                CREATE INDEX ON ${bank.partition} USING hnsw ((embedding::halfvec(${model.dimensions})) halfvec_cosine_ops)
            """.trimIndent())
        }
        return bank
    }

    private fun findBank(): Bank? = connection.prepareStatement("""
        SELECT generation, configuration_id, connection_id, provider_model_id, dimensions
        FROM semantic_memory_assertion_search_banks WHERE namespace = ?
    """.trimIndent()).use { statement ->
        statement.setString(1, namespace.value)
        statement.executeQuery().use { rows ->
            if (!rows.next()) null else Bank(rows.getLong(1), AssertionSearchRepository.Model(
                rows.getString(2), rows.getString(3), rows.getString(4), rows.getInt(5),
            ))
        }
    }

    private fun hasItems(): Boolean = exists("""
        SELECT EXISTS (SELECT 1 FROM semantic_memory_assertion_search_items WHERE namespace = ?)
    """.trimIndent()) { it.setString(1, namespace.value) }

    private fun hasPending(generation: Long): Boolean = exists("""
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

private fun List<Float>.asHalfvec(): String = joinToString(prefix = "[", postfix = "]")

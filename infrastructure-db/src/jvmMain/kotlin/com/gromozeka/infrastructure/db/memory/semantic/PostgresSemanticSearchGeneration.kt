package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.MemoryEmbedding
import java.sql.Connection

internal class PostgresSemanticSearchGeneration(
    private val connection: Connection,
    private val namespace: MemoryNamespace,
    private val index: Index,
) {
    enum class Index(val nameKey: String, val subject: String) {
        ASSERTION("assertion", "Assertion"),
        FRAME("frame", "Frame");

        val banks get() = "semantic_memory_${nameKey}_search_banks"
        val items get() = "semantic_memory_${nameKey}_search_items"
        val vectors get() = "semantic_memory_${nameKey}_search_vectors"
        val reindexTool get() = "memory_${nameKey}_reindex"

        fun partition(generation: Long): String {
            check(generation > 0) { "Invalid search generation" }
            return "semantic_${nameKey}_vectors_g$generation"
        }
    }

    data class Bank(val generation: Long, val model: MemoryEmbedding.Model) {
        init { check(generation > 0) { "Invalid search generation" } }
    }

    fun current(): Bank? = connection.prepareStatement("""
        SELECT generation, configuration_id, connection_id, provider_model_id, dimensions
        FROM ${index.banks} WHERE namespace = ?
    """.trimIndent()).use { statement ->
        statement.setString(1, namespace.value)
        statement.executeQuery().use { rows ->
            if (!rows.next()) null else Bank(rows.getLong(1), MemoryEmbedding.Model(
                rows.getString(2), rows.getString(3), rows.getString(4), rows.getInt(5),
            ))
        }
    }

    fun forWrite(model: MemoryEmbedding.Model): Long {
        val bank = current() ?: rotate(null, model)
        check(bank.model == model) {
            "${index.subject} search uses another embedding model; run ${index.reindexTool} for this project"
        }
        return bank.generation
    }

    fun rotate(previous: Bank?, model: MemoryEmbedding.Model): Bank {
        connection.createStatement().use {
            // Mutations touch search items before their vectors. Keep this order for partition DDL.
            it.execute("LOCK TABLE ONLY ${index.items} IN SHARE ROW EXCLUSIVE MODE")
            it.execute("LOCK TABLE ONLY ${index.vectors} IN ACCESS EXCLUSIVE MODE")
        }
        if (previous != null) {
            connection.createStatement().use { it.execute("DROP TABLE ${index.partition(previous.generation)}") }
            connection.prepareStatement("DELETE FROM ${index.banks} WHERE namespace = ?").use {
                it.setString(1, namespace.value)
                check(it.executeUpdate() == 1) { "${index.subject} search bank disappeared" }
            }
        }
        val generation = connection.prepareStatement("""
            INSERT INTO ${index.banks} (namespace, configuration_id, connection_id, provider_model_id, dimensions)
            VALUES (?, ?, ?, ?, ?) RETURNING generation
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, model.configurationId)
            statement.setString(3, model.connectionId)
            statement.setString(4, model.providerModelId)
            statement.setInt(5, model.dimensions)
            statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
        }
        val partition = index.partition(generation)
        // Nearest-neighbor ranking never crosses a project boundary or embedding model generation.
        connection.createStatement().use { statement ->
            statement.execute("CREATE TABLE $partition PARTITION OF ${index.vectors} FOR VALUES IN ($generation)")
            statement.execute("CREATE INDEX ON $partition USING hnsw ((embedding::halfvec(${model.dimensions})) halfvec_cosine_ops)")
        }
        return Bank(generation, model)
    }
}

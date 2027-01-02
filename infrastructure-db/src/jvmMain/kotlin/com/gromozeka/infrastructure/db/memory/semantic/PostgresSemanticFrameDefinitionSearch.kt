package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemoryEmbedding
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import java.sql.Connection
import java.sql.PreparedStatement

internal class PostgresSemanticFrameDefinitionSearch(private val connection: Connection, private val namespace: MemoryNamespace) {
    private val content = PostgresSemanticFrameContent(connection)

    fun search(snapshot: MemorySnapshot, bank: PostgresSemanticSearchGeneration.Bank?, context: MemoryEmbedding, limit: Int): FrameSearchRepository.DefinitionSearchResult {
        if (bank == null) return FrameSearchRepository.DefinitionSearchResult(snapshot, emptyList(), !hasMissingVectors(0))
        check(bank.model == context.model) { "Definition search must use the selected Frame embedding generation" }
        // Definitions form a smaller catalog than Frames. Rank only this project's schema vectors, without mixing in Frame matches.
        val ids = connection.prepareStatement("""
            SELECT definition_id FROM semantic_memory_frame_definition_search_vectors
            WHERE namespace = ? AND generation = ?
            ORDER BY embedding <=> ?::halfvec, definition_id LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setLong(2, bank.generation)
            statement.setString(3, context.values.asHalfvec())
            statement.setInt(4, limit)
            statement.definitionIds()
        }
        return FrameSearchRepository.DefinitionSearchResult(snapshot, load(snapshot, ids), !hasMissingVectors(bank.generation))
    }

    fun missingDocuments(snapshot: MemorySnapshot, generation: Long, limit: Int): List<FrameSearchRepository.DefinitionDocument> {
        val ids = connection.prepareStatement("""
            SELECT d.definition_id
            FROM semantic_memory_frame_definitions d
            WHERE d.namespace = ? AND d.created_in_revision <= ? AND $missingVector
            ORDER BY d.created_in_revision, d.definition_id LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setLong(2, snapshot.revision)
            statement.setLong(3, generation)
            statement.setInt(4, limit)
            statement.definitionIds()
        }
        return load(snapshot, ids).map { FrameSearchRepository.DefinitionDocument(it.id, it.toDefinitionSearchText()) }
    }

    fun hasMissingVectors(generation: Long): Boolean = connection.prepareStatement("""
        SELECT EXISTS (
            SELECT 1 FROM semantic_memory_frame_definitions d
            WHERE d.namespace = ? AND $missingVector
        )
    """.trimIndent()).use { statement ->
        statement.setString(1, namespace.value)
        statement.setLong(2, generation)
        statement.executeQuery().use { rows -> check(rows.next()); rows.getBoolean(1) }
    }

    fun add(id: FrameDefinition.Id, generation: Long, vector: MemoryEmbedding, allowIndexed: Boolean = false): Int =
        connection.prepareStatement("""
            INSERT INTO semantic_memory_frame_definition_search_vectors (namespace, generation, definition_id, embedding)
            VALUES (?, ?, ?, ?::halfvec) ON CONFLICT (namespace, definition_id) DO NOTHING
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setLong(2, generation)
            statement.setString(3, id.value)
            statement.setString(4, vector.values.asHalfvec())
            statement.executeUpdate().also { check(it == 1 || (allowIndexed && it == 0)) { "A new FrameDefinition must have a search vector" } }
        }

    private fun load(snapshot: MemorySnapshot, ids: List<FrameDefinition.Id>): List<FrameDefinition> {
        if (ids.isEmpty()) return emptyList()
        val definitions = content.loadDefinitions(snapshot, ids.toSet())
        return ids.map(definitions::getValue)
    }

    private fun PreparedStatement.definitionIds(): List<FrameDefinition.Id> = executeQuery().use { rows ->
        buildList { while (rows.next()) add(FrameDefinition.Id(rows.getString(1))) }
    }

    private companion object {
        const val missingVector = """NOT EXISTS (
            SELECT 1 FROM semantic_memory_frame_definition_search_vectors v
            WHERE v.namespace = d.namespace AND v.definition_id = d.definition_id AND v.generation = ?
        )"""
    }
}

internal fun FrameDefinition.toDefinitionSearchText(): String = buildString {
    append("Definition: "); append(name.replace('_', ' ')); append(": "); append(description)
    for (role in roles.values.sortedBy { it.id.value }) {
        append('\n'); append(role.id.value.replace('_', ' ')); append(": "); append(role.description)
    }
}

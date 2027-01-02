package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemoryEmbedding
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.memory.semantic.MemoryWriteWarning
import java.sql.Connection
import java.sql.PreparedStatement

internal class PostgresSemanticFrameSearch(private val connection: Connection, private val namespace: MemoryNamespace) {
    private val generations = PostgresSemanticSearchGeneration(connection, namespace, PostgresSemanticSearchGeneration.Index.FRAME)
    private val names = PostgresSemanticEntityNames(connection)
    private val frames = PostgresSemanticFrameRead(connection)
    private val definitions = PostgresSemanticFrameDefinitionSearch(connection, namespace)

    fun search(snapshot: MemorySnapshot, context: MemoryEmbedding, limit: Int): FrameSearchRepository.Result {
        require(limit in 1..FrameSearchRepository.CANDIDATE_LIMIT)
        val bank = generations.current()?.takeIf { it.model == context.model }
        if (bank == null) return FrameSearchRepository.Result(snapshot, emptyList(), emptyMap(), !hasMissingVectors(Long.MAX_VALUE))
        val ids = connection.prepareStatement("""
            SELECT frame_id FROM semantic_memory_frame_search_vectors
            WHERE generation = ?
            ORDER BY embedding::halfvec(${context.model.dimensions}) <=> ?::halfvec
            LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setLong(1, bank.generation)
            statement.setString(2, context.values.asHalfvec())
            statement.setInt(3, limit)
            statement.frameIds()
        }
        val entries = activeFrames(snapshot, ids)
        return FrameSearchRepository.Result(snapshot, entries, canonicalNames(snapshot, entries), !hasMissingVectors(bank.generation))
    }

    fun searchDefinitions(snapshot: MemorySnapshot, context: MemoryEmbedding, limit: Int): FrameSearchRepository.DefinitionSearchResult {
        require(limit in 1..FrameSearchRepository.CANDIDATE_LIMIT)
        val bank = generations.current()?.takeIf { it.model == context.model }
        return definitions.search(snapshot, bank, context, limit)
    }

    fun textIfMissing(snapshot: MemorySnapshot, evidence: Assertion.Evidence): String? {
        if (hasCurrentVector(evidence.frame.id)) return null
        return frameText(evidence.frame, evidence.definition, names.canonicalNames(snapshot, evidence.frame.referencedEntityIds))
    }

    fun renameDocuments(snapshot: MemorySnapshot, id: Entity.Id, canonicalName: String): RenameDocuments {
        val limit = FrameSearchRepository.RENAME_EMBEDDING_LIMIT
        val ids = connection.prepareStatement("""
            SELECT DISTINCT v.frame_id
            FROM semantic_memory_frame_role_values v
            WHERE v.namespace = ? AND v.entity_id = ? AND EXISTS (
                SELECT 1 FROM semantic_memory_frame_search_items i
                WHERE i.namespace = v.namespace AND i.frame_id = v.frame_id
            )
            ORDER BY v.frame_id LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, id.value)
            statement.setInt(3, limit + 1)
            statement.frameIds()
        }
        if (ids.size > limit) return RenameDocuments(emptyList(), MemoryWriteWarning.FRAME_EMBEDDINGS_NOT_UPDATED)
        return RenameDocuments(documents(snapshot, ids, mapOf(id to canonicalName)))
    }

    fun put(frameId: Frame.Id, embedding: MemoryEmbedding): Long {
        val generation = generations.forWrite(embedding.model)
        put(frameId, generation, embedding, onlyMissing = false)
        return generation
    }

    fun replace(documents: List<FrameSearchRepository.Document>, vectors: List<MemoryEmbedding>) {
        check(documents.size == vectors.size) { "Missing Frame vectors for publication" }
        if (documents.isEmpty()) return
        val model = vectors.first().model
        check(vectors.all { it.model == model }) { "Cannot mix embedding models in a Frame write" }
        val generation = generations.forWrite(model)
        for ((document, vector) in documents.zip(vectors)) put(document.frameId, generation, vector, onlyMissing = false)
    }

    fun removeIfInactive(frameId: Frame.Id) {
        connection.prepareStatement("""
            DELETE FROM semantic_memory_frame_search_items i
            WHERE i.namespace = ? AND i.frame_id = ? AND NOT EXISTS (
                SELECT 1 FROM semantic_memory_assertions a
                WHERE a.namespace = i.namespace AND a.frame_id = i.frame_id AND NOT EXISTS (
                    SELECT 1 FROM semantic_memory_assertion_changes c
                    WHERE c.namespace = a.namespace AND c.target_assertion_id = a.assertion_id
                )
            )
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, frameId.value)
            statement.executeUpdate()
        }
    }

    fun prepareReindexBatch(snapshot: MemorySnapshot, model: MemoryEmbedding.Model): FrameSearchRepository.ReindexBatch {
        val bank = generations.current()
        val indexedBefore = bank?.takeIf { it.model == model }?.generation ?: Long.MAX_VALUE
        val ids = connection.prepareStatement("""
            SELECT frame_id FROM semantic_memory_frame_search_items
            WHERE namespace = ? AND indexed_generation < ?
            ORDER BY indexed_generation, frame_id LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setLong(2, indexedBefore)
            statement.setInt(3, FrameSearchRepository.REINDEX_BATCH_SIZE)
            statement.frameIds()
        }
        val indexedGeneration = bank?.takeIf { it.model == model }?.generation ?: 0L
        val definitionDocuments = definitions.missingDocuments(snapshot, indexedGeneration, FrameSearchRepository.REINDEX_BATCH_SIZE)
        return FrameSearchRepository.ReindexBatch(snapshot, bank?.generation, model, documents(snapshot, ids), definitionDocuments)
    }

    fun publishReindexBatch(
        batch: FrameSearchRepository.ReindexBatch,
        frameVectors: List<MemoryEmbedding>,
        definitionVectors: List<MemoryEmbedding>,
    ): FrameSearchRepository.ReindexResult {
        require(batch.snapshot.namespace == namespace && batch.documents.size <= FrameSearchRepository.REINDEX_BATCH_SIZE &&
            batch.definitionDocuments.size <= FrameSearchRepository.REINDEX_BATCH_SIZE &&
            frameVectors.size == batch.documents.size && definitionVectors.size == batch.definitionDocuments.size &&
            (frameVectors + definitionVectors).all { it.model == batch.model }) { "Invalid Frame reindex batch" }
        val current = generations.current()
        check(current?.generation == batch.expectedGeneration) { "Frame search index changed; start the reindex batch again" }
        if (current == null && batch.documents.isEmpty() && batch.definitionDocuments.isEmpty()) {
            return FrameSearchRepository.ReindexResult(0, 0, !hasMissingVectors(Long.MAX_VALUE) && !definitions.hasMissingVectors(0))
        }
        val bank = current?.takeIf { it.model == batch.model } ?: generations.rotate(current, batch.model)
        val indexed = batch.documents.zip(frameVectors).sumOf { (document, vector) ->
            put(document.frameId, bank.generation, vector, onlyMissing = true)
        }
        val definitionsIndexed = batch.definitionDocuments.zip(definitionVectors).sumOf { (document, vector) ->
            definitions.add(document.definitionId, bank.generation, vector, allowIndexed = true)
        }
        return FrameSearchRepository.ReindexResult(indexed, definitionsIndexed,
            !hasMissingVectors(bank.generation) && !definitions.hasMissingVectors(bank.generation))
    }

    private fun documents(
        snapshot: MemorySnapshot,
        ids: List<Frame.Id>,
        nameOverrides: Map<Entity.Id, String> = emptyMap(),
    ): List<FrameSearchRepository.Document> {
        val entries = activeFrames(snapshot, ids)
        val canonicalNames = canonicalNames(snapshot, entries) + nameOverrides
        return entries.map { FrameSearchRepository.Document(it.frame.id, frameText(it.frame, it.definition, canonicalNames)) }
    }

    private fun activeFrames(snapshot: MemorySnapshot, ids: List<Frame.Id>): List<FrameReadRepository.Entry> {
        if (ids.isEmpty()) return emptyList()
        return frames.get(snapshot, ids, includeQuotes = false).frames.also {
            check(it.map { entry -> entry.frame.id } == ids) { "The search index references an inactive or missing Frame" }
        }
    }

    private fun canonicalNames(snapshot: MemorySnapshot, entries: List<FrameReadRepository.Entry>): Map<Entity.Id, String> =
        names.canonicalNames(snapshot, entries.flatMapTo(hashSetOf()) { it.frame.referencedEntityIds })

    private fun frameText(frame: Frame, definition: FrameDefinition, canonicalNames: Map<Entity.Id, String>): String = buildString {
        append(definition.name.replace('_', ' ')); append(": "); append(definition.description)
        for ((role, values) in frame.roleValues.entries.sortedBy { it.key.value }) {
            append('\n'); append(role.value.replace('_', ' ')); append(" (")
            append(definition.roles.getValue(role).description); append("): ")
            append(values.joinToString("; ") { value ->
                when (value) {
                    is Frame.RoleValue.EntityReference -> canonicalNames.getValue(value.entityId)
                    is Frame.RoleValue.Text -> value.value
                    is Frame.RoleValue.Integer -> value.value.toString()
                }
            })
        }
    }

    private fun hasCurrentVector(id: Frame.Id): Boolean = exists("""
        SELECT EXISTS (
            SELECT 1 FROM semantic_memory_frame_search_items i
            JOIN semantic_memory_frame_search_banks b ON b.namespace = i.namespace AND b.generation = i.indexed_generation
            WHERE i.namespace = ? AND i.frame_id = ?
        )
    """.trimIndent()) { setString(1, namespace.value); setString(2, id.value) }

    private fun hasMissingVectors(generation: Long): Boolean = exists("""
        SELECT EXISTS (
            SELECT 1 FROM semantic_memory_frame_search_items WHERE namespace = ? AND indexed_generation < ?
        )
    """.trimIndent()) { setString(1, namespace.value); setLong(2, generation) }

    private fun put(frameId: Frame.Id, generation: Long, embedding: MemoryEmbedding, onlyMissing: Boolean): Int {
        val missing = if (onlyMissing) "WHERE item.indexed_generation < EXCLUDED.indexed_generation" else ""
        return connection.prepareStatement("""
            WITH ready AS (
                INSERT INTO semantic_memory_frame_search_items AS item (namespace, frame_id, indexed_generation)
                VALUES (?, ?, ?) ON CONFLICT (namespace, frame_id) DO UPDATE
                SET indexed_generation = EXCLUDED.indexed_generation $missing
                RETURNING namespace, frame_id
            )
            INSERT INTO semantic_memory_frame_search_vectors (generation, namespace, frame_id, embedding)
            SELECT ?, namespace, frame_id, ?::halfvec FROM ready
            ON CONFLICT (generation, frame_id) DO UPDATE SET embedding = EXCLUDED.embedding
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, frameId.value)
            statement.setLong(3, generation)
            statement.setLong(4, generation)
            statement.setString(5, embedding.values.asHalfvec())
            statement.executeUpdate().also { check(it == 1 || (onlyMissing && it == 0)) { "A published Frame must have a search vector" } }
        }
    }

    private fun exists(sql: String, bind: PreparedStatement.() -> Unit): Boolean = connection.prepareStatement(sql).use { statement ->
        statement.bind()
        statement.executeQuery().use { rows -> check(rows.next()); rows.getBoolean(1) }
    }

    private fun PreparedStatement.frameIds(): List<Frame.Id> = executeQuery().use { rows ->
        buildList { while (rows.next()) add(Frame.Id(rows.getString(1))) }
    }

    data class RenameDocuments(val documents: List<FrameSearchRepository.Document>, val warning: MemoryWriteWarning? = null)
}

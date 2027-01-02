package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.semantic.DuplicateMemoryRecordException
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntityRepository
import com.gromozeka.domain.model.memory.semantic.EntitySearchHit
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.memory.semantic.entityNameKey
import java.sql.Connection

internal class PostgresSemanticEntityNames(private val connection: Connection) {
    fun find(snapshot: MemorySnapshot, id: Entity.Id): Entity.State? = connection.prepareStatement("""
        WITH requested_entity AS MATERIALIZED (
            SELECT e.namespace, e.entity_id, e.created_in_revision, (
                SELECT r.recorded_at FROM semantic_memory_revisions r
                WHERE r.namespace = e.namespace AND r.number = e.created_in_revision
            ) AS recorded_at
            FROM semantic_memory_entities e
            WHERE e.namespace = ? AND e.entity_id = ? AND e.created_in_revision <= ?
        )
        SELECT e.created_in_revision, e.recorded_at, slots.name_slot, n.display_name, n.from_revision
        FROM requested_entity e
        CROSS JOIN generate_series(0, ${Entity.MAX_ENTITY_ALIASES}) AS slots(name_slot)
        LEFT JOIN LATERAL (
            SELECT n.display_name, n.from_revision, n.to_revision
            FROM semantic_memory_entity_names n
            WHERE n.namespace = e.namespace AND n.entity_id = e.entity_id AND n.name_slot = slots.name_slot
                AND n.from_revision <= ?
            ORDER BY n.from_revision DESC LIMIT 1
        ) n ON n.to_revision IS NULL OR ? < n.to_revision
        ORDER BY slots.name_slot
    """.trimIndent()).use { statement ->
        statement.setString(1, snapshot.namespace.value)
        statement.setString(2, id.value)
        statement.setLong(3, snapshot.revision)
        statement.setLong(4, snapshot.revision)
        statement.setLong(5, snapshot.revision)
        statement.executeQuery().use readNames@ { rows ->
            if (!rows.next()) return@readNames null
            val canonicalName = checkNotNull(rows.getString("display_name")) { "An Entity must have a canonical name" }
            val entity = Entity(snapshot.namespace, id, rows.getLong("created_in_revision"))
            val createdAt = rows.getTimestamp("recorded_at").toKotlinInstant()
            val fromRevision = rows.getLong("from_revision")
            val aliases = buildSet { while (rows.next()) rows.getString("display_name")?.let(::add) }
            Entity.State(entity, canonicalName, aliases, fromRevision, createdAt)
        }
    }

    fun canonicalNames(snapshot: MemorySnapshot, ids: Set<Entity.Id>): Map<Entity.Id, String> {
        if (ids.isEmpty()) return emptyMap()
        return connection.prepareStatement("""
            SELECT ids.entity_id, canonical.display_name
            FROM unnest(?::text[]) AS ids(entity_id)
            CROSS JOIN LATERAL (
                SELECT display_name, to_revision FROM semantic_memory_entity_names n
                WHERE n.namespace = ? AND n.entity_id = ids.entity_id AND n.name_slot = 0 AND n.from_revision <= ?
                ORDER BY n.from_revision DESC LIMIT 1
            ) canonical
            WHERE canonical.to_revision IS NULL OR ? < canonical.to_revision
        """.trimIndent()).use { statement ->
            statement.setString(2, snapshot.namespace.value)
            statement.setLong(3, snapshot.revision)
            statement.setLong(4, snapshot.revision)
            connection.createArrayOf("text", ids.map { it.value }.toTypedArray()).useSqlArray { values ->
                statement.setArray(1, values)
                statement.executeQuery().use { rows ->
                    buildMap { while (rows.next()) put(Entity.Id(rows.getString(1)), rows.getString(2)) }
                        .also { check(it.keys == ids) { "A Frame references an Entity without a canonical name on the selected revision" } }
                }
            }
        }
    }

    fun search(snapshot: MemorySnapshot, nameKey: String, limit: Int, current: Boolean): EntityRepository.SearchResult {
        if (snapshot.revision == 0L) return EntityRepository.SearchResult(snapshot, emptyList())
        val visibleName = if (current) "n.to_revision IS NULL" else "n.from_revision <= ? AND (n.to_revision IS NULL OR ? < n.to_revision)"
        val matches = connection.prepareStatement("""
            WITH matches AS MATERIALIZED (
                SELECT n.namespace, n.entity_id, n.name_slot = 0 AS is_canonical
                FROM semantic_memory_entity_names n
                WHERE n.namespace = ? AND md5(n.name_key) = md5(?::text) AND n.name_key = ? AND $visibleName
                ORDER BY (n.name_slot = 0) DESC, n.entity_id COLLATE "C"
                LIMIT ?
            )
            SELECT m.entity_id, m.is_canonical, canonical.display_name
            FROM matches m
            LEFT JOIN LATERAL (
                SELECT n.display_name, n.to_revision
                FROM semantic_memory_entity_names n
                WHERE n.namespace = m.namespace AND n.entity_id = m.entity_id AND n.name_slot = 0 AND n.from_revision <= ?
                ORDER BY n.from_revision DESC LIMIT 1
            ) canonical ON canonical.to_revision IS NULL OR ? < canonical.to_revision
            ORDER BY m.is_canonical DESC, m.entity_id COLLATE "C"
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setString(2, nameKey)
            statement.setString(3, nameKey)
            var index = 4
            if (!current) {
                statement.setLong(index++, snapshot.revision)
                statement.setLong(index++, snapshot.revision)
            }
            statement.setInt(index++, limit)
            statement.setLong(index++, snapshot.revision)
            statement.setLong(index, snapshot.revision)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) {
                    add(EntitySearchHit(
                        Entity.Id(rows.getString("entity_id")),
                        checkNotNull(rows.getString("display_name")) { "A matched Entity must have a canonical name" },
                        if (rows.getBoolean("is_canonical")) EntitySearchHit.Match.EXACT_CANONICAL_NAME else EntitySearchHit.Match.EXACT_ALIAS,
                    ))
                }
            } }
        }
        return EntityRepository.SearchResult(snapshot, matches)
    }

    fun requireAvailableCanonicalName(snapshot: MemorySnapshot, nameKey: String, except: Entity.Id? = null) {
        val existingId = connection.prepareStatement("""
            SELECT entity_id FROM semantic_memory_entity_names
            WHERE namespace = ? AND md5(name_key) = md5(?::text) AND name_key = ? AND name_slot = 0
                AND to_revision IS NULL AND entity_id IS DISTINCT FROM ?
            LIMIT 1
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setString(2, nameKey)
            statement.setString(3, nameKey)
            statement.setString(4, except?.value)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
        if (existingId != null) {
            throw DuplicateMemoryRecordException(snapshot, DuplicateMemoryRecordException.RecordType.ENTITY, existingId)
        }
    }

    fun insert(snapshot: MemorySnapshot, id: Entity.Id, canonicalName: String, aliases: Set<String>) {
        val names = listOf(canonicalName) + aliases.sorted()
        connection.prepareStatement("""
            INSERT INTO semantic_memory_entity_names (namespace, entity_id, name_slot, display_name, name_key, from_revision)
            VALUES (?, ?, ?, ?, ?, ?)
        """.trimIndent()).use { statement ->
            names.forEachIndexed { slot, name ->
                statement.setString(1, snapshot.namespace.value)
                statement.setString(2, id.value)
                statement.setInt(3, slot)
                statement.setString(4, name)
                statement.setString(5, name.entityNameKey())
                statement.setLong(6, snapshot.revision)
                statement.addBatch()
            }
            val counts = statement.executeBatch()
            check(counts.size == names.size && counts.all { it == 1 || it == java.sql.Statement.SUCCESS_NO_INFO }) {
                "Memory publication must insert every Entity name"
            }
        }
    }

    fun renamedIn(snapshot: MemorySnapshot): Entity.Id? = connection.prepareStatement("""
        SELECT n.entity_id FROM semantic_memory_entity_names n
        JOIN semantic_memory_entities e USING (namespace, entity_id)
        WHERE n.namespace = ? AND n.from_revision = ? AND n.name_slot = 0 AND e.created_in_revision < n.from_revision
        LIMIT 2
    """.trimIndent()).use { statement ->
        statement.setString(1, snapshot.namespace.value)
        statement.setLong(2, snapshot.revision)
        statement.executeQuery().use { rows ->
            if (!rows.next()) null else Entity.Id(rows.getString(1)).also {
                check(!rows.next()) { "A revision may rename at most one Entity" }
            }
        }
    }

    fun rename(snapshot: MemorySnapshot, current: Entity.State, canonicalName: String, nameKey: String) {
        connection.prepareStatement("""
            UPDATE semantic_memory_entity_names SET to_revision = ?
            WHERE namespace = ? AND entity_id = ? AND to_revision IS NULL
                AND (name_slot = 0 OR name_key = ?)
        """.trimIndent()).use { statement ->
            statement.setLong(1, snapshot.revision)
            statement.setString(2, snapshot.namespace.value)
            statement.setString(3, current.entity.id.value)
            statement.setString(4, nameKey)
            val promotedAlias = current.aliases.any { it.entityNameKey() == nameKey }
            check(statement.executeUpdate() == if (promotedAlias) 2 else 1) {
                "Entity rename must close its canonical name and any promoted alias"
            }
        }
        insert(snapshot, current.entity.id, canonicalName, aliases = emptySet())
    }

    fun writtenEntity(snapshot: MemorySnapshot, id: Entity.Id): EntityRepository.WriteResult =
        EntityRepository.WriteResult(snapshot, checkNotNull(find(snapshot, id)), changed = true)
}

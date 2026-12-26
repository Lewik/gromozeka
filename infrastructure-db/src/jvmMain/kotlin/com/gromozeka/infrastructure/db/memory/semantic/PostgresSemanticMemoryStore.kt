package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.DuplicateMemoryRecordException
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntityRepository
import com.gromozeka.domain.model.memory.semantic.EntitySearchHit
import com.gromozeka.domain.model.memory.semantic.MemoryRevision
import com.gromozeka.domain.model.memory.semantic.MemoryRevisionRepository
import com.gromozeka.domain.model.memory.semantic.MemoryRevisionUndoRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.memory.semantic.entityNameKey
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import javax.sql.DataSource
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service

@Service
class PostgresSemanticMemoryStore internal constructor(
    private val dataSource: DataSource,
    private val clock: Clock,
) : EntityRepository, AssertionRepository, MemoryRevisionRepository, MemoryRevisionUndoRepository {
    @Autowired
    constructor(dataSource: DataSource) : this(dataSource, Clock.System)

    override suspend fun create(
        namespace: MemoryNamespace,
        id: Entity.Id,
        canonicalName: String,
        aliases: Set<String>,
        actor: MemoryRevision.Actor,
    ): EntityRepository.WriteResult = write(namespace) { head ->
        val current = MemorySnapshot(namespace, head?.number ?: 0)
        val revisions = PostgresSemanticRevisions(this, namespace)
        val revision = revisions.next(clock.now(), actor)
        val number = revision.number
        val version = Entity.Version(namespace, id, canonicalName, aliases, fromRevision = number)
        rejectDuplicateEntityName(current, canonicalName.entityNameKey())
        revisions.publish(revision)
        prepareStatement("""
            INSERT INTO semantic_memory_entities (namespace, entity_id, created_in_revision) VALUES (?, ?, ?)
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, id.value)
            statement.setLong(3, number)
            check(statement.executeUpdate() == 1) { "Entity creation must insert one identity" }
        }
        insertVersion(version)
        writtenEntity(MemorySnapshot(namespace, number), id)
    }

    override suspend fun rename(
        namespace: MemoryNamespace,
        id: Entity.Id,
        canonicalName: String,
        actor: MemoryRevision.Actor,
    ): EntityRepository.WriteResult = write(namespace) { head ->
        val snapshot = MemorySnapshot(namespace, head?.number ?: 0)
        val current = requireNotNull(findEntity(snapshot, id)) { "Entity not found in this memory bank" }
        if (current.canonicalName == canonicalName) {
            return@write EntityRepository.WriteResult(snapshot, current, changed = false)
        }
        val revisions = PostgresSemanticRevisions(this, namespace)
        val revision = revisions.next(clock.now(), actor)
        val number = revision.number
        val newNameKey = canonicalName.entityNameKey()
        val aliases = current.aliases.filterNot { it.entityNameKey() == newNameKey }.toSet()
        val version = Entity.Version(namespace, id, canonicalName, aliases, fromRevision = number)
        rejectDuplicateEntityName(snapshot, newNameKey, except = id)

        revisions.publish(revision)
        prepareStatement("""
            UPDATE semantic_memory_entity_versions SET to_revision = ?
            WHERE namespace = ? AND entity_id = ? AND from_revision = ? AND to_revision IS NULL
        """.trimIndent()).use { statement ->
            statement.setLong(1, number)
            statement.setString(2, namespace.value)
            statement.setString(3, id.value)
            statement.setLong(4, current.fromRevision)
            check(statement.executeUpdate() == 1) { "Entity rename must close exactly one current version" }
        }
        insertVersion(version)
        writtenEntity(MemorySnapshot(namespace, number), id)
    }

    override suspend fun record(
        namespace: MemoryNamespace,
        recording: AssertionRepository.Recording,
        actor: MemoryRevision.Actor,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ): AssertionRepository.WriteResult = write(namespace) { head ->
        val current = MemorySnapshot(namespace, head?.number ?: 0)
        val revisions = PostgresSemanticRevisions(this, namespace)
        val revision = revisions.next(clock.now(), actor)
        val snapshot = MemorySnapshot(namespace, revision.number)
        val records = PostgresSemanticAssertionRecords(this)
        val evidence = records.prepare(current, snapshot.revision, recording)
        validateEvidence(evidence)
        records.rejectDuplicateEvidence(current, evidence)
        revisions.publish(revision)
        records.insert(evidence)
        AssertionRepository.WriteResult(snapshot, evidence)
    }

    override suspend fun change(
        namespace: MemoryNamespace,
        request: AssertionRepository.ChangeRequest,
        actor: MemoryRevision.Actor,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ): AssertionRepository.ChangeResult = write(namespace) { head ->
        val current = MemorySnapshot(namespace, head?.number ?: 0)
        val records = PostgresSemanticAssertionRecords(this)
        records.changeFor(current, request.targetAssertionId)?.let { previous ->
            if (request is AssertionRepository.ChangeRequest.Retract && previous.replacementAssertionId == null) {
                return@write AssertionRepository.ChangeResult(previous, applied = false)
            }
            throw IllegalArgumentException("Assertion is no longer active in this memory bank")
        }
        val revisions = PostgresSemanticRevisions(this, namespace)
        val publication = revisions.next(clock.now(), actor)
        val revision = publication.number
        val replacement = (request as? AssertionRepository.ChangeRequest.Revise)?.let {
            records.prepare(current, revision, it.replacement).also { evidence ->
                validateEvidence(evidence)
                records.rejectDuplicateEvidence(current, evidence)
            }
        }
        val excerpt = (request as? AssertionRepository.ChangeRequest.Retract)?.evidence?.let {
            records.prepareExcerpt(current, revision, it).also { excerpt ->
                records.rejectDuplicateSource(current, excerpt.source)
            }
        }
        val change = Assertion.Change(
            namespace, request.targetAssertionId, revision,
            replacementAssertionId = replacement?.assertion?.id, sourceAnchor = excerpt?.anchor,
        )
        revisions.publish(publication)
        replacement?.let(records::insert)
        records.insertChange(change, excerpt)
        AssertionRepository.ChangeResult(change, applied = true)
    }

    override suspend fun undo(expected: MemorySnapshot, actor: MemoryRevision.Actor): MemoryRevision.UndoResult =
        write(expected.namespace) { head ->
            require(expected.revision > 0 && head?.number == expected.revision) {
                "Undo requires the current live revision of this memory bank"
            }
            val revisions = PostgresSemanticRevisions(this, expected.namespace)
            removeRevisionContents(expected)
            revisions.markUndone(expected, clock.now(), actor)
            val current = revisions.find(MemorySnapshot.Selection())?.number ?: 0
            MemoryRevision.UndoResult(expected.revision, MemorySnapshot(expected.namespace, current))
        }

    override suspend fun list(
        snapshot: MemorySnapshot,
        entityId: Entity.Id,
        limit: Int,
        after: AssertionRepository.Position?,
    ): List<Assertion.Evidence> = read(snapshot) { PostgresSemanticAssertionRecords(this).list(snapshot, entityId, limit, after) }

    override suspend fun findRevision(namespace: MemoryNamespace, selection: MemorySnapshot.Selection): MemoryRevision? =
        withContext(Dispatchers.IO) { dataSource.connection.use { PostgresSemanticRevisions(it, namespace).find(selection) } }

    override suspend fun find(snapshot: MemorySnapshot, id: Entity.Id): Entity.State? = read(snapshot) { findEntity(snapshot, id) }

    override suspend fun search(snapshot: MemorySnapshot, query: String, limit: Int): List<EntitySearchHit> = read(snapshot) {
        prepareStatement(SEARCH_SQL).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setLong(2, snapshot.revision)
            statement.setString(3, query.entityNameKey())
            statement.setInt(4, limit)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(EntitySearchHit(rows.toEntity(), rows.toMatch())) }
            }
        }
    }

    private suspend fun <T> read(snapshot: MemorySnapshot, operation: Connection.() -> T): T =
        transaction(Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) { connection ->
            // Check availability and read the records in the same database snapshot as an Undo can remove them.
            if (snapshot.revision > 0) {
                val selected = PostgresSemanticRevisions(connection, snapshot.namespace)
                    .find(MemorySnapshot.Selection(revision = snapshot.revision))
                require(selected != null) { "Memory revision does not exist in this bank" }
            }
            connection.operation()
        }

    private suspend fun <T> write(namespace: MemoryNamespace, operation: Connection.(MemoryRevision?) -> T): T =
        transaction(Connection.TRANSACTION_READ_COMMITTED, readOnly = false) { connection ->
            // A writer waiting for the bank lock must read the head after the preceding writer commits.
            connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").use { statement ->
                statement.setString(1, "semantic-memory:${namespace.value}")
                statement.executeQuery().use { check(it.next()) }
            }
            currentCoroutineContext().ensureActive()
            val head = PostgresSemanticRevisions(connection, namespace).find(MemorySnapshot.Selection())
            connection.operation(head)
        }

    private suspend fun <T> transaction(isolation: Int, readOnly: Boolean, operation: suspend (Connection) -> T): T =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                connection.transactionIsolation = isolation
                connection.isReadOnly = readOnly
                connection.autoCommit = false
                try {
                    ensureActive()
                    val result = operation(connection)
                    ensureActive()
                    connection.commit()
                    result
                } catch (error: Throwable) {
                    try {
                        connection.rollback()
                    } catch (rollbackFailure: Exception) {
                        error.addSuppressed(rollbackFailure)
                    }
                    throw error
                }
            }
        }

    private fun Connection.rejectDuplicateEntityName(snapshot: MemorySnapshot, nameKey: String, except: Entity.Id? = null) {
        val existingId = prepareStatement("""
            SELECT entity_id
            FROM semantic_memory_entity_versions
            WHERE namespace = ? AND to_revision IS NULL AND canonical_name_key COLLATE "C" = ?
                AND entity_id IS DISTINCT FROM ?
            ORDER BY from_revision, entity_id LIMIT 1
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setString(2, nameKey)
            statement.setString(3, except?.value)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
        if (existingId != null) {
            throw DuplicateMemoryRecordException(snapshot, DuplicateMemoryRecordException.RecordType.ENTITY, existingId)
        }
    }

    private fun Connection.insertVersion(version: Entity.Version) {
        prepareStatement("""
            INSERT INTO semantic_memory_entity_versions (
                namespace, entity_id, canonical_name, aliases, canonical_name_key, alias_keys, from_revision
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()).use { statement ->
            val aliases = version.aliases.sorted()
            createArrayOf("text", aliases.toTypedArray()).useSqlArray { aliasValues ->
                createArrayOf("text", aliases.map(String::entityNameKey).toTypedArray()).useSqlArray { aliasKeys ->
                    statement.setString(1, version.namespace.value)
                    statement.setString(2, version.entityId.value)
                    statement.setString(3, version.canonicalName)
                    statement.setArray(4, aliasValues)
                    statement.setString(5, version.canonicalName.entityNameKey())
                    statement.setArray(6, aliasKeys)
                    statement.setLong(7, version.fromRevision)
                    check(statement.executeUpdate() == 1) { "Memory publication must insert one Entity version" }
                }
            }
        }
    }

    private fun Connection.writtenEntity(snapshot: MemorySnapshot, id: Entity.Id): EntityRepository.WriteResult =
        EntityRepository.WriteResult(snapshot, checkNotNull(findEntity(snapshot, id)), changed = true)

    private fun Connection.findEntity(snapshot: MemorySnapshot, id: Entity.Id): Entity.State? =
        prepareStatement("SELECT * FROM semantic_memory_entities_at(?, ?) WHERE entity_id = ?").use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setLong(2, snapshot.revision)
            statement.setString(3, id.value)
            statement.executeQuery().use { rows ->
                if (!rows.next()) null else rows.toEntity().also {
                    check(!rows.next()) { "An Entity has overlapping versions at the requested revision" }
                }
            }
        }

    private fun ResultSet.toEntity() = Entity.State(
        entity = Entity(MemoryNamespace(getString("namespace")), Entity.Id(getString("entity_id")), getLong("created_in_revision")),
        canonicalName = getString("canonical_name"),
        aliases = getArray("aliases").useSqlArray { (it.array as Array<*>).map { value -> value as String }.toSet() },
        fromRevision = getLong("from_revision"),
        createdAt = getTimestamp("created_at").toKotlinInstant(),
    )

    private fun ResultSet.toMatch(): EntitySearchHit.Match = when (getInt("match_rank")) {
        0 -> EntitySearchHit.Match.EXACT_CANONICAL_NAME
        1 -> EntitySearchHit.Match.EXACT_ALIAS
        2, 3 -> EntitySearchHit.Match.PREFIX
        4 -> EntitySearchHit.Match.SUBSTRING
        else -> error("Unknown Entity search rank")
    }

    private companion object {
        const val SEARCH_SQL = """
            SELECT e.*, ranking.match_rank
            FROM semantic_memory_entities_at(?, ?) AS e
            CROSS JOIN (SELECT ?::text COLLATE "C" AS value) AS needle
            CROSS JOIN LATERAL (
                SELECT min(CASE
                    WHEN name_key = needle.value THEN priority
                    WHEN strpos(name_key, needle.value) = 1 THEN 2 + priority
                    WHEN strpos(name_key, needle.value) > 1 THEN 4
                END) AS match_rank
                FROM (
                    SELECT e.canonical_name_key COLLATE "C" AS name_key, 0 AS priority
                    UNION ALL
                    SELECT alias_key COLLATE "C", 1 FROM unnest(e.alias_keys) AS labels(alias_key)
                ) AS names
            ) AS ranking
            WHERE ranking.match_rank IS NOT NULL
            ORDER BY ranking.match_rank, e.canonical_name_key COLLATE "C", e.entity_id COLLATE "C"
            LIMIT ?
        """
    }
}

internal inline fun <T> java.sql.Array.useSqlArray(block: (java.sql.Array) -> T): T = try {
    block(this)
} finally {
    free()
}

// PostgreSQL stores microseconds. Rounding a cutoff up could include a future publication.
internal fun Instant.floorToSqlTimestamp(): Timestamp = Timestamp.from(
    java.time.Instant.ofEpochSecond(epochSeconds, nanosecondsOfSecond / 1_000 * 1_000L),
)

internal fun Timestamp.toKotlinInstant(): Instant = toInstant().let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }

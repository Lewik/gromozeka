package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntityRepository
import com.gromozeka.domain.model.memory.semantic.MemoryRevision
import com.gromozeka.domain.model.memory.semantic.MemoryRevisionUndoRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.memory.semantic.entityNameKey
import java.sql.Connection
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
) : EntityRepository, AssertionRepository, AssertionSearchRepository, MemoryRevisionUndoRepository {
    @Autowired
    constructor(dataSource: DataSource) : this(dataSource, Clock.System)

    override suspend fun create(
        namespace: MemoryNamespace,
        id: Entity.Id,
        canonicalName: String,
        aliases: Set<String>,
        actor: MemoryRevision.Actor,
    ): EntityRepository.WriteResult = write(namespace) { head ->
        Entity.requireValidNames(canonicalName, aliases)
        val names = PostgresSemanticEntityNames(this)
        val current = MemorySnapshot(namespace, head?.number ?: 0)
        names.requireAvailableCanonicalName(current, canonicalName.entityNameKey())
        val revisions = PostgresSemanticRevisions(this, namespace)
        val revision = revisions.next(clock.now(), actor)
        val snapshot = MemorySnapshot(namespace, revision.number)
        revisions.publish(revision)
        prepareStatement("""
            INSERT INTO semantic_memory_entities (namespace, entity_id, created_in_revision) VALUES (?, ?, ?)
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setString(2, id.value)
            statement.setLong(3, snapshot.revision)
            check(statement.executeUpdate() == 1) { "Entity creation must insert one identity" }
        }
        names.insert(snapshot, id, canonicalName, aliases)
        names.writtenEntity(snapshot, id)
    }

    override suspend fun rename(
        namespace: MemoryNamespace,
        id: Entity.Id,
        canonicalName: String,
        actor: MemoryRevision.Actor,
    ): EntityRepository.WriteResult = write(namespace) { head ->
        Entity.requireValidName(canonicalName)
        val names = PostgresSemanticEntityNames(this)
        val snapshot = MemorySnapshot(namespace, head?.number ?: 0)
        val current = requireNotNull(names.find(snapshot, id)) { "Entity not found in this memory bank" }
        if (current.canonicalName == canonicalName) {
            return@write EntityRepository.WriteResult(snapshot, current, changed = false)
        }
        val nameKey = canonicalName.entityNameKey()
        names.requireAvailableCanonicalName(snapshot, nameKey, except = id)
        val revisions = PostgresSemanticRevisions(this, namespace)
        val revision = revisions.next(clock.now(), actor)
        val updated = MemorySnapshot(namespace, revision.number)
        revisions.publish(revision)
        names.rename(updated, current, canonicalName, nameKey)
        names.writtenEntity(updated, id)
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
        val prepared = records.prepare(current, snapshot.revision, recording)
        validateEvidence(prepared.evidence)
        records.rejectDuplicateEvidence(current, prepared)
        revisions.publish(revision)
        records.insert(prepared)
        AssertionRepository.WriteResult(snapshot, prepared.evidence)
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
            records.prepare(current, revision, it.replacement).also { prepared ->
                validateEvidence(prepared.evidence)
                records.rejectDuplicateEvidence(current, prepared)
            }
        }
        val excerpt = (request as? AssertionRepository.ChangeRequest.Retract)?.evidence?.let {
            records.prepareExcerpt(current, revision, it).also { excerpt ->
                records.rejectDuplicateSource(current, excerpt.source)
            }
        }
        val change = Assertion.Change(
            namespace, request.targetAssertionId, revision,
            replacementAssertionId = replacement?.evidence?.assertion?.id, sourceAnchor = excerpt?.anchor,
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
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        entityId: Entity.Id,
        limit: Int,
        after: AssertionRepository.Position?,
    ): AssertionRepository.ListResult = readSelectedSnapshot(namespace, selection) { snapshot ->
        if (snapshot.revision == 0L) return@readSelectedSnapshot AssertionRepository.ListResult(snapshot, emptyList())
        val latest = MemorySnapshot.Selection()
        val current = selection == latest || PostgresSemanticRevisions(this, namespace).find(latest)?.number == snapshot.revision
        val page = PostgresSemanticAssertionRecords(this).list(snapshot, entityId, limit, after, current)
        AssertionRepository.ListResult(snapshot, page)
    }

    internal suspend fun findRevision(namespace: MemoryNamespace, selection: MemorySnapshot.Selection): MemoryRevision? =
        withContext(Dispatchers.IO) { dataSource.connection.use { PostgresSemanticRevisions(it, namespace).find(selection) } }

    override suspend fun find(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        id: Entity.Id,
    ): EntityRepository.FindResult = readSelectedSnapshot(namespace, selection) { snapshot ->
        EntityRepository.FindResult(snapshot, PostgresSemanticEntityNames(this).find(snapshot, id))
    }

    override suspend fun search(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        nameKey: String,
        limit: Int,
    ): EntityRepository.SearchResult = readSelectedSnapshot(namespace, selection) { snapshot ->
        PostgresSemanticEntityNames(this).search(snapshot, nameKey, limit, current = selection == MemorySnapshot.Selection())
    }

    override suspend fun searchAssertions(
        namespace: MemoryNamespace,
        model: AssertionSearchRepository.Model,
        query: List<Float>,
    ): AssertionSearchRepository.Result = transaction(Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) { connection ->
        // Keep the selected search generation valid until the matching evidence has been read.
        connection.createStatement().use { it.execute("LOCK TABLE ONLY semantic_memory_assertion_search_vectors IN ACCESS SHARE MODE") }
        val latest = MemorySnapshot.Selection()
        val snapshot = latest.resolve(namespace) { PostgresSemanticRevisions(connection, namespace).find(latest) }
        PostgresSemanticAssertionSearch(connection, namespace).search(snapshot, model, query)
    }

    override suspend fun nextAssertionSearchBatch(
        namespace: MemoryNamespace,
        model: AssertionSearchRepository.Model,
    ): AssertionSearchRepository.Batch? = write(namespace) {
        PostgresSemanticAssertionSearch(this, namespace).nextBatch(model)
    }

    override suspend fun publishAssertionSearchBatch(batch: AssertionSearchRepository.Batch, vectors: List<List<Float>>) {
        write(batch.namespace) { PostgresSemanticAssertionSearch(this, batch.namespace).publish(batch, vectors) }
    }

    private suspend fun <T> readSelectedSnapshot(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        operation: Connection.(MemorySnapshot) -> T,
    ): T = transaction(Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) { connection ->
        val snapshot = selection.resolve(namespace) { PostgresSemanticRevisions(connection, namespace).find(selection) }
        connection.operation(snapshot)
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

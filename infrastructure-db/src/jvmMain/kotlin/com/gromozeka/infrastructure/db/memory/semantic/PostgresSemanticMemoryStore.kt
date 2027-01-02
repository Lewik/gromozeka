package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntityRepository
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository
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
) : EntityRepository, AssertionRepository, AssertionSearchRepository, FrameReadRepository, MemoryRevisionUndoRepository {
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
        embedder: AssertionSearchRepository.QuoteEmbedder,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ): AssertionRepository.WriteResult {
        val quote = quoteForPublication(namespace, recording, validateEvidence)
        val embedding = embedder.embedQuote(quote)
        return write(namespace) { head ->
            val current = MemorySnapshot(namespace, head?.number ?: 0)
            val revisions = PostgresSemanticRevisions(this, namespace)
            val revision = revisions.next(clock.now(), actor)
            val records = PostgresSemanticAssertionRecords(this)
            val prepared = records.preparePublication(current, revision.number, recording, validateEvidence)
            check(prepared.evidence.quote == quote) { "Assertion quote changed before publication" }
            val search = PostgresSemanticAssertionSearch(this, namespace)
            val generation = search.generationForWrite(embedding.model)
            revisions.publish(revision)
            records.insert(prepared)
            search.add(prepared.evidence.assertion.id, generation, embedding)
            AssertionRepository.WriteResult(MemorySnapshot(namespace, revision.number), prepared.evidence)
        }
    }

    override suspend fun change(
        namespace: MemoryNamespace,
        request: AssertionRepository.ChangeRequest,
        actor: MemoryRevision.Actor,
        embedder: AssertionSearchRepository.QuoteEmbedder,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ): AssertionRepository.ChangeResult {
        val quote = (request as? AssertionRepository.ChangeRequest.Revise)?.let {
            quoteForPublication(namespace, it.replacement, validateEvidence, it.targetAssertionId)
        }
        val embedding = quote?.let { embedder.embedQuote(it) }
        return write(namespace) { head ->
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
                records.preparePublication(current, revision, it.replacement, validateEvidence).also { prepared ->
                    check(prepared.evidence.quote == quote) { "Replacement quote changed before publication" }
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
            val search = PostgresSemanticAssertionSearch(this, namespace)
            revisions.publish(publication)
            if (replacement != null) {
                val vector = checkNotNull(embedding)
                val generation = search.generationForWrite(vector.model)
                records.insert(replacement)
                search.add(replacement.evidence.assertion.id, generation, vector)
            }
            records.insertChange(change, excerpt)
            search.remove(change.targetAssertionId)
            AssertionRepository.ChangeResult(change, applied = true)
        }
    }

    override suspend fun undo(
        expected: MemorySnapshot,
        actor: MemoryRevision.Actor,
        embedder: AssertionSearchRepository.QuoteEmbedder,
    ): MemoryRevision.UndoResult {
        val restored = readSelectedSnapshot(expected.namespace, MemorySnapshot.Selection()) { current ->
            requireUndoHead(expected, current.revision)
            val records = PostgresSemanticAssertionRecords(this)
            records.restoredByUndo(expected)?.let { id ->
                AssertionSearchRepository.Excerpt(id, records.loadById(current, listOf(id)).single().quote)
            }
        }
        val embedding = restored?.let { embedder.embedQuote(it.quote) }
        return write(expected.namespace) { head ->
            requireUndoHead(expected, head?.number ?: 0)
            val revisions = PostgresSemanticRevisions(this, expected.namespace)
            val records = PostgresSemanticAssertionRecords(this)
            val search = PostgresSemanticAssertionSearch(this, expected.namespace)
            check(records.restoredByUndo(expected) == restored?.assertionId) { "Undo target changed before publication" }
            val generation = embedding?.let { search.generationForWrite(it.model) }
            removeRevisionContents(expected)
            revisions.markUndone(expected, clock.now(), actor)
            if (restored != null) search.add(restored.assertionId, checkNotNull(generation), checkNotNull(embedding))
            val current = revisions.find(MemorySnapshot.Selection())?.number ?: 0
            MemoryRevision.UndoResult(expected.revision, MemorySnapshot(expected.namespace, current))
        }
    }

    private fun requireUndoHead(expected: MemorySnapshot, currentRevision: Long) {
        require(expected.revision > 0 && currentRevision == expected.revision) {
            "Undo requires the current live revision of this memory bank"
        }
    }

    private suspend fun quoteForPublication(
        namespace: MemoryNamespace,
        recording: AssertionRepository.Recording,
        validateEvidence: (Assertion.Evidence) -> Unit,
        revisedId: Assertion.Id? = null,
    ): String = readSelectedSnapshot(namespace, MemorySnapshot.Selection()) { head ->
        val records = PostgresSemanticAssertionRecords(this)
        if (revisedId != null) {
            require(records.changeFor(head, revisedId) == null) { "Assertion is no longer active in this memory bank" }
        }
        records.preparePublication(head, Math.incrementExact(head.revision), recording, validateEvidence).evidence.quote
    }

    private fun PostgresSemanticAssertionRecords.preparePublication(
        head: MemorySnapshot,
        revision: Long,
        recording: AssertionRepository.Recording,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ) = prepare(head, revision, recording).also {
        validateEvidence(it.evidence)
        rejectDuplicateEvidence(head, it)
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

    override suspend fun searchFrames(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        exact: FrameReadRepository.Exact,
        limit: Int,
        after: Frame.Id?,
    ): FrameReadRepository.Result = readSelectedSnapshot(namespace, selection) { snapshot ->
        PostgresSemanticFrameRead(this).search(snapshot, exact, limit, after)
    }

    override suspend fun getFrames(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        ids: List<Frame.Id>,
        includeQuotes: Boolean,
    ): FrameReadRepository.Result = readSelectedSnapshot(namespace, selection) { snapshot ->
        PostgresSemanticFrameRead(this).get(snapshot, ids, includeQuotes)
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

    override suspend fun prepareReindexBatch(
        namespace: MemoryNamespace,
        model: AssertionSearchRepository.Model,
    ): AssertionSearchRepository.ReindexBatch = transaction(Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) { connection ->
        PostgresSemanticAssertionSearch(connection, namespace).prepareReindexBatch(model)
    }

    override suspend fun publishReindexBatch(
        batch: AssertionSearchRepository.ReindexBatch,
        vectors: List<List<Float>>,
    ): AssertionSearchRepository.ReindexResult = write(batch.namespace) {
        PostgresSemanticAssertionSearch(this, batch.namespace).publishReindexBatch(batch, vectors)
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

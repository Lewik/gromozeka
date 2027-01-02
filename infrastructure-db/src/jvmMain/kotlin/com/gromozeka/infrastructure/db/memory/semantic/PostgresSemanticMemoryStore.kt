package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.EntityRepository
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemoryEmbedding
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
) : EntityRepository, AssertionRepository, AssertionSearchRepository, FrameReadRepository, FrameSearchRepository, MemoryRevisionUndoRepository {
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
        frameEmbedder: FrameSearchRepository.Embedder,
    ): EntityRepository.WriteResult {
        Entity.requireValidName(canonicalName)
        val nameKey = canonicalName.entityNameKey()
        val prepared = readSelectedSnapshot(namespace, MemorySnapshot.Selection()) { snapshot ->
            val names = PostgresSemanticEntityNames(this)
            val entity = requireNotNull(names.find(snapshot, id)) { "Entity not found in this memory bank" }
            if (entity.canonicalName == canonicalName) return@readSelectedSnapshot RenamePreparation(snapshot, entity, null)
            names.requireAvailableCanonicalName(snapshot, nameKey, except = id)
            RenamePreparation(snapshot, entity, PostgresSemanticFrameSearch(this, namespace).renameDocuments(snapshot, id, canonicalName))
        }
        val rename = prepared.frames ?: return EntityRepository.WriteResult(prepared.snapshot, prepared.entity, changed = false)
        val vectors = frameEmbedder.embedDocuments(rename.documents)
        return write(namespace) { head ->
            requireSameHead(prepared.snapshot, head, "Entity rename")
            val revisions = PostgresSemanticRevisions(this, namespace)
            val revision = revisions.next(clock.now(), actor)
            val updated = MemorySnapshot(namespace, revision.number)
            val names = PostgresSemanticEntityNames(this)
            revisions.publish(revision)
            names.rename(updated, prepared.entity, canonicalName, nameKey)
            PostgresSemanticFrameSearch(this, namespace).replace(rename.documents, vectors)
            names.writtenEntity(updated, id).copy(warning = rename.warning)
        }
    }

    private data class RenamePreparation(
        val snapshot: MemorySnapshot,
        val entity: Entity.State,
        val frames: PostgresSemanticFrameSearch.RenameDocuments?,
    )

    override suspend fun record(
        namespace: MemoryNamespace,
        recording: AssertionRepository.Recording,
        actor: MemoryRevision.Actor,
        quoteEmbedder: AssertionSearchRepository.QuoteEmbedder,
        frameEmbedder: FrameSearchRepository.Embedder,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ): AssertionRepository.WriteResult {
        val vectors = preparePublicationEmbeddings(namespace, recording, validateEvidence, quoteEmbedder, frameEmbedder)
        return write(namespace) { head ->
            val current = MemorySnapshot(namespace, head?.number ?: 0)
            val revisions = PostgresSemanticRevisions(this, namespace)
            val revision = revisions.next(clock.now(), actor)
            val records = PostgresSemanticAssertionRecords(this)
            val prepared = records.preparePublication(current, revision.number, recording, validateEvidence)
            verifyPublicationInputs(current, prepared.evidence, vectors.texts)
            revisions.publish(revision)
            publishAssertion(records, prepared, vectors)
            AssertionRepository.WriteResult(MemorySnapshot(namespace, revision.number), prepared.evidence)
        }
    }

    override suspend fun change(
        namespace: MemoryNamespace,
        request: AssertionRepository.ChangeRequest,
        actor: MemoryRevision.Actor,
        quoteEmbedder: AssertionSearchRepository.QuoteEmbedder,
        frameEmbedder: FrameSearchRepository.Embedder,
        validateEvidence: (Assertion.Evidence) -> Unit,
    ): AssertionRepository.ChangeResult {
        val vectors = (request as? AssertionRepository.ChangeRequest.Revise)?.let {
            preparePublicationEmbeddings(namespace, it.replacement, validateEvidence, quoteEmbedder, frameEmbedder, it.targetAssertionId)
        }
        return write(namespace) { head ->
            val current = MemorySnapshot(namespace, head?.number ?: 0)
            val records = PostgresSemanticAssertionRecords(this)
            records.changeFor(current, request.targetAssertionId)?.let { previous ->
                if (request is AssertionRepository.ChangeRequest.Retract && previous.replacementAssertionId == null) {
                    return@write AssertionRepository.ChangeResult(previous, applied = false)
                }
                throw IllegalArgumentException("Assertion is no longer active in this memory bank")
            }
            val targetFrame = records.frameOf(current, request.targetAssertionId)
            val revisions = PostgresSemanticRevisions(this, namespace)
            val publication = revisions.next(clock.now(), actor)
            val revision = publication.number
            val replacement = (request as? AssertionRepository.ChangeRequest.Revise)?.let {
                records.preparePublication(current, revision, it.replacement, validateEvidence).also { prepared ->
                    verifyPublicationInputs(current, prepared.evidence, checkNotNull(vectors).texts)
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
            if (replacement != null) publishAssertion(records, replacement, checkNotNull(vectors))
            records.insertChange(change, excerpt)
            PostgresSemanticAssertionSearch(this, namespace).remove(change.targetAssertionId)
            PostgresSemanticFrameSearch(this, namespace).removeIfInactive(targetFrame)
            AssertionRepository.ChangeResult(change, applied = true)
        }
    }

    override suspend fun undo(
        expected: MemorySnapshot,
        actor: MemoryRevision.Actor,
        quoteEmbedder: AssertionSearchRepository.QuoteEmbedder,
        frameEmbedder: FrameSearchRepository.Embedder,
    ): MemoryRevision.UndoResult {
        val prepared = readSelectedSnapshot(expected.namespace, MemorySnapshot.Selection()) { current ->
            requireUndoHead(expected, current.revision)
            val records = PostgresSemanticAssertionRecords(this)
            val frames = PostgresSemanticFrameSearch(this, expected.namespace)
            val restored = records.restoredByUndo(expected)?.let { records.loadById(current, listOf(it)).single() }
            val names = PostgresSemanticEntityNames(this)
            val rename = names.renamedIn(expected)?.let { id ->
                // Undo removes the current name version. Read its predecessor without selecting an undone revision.
                val previous = names.canonicalNames(expected.copy(revision = expected.revision - 1), setOf(id)).getValue(id)
                frames.renameDocuments(expected, id, previous)
            }
            UndoPreparation(restored, restored?.let { publicationTexts(current, it) }, rename)
        }
        val vectors = prepared.texts?.let { embedPublication(it, quoteEmbedder, frameEmbedder) }
        val renameVectors = frameEmbedder.embedDocuments(prepared.rename?.documents.orEmpty())
        return write(expected.namespace) { head ->
            requireUndoHead(expected, head?.number ?: 0)
            val revisions = PostgresSemanticRevisions(this, expected.namespace)
            val records = PostgresSemanticAssertionRecords(this)
            val quotes = PostgresSemanticAssertionSearch(this, expected.namespace)
            val frames = PostgresSemanticFrameSearch(this, expected.namespace)
            check(records.restoredByUndo(expected) == prepared.restored?.assertion?.id) { "Undo target changed before publication" }
            prepared.restored?.let { verifyPublicationInputs(expected, it, checkNotNull(vectors).texts) }
            val generation = vectors?.quote?.let { quotes.generationForWrite(it.model) }
            val removedFrame = records.framePublishedByAssertion(expected)
            removeRevisionContents(expected)
            revisions.markUndone(expected, clock.now(), actor)
            prepared.restored?.let { restored ->
                val embeddings = checkNotNull(vectors)
                quotes.add(restored.assertion.id, checkNotNull(generation), embeddings.quote)
                embeddings.frame?.let { frames.put(restored.frame.id, it) }
            }
            prepared.rename?.let { frames.replace(it.documents, renameVectors) }
            removedFrame?.let(frames::removeIfInactive)
            val current = revisions.find(MemorySnapshot.Selection())?.number ?: 0
            MemoryRevision.UndoResult(expected.revision, MemorySnapshot(expected.namespace, current), prepared.rename?.warning)
        }
    }

    private data class UndoPreparation(
        val restored: Assertion.Evidence?,
        val texts: PublicationTexts?,
        val rename: PostgresSemanticFrameSearch.RenameDocuments?,
    )

    private fun requireUndoHead(expected: MemorySnapshot, currentRevision: Long) {
        require(expected.revision > 0 && currentRevision == expected.revision) {
            "Undo requires the current live revision of this memory bank"
        }
    }

    private suspend fun preparePublicationEmbeddings(
        namespace: MemoryNamespace,
        recording: AssertionRepository.Recording,
        validateEvidence: (Assertion.Evidence) -> Unit,
        quoteEmbedder: AssertionSearchRepository.QuoteEmbedder,
        frameEmbedder: FrameSearchRepository.Embedder,
        revisedId: Assertion.Id? = null,
    ): PublicationEmbeddings {
        val texts = readSelectedSnapshot(namespace, MemorySnapshot.Selection()) { head ->
            val records = PostgresSemanticAssertionRecords(this)
            if (revisedId != null) {
                require(records.changeFor(head, revisedId) == null) { "Assertion is no longer active in this memory bank" }
            }
            val prepared = records.preparePublication(head, Math.incrementExact(head.revision), recording, validateEvidence)
            publicationTexts(head, prepared.evidence)
        }
        return embedPublication(texts, quoteEmbedder, frameEmbedder)
    }

    private fun Connection.publicationTexts(snapshot: MemorySnapshot, evidence: Assertion.Evidence): PublicationTexts =
        PublicationTexts(
            quote = evidence.quote,
            frame = PostgresSemanticFrameSearch(this, snapshot.namespace).textIfMissing(snapshot, evidence),
            definition = evidence.definition.takeIf { it.createdInRevision > snapshot.revision }?.toDefinitionSearchText(),
        )

    private suspend fun embedPublication(
        texts: PublicationTexts, quoteEmbedder: AssertionSearchRepository.QuoteEmbedder, frameEmbedder: FrameSearchRepository.Embedder,
    ): PublicationEmbeddings {
        val quote = quoteEmbedder.embedQuote(texts.quote)
        val inputs = listOfNotNull(texts.frame, texts.definition)
        val vectors = if (inputs.isEmpty()) emptyList() else frameEmbedder.embedFrameTexts(inputs)
        check(vectors.size == inputs.size) { "Missing Frame or definition embeddings" }
        check(vectors.all { it.model == quote.model }) { "Manual memory embedding configuration changed; start the operation again" }
        return PublicationEmbeddings(texts, quote,
            frame = if (texts.frame != null) vectors.first() else null,
            definition = if (texts.definition != null) vectors.last() else null,
        )
    }

    private suspend fun FrameSearchRepository.Embedder.embedDocuments(documents: List<FrameSearchRepository.Document>): List<MemoryEmbedding> =
        if (documents.isEmpty()) emptyList() else embedFrameTexts(documents.map { it.text })

    private fun Connection.verifyPublicationInputs(snapshot: MemorySnapshot, evidence: Assertion.Evidence, expected: PublicationTexts) {
        val current = publicationTexts(snapshot, evidence)
        check(current.quote == expected.quote) { "Assertion quote changed before publication" }
        check(current.frame == expected.frame && current.definition == expected.definition) {
            "Frame search input changed before publication; start the operation again"
        }
    }

    private fun Connection.publishAssertion(
        records: PostgresSemanticAssertionRecords,
        prepared: PostgresSemanticAssertionRecords.PreparedRecording,
        vectors: PublicationEmbeddings,
    ) {
        val evidence = prepared.evidence
        val quotes = PostgresSemanticAssertionSearch(this, evidence.assertion.namespace)
        val generation = quotes.generationForWrite(vectors.quote.model)
        records.insert(prepared)
        quotes.add(evidence.assertion.id, generation, vectors.quote)
        val frameGeneration = vectors.frame?.let { PostgresSemanticFrameSearch(this, evidence.frame.namespace).put(evidence.frame.id, it) }
        vectors.definition?.let { vector ->
            PostgresSemanticFrameDefinitionSearch(this, evidence.frame.namespace).add(evidence.definition.id,
                checkNotNull(frameGeneration) { "A new FrameDefinition and Frame must be indexed together" }, vector)
        }
    }

    private data class PublicationTexts(val quote: String, val frame: String?, val definition: String?)
    private data class PublicationEmbeddings(
        val texts: PublicationTexts,
        val quote: MemoryEmbedding,
        val frame: MemoryEmbedding?,
        val definition: MemoryEmbedding?,
    )

    private fun requireSameHead(expected: MemorySnapshot, head: MemoryRevision?, operation: String) {
        check(expected.revision == (head?.number ?: 0)) { "$operation: the memory bank changed; start the operation again" }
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

    override suspend fun searchDefinitions(
        namespace: MemoryNamespace,
        selection: MemorySnapshot.Selection,
        name: String,
        limit: Int,
    ): FrameReadRepository.DefinitionSearchResult = readSelectedSnapshot(namespace, selection) { snapshot ->
        FrameReadRepository.DefinitionSearchResult(snapshot, PostgresSemanticFrameContent(this).searchDefinitions(snapshot, name, limit))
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
        model: MemoryEmbedding.Model,
        query: List<Float>,
    ): AssertionSearchRepository.Result = readSearchSnapshot(namespace, PostgresSemanticSearchGeneration.Index.ASSERTION) { snapshot ->
        PostgresSemanticAssertionSearch(this, namespace).search(snapshot, model, query)
    }

    override suspend fun searchFrameContext(
        namespace: MemoryNamespace,
        context: MemoryEmbedding,
        limit: Int,
    ): FrameSearchRepository.Result = readSearchSnapshot(namespace, PostgresSemanticSearchGeneration.Index.FRAME) { snapshot ->
        PostgresSemanticFrameSearch(this, namespace).search(snapshot, context, limit)
    }

    override suspend fun searchFrameDefinitionContext(
        namespace: MemoryNamespace,
        context: MemoryEmbedding,
        limit: Int,
    ): FrameSearchRepository.DefinitionSearchResult = readSearchSnapshot(namespace, PostgresSemanticSearchGeneration.Index.FRAME) { snapshot ->
        PostgresSemanticFrameSearch(this, namespace).searchDefinitions(snapshot, context, limit)
    }

    override suspend fun prepareFrameReindexBatch(namespace: MemoryNamespace, model: MemoryEmbedding.Model): FrameSearchRepository.ReindexBatch =
        readSelectedSnapshot(namespace, MemorySnapshot.Selection()) { snapshot ->
            PostgresSemanticFrameSearch(this, namespace).prepareReindexBatch(snapshot, model)
        }

    override suspend fun publishFrameReindexBatch(
        batch: FrameSearchRepository.ReindexBatch,
        frameVectors: List<MemoryEmbedding>,
        definitionVectors: List<MemoryEmbedding>,
    ): FrameSearchRepository.ReindexResult = write(batch.snapshot.namespace) { head ->
        requireSameHead(batch.snapshot, head, "Frame reindex")
        PostgresSemanticFrameSearch(this, batch.snapshot.namespace).publishReindexBatch(batch, frameVectors, definitionVectors)
    }

    private suspend fun <T> readSearchSnapshot(
        namespace: MemoryNamespace,
        index: PostgresSemanticSearchGeneration.Index,
        read: Connection.(MemorySnapshot) -> T,
    ): T = transaction(Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) { connection ->
        // Keep the selected search generation valid until its candidates have been read.
        connection.createStatement().use { it.execute("LOCK TABLE ONLY ${index.vectors} IN ACCESS SHARE MODE") }
        val latest = MemorySnapshot.Selection()
        val snapshot = latest.resolve(namespace) { PostgresSemanticRevisions(connection, namespace).find(latest) }
        connection.read(snapshot)
    }

    override suspend fun prepareReindexBatch(
        namespace: MemoryNamespace,
        model: MemoryEmbedding.Model,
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

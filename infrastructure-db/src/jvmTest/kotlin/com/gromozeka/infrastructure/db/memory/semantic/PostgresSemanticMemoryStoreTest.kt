package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.*
import com.gromozeka.domain.model.memory.semantic.Frame.RoleValue.EntityReference
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.postgresql.ds.PGSimpleDataSource

class PostgresSemanticMemoryStoreTest {
    private companion object {
        const val ROLE_LITERALS_MIGRATION = "V120__semantic_memory_frame_role_literals.sql"
        const val FRAME_FINGERPRINTS_MIGRATION = "V122__semantic_memory_frame_content_fingerprints.sql"
        const val ASSERTION_SEARCH_MIGRATION = "V123__semantic_memory_assertion_search.sql"
        const val SYNCHRONOUS_SEARCH_MIGRATION = "V124__synchronous_assertion_search.sql"
        const val EXACT_FRAME_READ_MIGRATION = "V125__semantic_memory_exact_frame_read.sql"
        const val FRAME_SEARCH_MIGRATION = "V126__semantic_memory_frame_search.sql"
        const val FRAME_DEFINITION_NAME_MIGRATION = "V127__semantic_memory_frame_definition_name.sql"
        const val FRAME_DEFINITION_EMBEDDINGS_MIGRATION = "V128__semantic_memory_frame_definition_embeddings.sql"
    }

    private val project = MemoryNamespace("project:atlas")
    private val otherProject = MemoryNamespace("project:other")
    private val actor = MemoryRevision.Actor(User.Id("operator"))
    private val agent = actor.copy(agentDefinitionId = AgentDefinition.Id("memory-editor"))
    private val atlas = Entity.Id("entity:atlas")
    private val model = MemoryEmbedding.Model("embedding", "local", "test", 3)
    private val unitVector = listOf(1f, 0f, 0f)
    private val fixtureEmbedder = AssertionSearchRepository.QuoteEmbedder { MemoryEmbedding(model, unitVector) }
    private val frameEmbedder = FrameSearchRepository.Embedder { texts -> texts.map { MemoryEmbedding(model, unitVector) } }

    @BeforeTest
    fun requirePostgresOptIn() {
        assumeTrue(
            "Set GROMOZEKA_POSTGRES_RUNTIME_TEST=true to run PostgreSQL integration tests",
            System.getenv("GROMOZEKA_POSTGRES_RUNTIME_TEST") == "true",
        )
    }

    @Test
    fun `rename changes visible names and not identity across a gap in bank revisions`() = database { store ->
        val first = store.create(project, atlas, "Atlas", setOf("Atlas Team"), actor)
        val recorded = assertNotNull(store.findRevision(project, MemorySnapshot.Selection()))
        assertEquals(first.entity.createdAt, recorded.recordedAt)
        assertEquals(actor.userId, recorded.actorUserId)
        assertNull(recorded.agentDefinitionId)
        assertNull(store.findRevision(project, MemorySnapshot.Selection(knownAt = recorded.recordedAt - 1.nanoseconds)))
        assertEquals(recorded, store.findRevision(project, MemorySnapshot.Selection(knownAt = recorded.recordedAt)))

        val vega = Entity.Id("entity:vega")
        val beforeRename = store.create(project, vega, "Vega", emptySet(), actor).snapshot
        val renamed = store.rename(project, atlas, "Orion", agent, frameEmbedder)
        val published = assertNotNull(store.findRevision(project, MemorySnapshot.Selection()))

        assertEquals(3L, renamed.snapshot.revision)
        assertEquals(agent.agentDefinitionId, published.agentDefinitionId)
        assertEquals(published, store.findRevision(project, MemorySnapshot.Selection(knownAt = published.recordedAt)))
        assertTrue((store.findRevision(project, MemorySnapshot.Selection(knownAt = published.recordedAt - 1.nanoseconds))?.number ?: 0) < 3)
        assertNull(store.find(MemorySnapshot(project, 0), atlas))
        assertEquals(first.entity, store.find(beforeRename, atlas))
        assertNotNull(store.find(beforeRename, vega))
        assertEquals(renamed.entity, store.find(renamed.snapshot, atlas))
        assertEquals(first.entity.entity, renamed.entity.entity)
        assertEquals(first.entity.createdAt, renamed.entity.createdAt)
        assertEquals(1L, first.entity.fromRevision)
        assertEquals(3L, renamed.entity.fromRevision)
        assertEquals("Orion", renamed.entity.canonicalName)
        assertEquals(setOf("Atlas Team"), renamed.entity.aliases)
        assertEquals(listOf(first.entity.nameHit()), store.search(beforeRename, "atlas", 10))
        assertTrue(store.search(beforeRename, "orion", 10).isEmpty())
        assertEquals(listOf(renamed.entity.nameHit()), store.search(renamed.snapshot, "orion", 10))
        assertTrue(store.search(renamed.snapshot, "atlas", 10).isEmpty())
        assertEquals(listOf(renamed.entity.nameHit(EntitySearchHit.Match.EXACT_ALIAS)), store.search(renamed.snapshot, "Atlas Team", 10))
        val earlier = store.search(project, MemorySnapshot.Selection(knownAt = recorded.recordedAt), "atlas", 10)
        assertEquals(first.snapshot, earlier.snapshot)
        assertEquals(listOf(first.entity.nameHit()), earlier.matches)
        val unchanged = store.rename(project, atlas, "Orion", actor, frameEmbedder)
        assertFalse(unchanged.changed)
        assertEquals(renamed.snapshot, unchanged.snapshot)
        assertEquals(published, store.findRevision(project, MemorySnapshot.Selection()))
    }

    @Test
    fun `matches whole names only and returns all matching Entities in the bank`() = database { store ->
        suspend fun create(key: String, name: String, vararg aliases: String) =
            store.create(project, Entity.Id("entity:$key"), name, aliases.toSet(), actor).entity
        val canonical = create("canonical", "Лаборатория")
        val alias = create("alias", "Вега", "Лаборатория", "Вега Lab")
        val otherAlias = create("other-alias", "Сириус", "Лаборатория")
        create("prefix", "Лаборатория Север")
        create("substring", "Новая Лаборатория")
        val literal = create("literal", "Room 100%_A")
        store.create(otherProject, literal.entity.id, "Лаборатория", emptySet(), actor)
        val snapshot = MemorySnapshot(project, 6)
        val expected = listOf(canonical.nameHit(), alias.nameHit(EntitySearchHit.Match.EXACT_ALIAS),
            otherAlias.nameHit(EntitySearchHit.Match.EXACT_ALIAS))
        assertEquals(expected, store.search(snapshot, "лаборатория", 10))
        assertEquals(EntityRepository.SearchResult(snapshot, expected),
            store.search(project, MemorySnapshot.Selection(), "лаборатория", 10))
        assertEquals(listOf(expected.first()), store.search(snapshot, "ЛАБОРАТОРИЯ", 1))
        assertEquals(listOf(literal.nameHit()), store.search(snapshot, "Room 100%_A", 10))
        assertTrue(store.search(snapshot, "%_", 10).isEmpty())
        assertTrue(store.search(snapshot, "Лабор", 10).isEmpty())
        assertNull(store.find(MemorySnapshot(otherProject, 1), canonical.entity.id))

        store.rename(project, canonical.entity.id, "Исследовательская группа", actor, frameEmbedder)
        val promotion = store.rename(project, alias.entity.id, "Лаборатория", actor, frameEmbedder)
        assertEquals(setOf("Вега Lab"), promotion.entity.aliases)
        assertEquals(expected, store.search(snapshot, "лаборатория", 10))
        assertEquals(listOf(promotion.entity.nameHit(), otherAlias.nameHit(EntitySearchHit.Match.EXACT_ALIAS)),
            store.search(promotion.snapshot, "лаборатория", 10))
        assertEquals(listOf(promotion.entity.nameHit(EntitySearchHit.Match.EXACT_ALIAS)),
            store.search(promotion.snapshot, "Вега Lab", 10))
    }

    @Test
    fun `name validation alias promotion and search use the same Unicode key`() = database { store ->
        val first = store.create(project, atlas, "İpek", setOf("ipek"), actor)
        assertFailsWith<IllegalArgumentException> {
            store.create(project, Entity.Id("entity:duplicate-alias"), "İpek", setOf("i\u0307pek"), actor)
        }
        assertEquals(EntitySearchHit.Match.EXACT_ALIAS,
            store.search(first.snapshot, "IPEK", 10).single().match)
        assertEquals(EntitySearchHit.Match.EXACT_CANONICAL_NAME,
            store.search(first.snapshot, "i\u0307pek", 10).single().match)

        val renamed = store.rename(project, atlas, "IPEK", actor, frameEmbedder)
        assertEquals("IPEK", renamed.entity.canonicalName)
        assertTrue(renamed.entity.aliases.isEmpty())
        assertEquals(EntitySearchHit.Match.EXACT_CANONICAL_NAME,
            store.search(renamed.snapshot, "ipek", 10).single().match)
        assertTrue(store.search(renamed.snapshot, "i\u0307pek", 10).isEmpty())
        assertEquals(first.entity.nameHit(), store.search(first.snapshot, "i\u0307pek", 10).single())
    }

    @Test
    fun `whole Entity names match different forms of Greek sigma`() = database { store ->
        val created = store.create(project, atlas, "ΟΣΑ", emptySet(), actor)
        for (name in listOf("ΟΣΑ", "οςα", "οσα")) {
            assertEquals(created.entity.nameHit(), store.search(created.snapshot, name, 10).single())
        }
        assertTrue(store.search(created.snapshot, "ΟΣ", 10).isEmpty())
    }

    @Test
    fun `Unicode spaces match ASCII spaces without changing display names or aliases`() = database { store ->
        val name = "Atlas\u00A0Lab"
        val alias = "Research\u202FLab"
        val created = store.create(project, atlas, name, setOf(alias), actor)

        assertEquals(created.entity.nameHit(),
            store.search(created.snapshot, "Atlas Lab", 10).single())
        assertEquals(created.entity.nameHit(EntitySearchHit.Match.EXACT_ALIAS),
            store.search(created.snapshot, "  research\u2009\u00A0lab  ", 10).single())
        assertEquals(name, store.find(created.snapshot, atlas)?.canonicalName)
        assertEquals(setOf(alias), store.find(created.snapshot, atlas)?.aliases)
        assertFailsWith<IllegalArgumentException> {
            store.create(project, Entity.Id("entity:duplicate-alias"), name, setOf("Atlas Lab"), actor)
        }
    }

    @Test
    fun `malformed Unicode in names and aliases does not publish a revision`() = database { store ->
        val first = store.create(project, atlas, "Atlas", emptySet(), actor)
        for (input in listOf("\"Atlas\\uD800\"", "\"Atlas\\uDC00\"")) {
            val name = Json.decodeFromString<String>(input)
            val newId = Entity.Id("entity:bad-name")
            assertFailsWith<IllegalArgumentException> { store.create(project, newId, name, emptySet(), actor) }
            assertFailsWith<IllegalArgumentException> { store.create(project, newId, "Vega", setOf(name), actor) }
            assertFailsWith<IllegalArgumentException> { store.rename(project, atlas, name, actor, frameEmbedder) }
            assertNull(store.findRevision(project, MemorySnapshot.Selection(revision = 2)))
            assertNull(store.find(first.snapshot, newId))
        }
        assertEquals(first.entity, store.find(first.snapshot, atlas))
        val supplementary = store.rename(project, atlas, "\uD801\uDC00 Lab", actor, frameEmbedder)
        assertEquals(2L, supplementary.snapshot.revision)
        assertEquals(supplementary.entity.nameHit(), store.search(supplementary.snapshot, "\uD801\uDC28 lab", 10).single())
    }

    @Test
    fun `failed publication leaves no revision and reuses no partial state`() = database { store ->
        val first = store.create(project, atlas, "Atlas", emptySet(), actor)
        assertFailsWith<SQLException> { store.create(project, atlas, "Duplicate ID", emptySet(), actor) }
        assertFailsWith<IllegalArgumentException> { store.rename(project, Entity.Id("missing"), "Other", actor, frameEmbedder) }

        assertNull(store.findRevision(project, MemorySnapshot.Selection(revision = 2)))
        assertEquals(first.entity, store.find(first.snapshot, atlas))
        val renamed = store.rename(project, atlas, "Orion", actor, frameEmbedder)
        assertEquals(2L, renamed.snapshot.revision)
        assertTrue(store.search(renamed.snapshot, "atlas", 10).isEmpty())
        assertEquals(listOf(first.entity.nameHit()), store.search(first.snapshot, "atlas", 10))
    }

    @Test
    fun `PostgreSQL enforces the ten alias limit`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        val aliases = (1..10).map { "Alias $it" }.toSet()
        val created = store.create(project, atlas, "Atlas", aliases, actor)
        val failure = assertFailsWith<SQLException> {
            source.connection.use { connection -> connection.createStatement().use { statement ->
                statement.executeUpdate("""
                    INSERT INTO semantic_memory_entity_names (namespace, entity_id, name_slot, display_name, name_key, from_revision)
                    VALUES ('project:atlas', 'entity:atlas', 11, 'Another name', 'another name', 1)
                """.trimIndent())
            } }
        }
        assertEquals("23514", failure.sqlState)
        assertEquals(created.entity, store.find(created.snapshot, atlas))
    }

    @Test
    fun `PostgreSQL rejects empty and reversed Entity name intervals`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        store.create(project, Entity.Id("entity:prior"), "Prior", emptySet(), actor)
        val created = store.create(project, atlas, "Atlas", emptySet(), actor)
        for (invalidEnd in listOf(1L, 2L)) {
            val failure = assertFailsWith<SQLException> {
                source.connection.use { connection -> connection.prepareStatement("""
                    UPDATE semantic_memory_entity_names SET to_revision = ? WHERE namespace = ? AND entity_id = ?
                """.trimIndent()).use { statement ->
                    statement.setLong(1, invalidEnd)
                    statement.setString(2, project.value)
                    statement.setString(3, atlas.value)
                    statement.executeUpdate()
                } }
            }
            assertEquals("23514", failure.sqlState)
        }
        assertEquals(created.entity, store.find(created.snapshot, atlas))
    }

    @Test
    fun `concurrent publications see the latest committed head under the bank lock`() = database { store ->
        val writes = coroutineScope {
            (1L..8).map { i -> async { store.create(project, Entity.Id("entity:$i"), "Item $i", emptySet(), actor) } }.awaitAll()
        }.sortedBy { it.snapshot.revision }

        assertEquals((1L..8).toList(), writes.map { it.snapshot.revision })
        val latest = assertNotNull(store.findRevision(project, MemorySnapshot.Selection()))
        assertEquals(8L, latest.number)
        for (write in writes) {
            assertEquals(write.entity.nameHit(), store.search(MemorySnapshot(project, 8), write.entity.canonicalName, 1).single())
        }
        writes.forEach { write ->
            assertNull(store.find(MemorySnapshot(project, write.snapshot.revision - 1), write.entity.entity.id))
            assertEquals(write.entity, store.find(write.snapshot, write.entity.entity.id))
        }
    }

    @Test
    fun `concurrent recording of one exact Source range and Frame publishes only one Assertion`() = database { store ->
        val postgres = Entity.Id("entity:postgres")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        store.create(project, postgres, "PostgreSQL", emptySet(), actor)
        val laterQuote = "PostgreSQL is required by Atlas."
        val original = store.recordFixture(project, recording(postgres).copy(source = AssertionRepository.SourceInput.New(
            "Atlas uses PostgreSQL. $laterQuote", null, null,
        )), actor)
        val sameExcerpt = AssertionRepository.Recording(
            AssertionRepository.SourceInput.Existing(original.evidence.source.id),
            AssertionRepository.AnchorInput.Quote(laterQuote),
            AssertionRepository.FrameInput.Existing(original.evidence.frame.id),
        )
        val writes = coroutineScope {
            List(6) { async { runCatching { store.recordFixture(project, sameExcerpt, actor) } } }.awaitAll()
        }
        val recorded = writes.single { it.isSuccess }.getOrThrow()
        assertEquals(original.snapshot.revision + 1, recorded.snapshot.revision)
        for (failure in writes.mapNotNull { it.exceptionOrNull() }) {
            val duplicate = assertIs<DuplicateMemoryRecordException>(failure)
            assertEquals(DuplicateMemoryRecordException.RecordType.ASSERTION, duplicate.recordType)
            assertEquals(recorded.evidence.assertion.id.value, duplicate.existingId)
            assertEquals(recorded.snapshot, duplicate.snapshot)
        }
        assertEquals(recorded.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
        assertEquals(listOf(recorded.evidence, original.evidence), store.list(recorded.snapshot, atlas, 10))
    }

    @Test
    fun `known at uses the assigned timestamp and reads only committed revisions`() = withDatabase { source ->
        val firstTime = Instant.parse("2000-01-01T09:00:00Z")
        val renameTime = Instant.parse("2000-01-01T10:00:00Z")
        val reader = PostgresSemanticMemoryStore(source, fixedClock(firstTime))
        val first = reader.create(project, atlas, "Atlas", emptySet(), actor)
        val byTime = MemorySnapshot.Selection(knownAt = renameTime + 1.seconds)
        val byNumber = MemorySnapshot.Selection(revision = 2)
        val writer = PostgresSemanticMemoryStore(source.beforeWriteCommit {
            runBlocking {
                assertEquals(first.snapshot.revision, reader.findRevision(project, byTime)?.number)
                assertNull(reader.findRevision(project, byNumber))
                assertEquals(EntityRepository.FindResult(first.snapshot, first.entity), reader.find(project, byTime, atlas))
                assertEquals(first.entity, reader.find(first.snapshot, atlas))
            }
        }, fixedClock(renameTime))

        val renamed = writer.rename(project, atlas, "Orion", actor, frameEmbedder)

        val revisionAtTime = assertNotNull(reader.findRevision(project, byTime))
        assertEquals(renameTime, revisionAtTime.recordedAt)
        assertEquals(reader.findRevision(project, byNumber), revisionAtTime)
        assertEquals(EntityRepository.FindResult(renamed.snapshot, renamed.entity), reader.find(project, byTime, atlas))
        val snapshotAtTime = MemorySnapshot(project, revisionAtTime.number)
        assertEquals(renamed.snapshot, snapshotAtTime)
        assertEquals(renamed.entity, reader.find(snapshotAtTime, atlas))
        assertEquals(renamed.entity.nameHit(), reader.search(snapshotAtTime, "orion", 10).single())
        assertTrue(reader.search(snapshotAtTime, "atlas", 10).isEmpty())
        assertEquals(first.entity, reader.find(first.snapshot, atlas))
    }

    @Test
    fun `Entity get keeps the selected name snapshot when Undo commits before name lookup`() = withDatabase { source ->
        val writer = PostgresSemanticMemoryStore(source)
        val first = writer.create(project, atlas, "Atlas", setOf("Orion"), actor)
        val renamed = writer.rename(project, atlas, "Orion", actor, frameEmbedder)
        var undo: MemoryRevision.UndoResult? = null
        val reader = PostgresSemanticMemoryStore(object : DataSource by source {
            override fun getConnection(): Connection {
                val connection = source.connection
                return object : Connection by connection {
                    override fun prepareStatement(sql: String): PreparedStatement {
                        if (sql.startsWith("WITH requested_entity AS MATERIALIZED")) {
                            undo = runBlocking { writer.undoFixture(renamed.snapshot, actor) }
                        }
                        return connection.prepareStatement(sql)
                    }
                }
            }
        })

        assertEquals(EntityRepository.FindResult(renamed.snapshot, renamed.entity), reader.find(project, MemorySnapshot.Selection(), atlas))
        assertEquals(first.snapshot, assertNotNull(undo).snapshot)
        assertEquals(EntityRepository.FindResult(first.snapshot, first.entity), writer.find(project, MemorySnapshot.Selection(), atlas))
        assertFailsWith<IllegalArgumentException> { writer.find(renamed.snapshot, atlas) }
    }

    @Test
    fun `clock moving backward never puts a new revision before its predecessor`() = withDatabase { source ->
        val firstTime = Instant.parse("2000-01-01T10:00:00Z")
        val first = PostgresSemanticMemoryStore(source, fixedClock(firstTime))
            .create(project, atlas, "Atlas", emptySet(), actor)
        val store = PostgresSemanticMemoryStore(source, fixedClock(firstTime - 1.seconds))
        val renamed = store.rename(project, atlas, "Orion", actor, frameEmbedder)

        assertNull(store.findRevision(project, MemorySnapshot.Selection(knownAt = firstTime - 1.nanoseconds)))
        val selected = assertNotNull(store.findRevision(project, MemorySnapshot.Selection(knownAt = firstTime)))
        assertEquals(firstTime, selected.recordedAt)
        assertEquals(renamed.snapshot.revision, selected.number)
        assertEquals(first.entity, store.find(first.snapshot, atlas))
    }

    @Test
    fun `assertion evidence is visible on its publication revision and two sources share a Frame`() = withDatabase { source ->
        val before = Instant.parse("2026-01-01T10:00:00Z")
        val firstAt = before + 10.seconds
        val secondAt = before + 20.seconds
        val entities = PostgresSemanticMemoryStore(source, fixedClock(before))
        val postgres = Entity.Id("entity:postgres")
        entities.create(project, atlas, "Atlas", emptySet(), actor)
        val basis = entities.create(project, postgres, "PostgreSQL", emptySet(), actor).snapshot
        val recording = recording(postgres)
        val first = PostgresSemanticMemoryStore(source, fixedClock(firstAt)).recordFixture(project, recording, agent)
        val second = PostgresSemanticMemoryStore(source, fixedClock(secondAt)).recordFixture(project, recording.copy(
            source = AssertionRepository.SourceInput.New("Second source: Atlas runs on PostgreSQL.", null, before - 200.seconds),
            anchor = AssertionRepository.AnchorInput.Quote("Atlas runs on PostgreSQL."),
            frame = AssertionRepository.FrameInput.Existing(first.evidence.frame.id),
        ), actor)
        assertEquals(listOf(2L, 3L, 4L), listOf(basis.revision, first.snapshot.revision, second.snapshot.revision))
        assertEquals(first.snapshot.revision, first.evidence.source.createdInRevision)
        assertEquals(first.snapshot.revision, first.evidence.definition.createdInRevision)
        assertEquals(first.snapshot.revision, first.evidence.frame.createdInRevision)
        assertEquals(second.snapshot.revision, second.evidence.assertion.createdInRevision)
        assertEquals(first.evidence.frame, second.evidence.frame)
        assertNotEquals(first.evidence.source.id, second.evidence.source.id)
        assertNotEquals(first.evidence.assertion.id, second.evidence.assertion.id)
        assertEquals("Atlas uses PostgreSQL.", first.evidence.quote)
        assertEquals("Atlas runs on PostgreSQL.", second.evidence.quote)
        assertTrue(entities.list(basis, atlas, 10).isEmpty())
        assertEquals(listOf(first.evidence), entities.list(first.snapshot, atlas, 10))
        assertEquals(listOf(second.evidence, first.evidence), entities.list(second.snapshot, postgres, 10))
        assertEquals(listOf(second.evidence), entities.list(second.snapshot, atlas, 1))
        val historical = assertNotNull(entities.findRevision(project, MemorySnapshot.Selection(knownAt = firstAt)))
        assertEquals(first.snapshot.revision, historical.number)
        assertEquals(agent.userId, historical.actorUserId)
        assertEquals(agent.agentDefinitionId, historical.agentDefinitionId)
        assertEquals(listOf(first.evidence), entities.list(MemorySnapshot(project, historical.number), atlas, 10))
        assertTrue(entities.list(MemorySnapshot(otherProject, 0), atlas, 10).isEmpty())
    }

    @Test
    fun `an existing Source and Definition can be reused without changing their revisions`() = database { store ->
        val postgres = Entity.Id("entity:postgres")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        store.create(project, postgres, "PostgreSQL", emptySet(), actor)
        val first = store.recordFixture(project, recording(postgres), actor)
        val second = store.recordFixture(project, AssertionRepository.Recording(
            AssertionRepository.SourceInput.Existing(first.evidence.source.id),
            AssertionRepository.AnchorInput.Range(first.evidence.assertion.sourceAnchor.startOffset, first.evidence.assertion.sourceAnchor.endOffset),
            AssertionRepository.FrameInput.New(AssertionRepository.DefinitionInput.Existing(first.evidence.definition.id),
                mapOf(usersRole to listOf(EntityReference(atlas)), toolRole to listOf(EntityReference(postgres), EntityReference(atlas)))),
        ), actor)
        assertEquals(first.evidence.source, second.evidence.source)
        assertEquals(first.evidence.definition, second.evidence.definition)
        assertNotEquals(first.evidence.frame.id, second.evidence.frame.id)
        assertEquals(listOf(EntityReference(postgres), EntityReference(atlas)), second.evidence.frame.roleValues[toolRole])
        assertEquals(listOf(second.evidence, first.evidence), store.list(second.snapshot, atlas, 10))
    }

    @Test
    fun `foreign bank references unknown roles and invalid quotes cannot publish an Assertion`() = database { store ->
        val postgres = Entity.Id("entity:postgres")
        val foreign = Entity.Id("entity:foreign")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        val basis = store.create(project, postgres, "PostgreSQL", emptySet(), actor).snapshot
        val otherBasis = store.create(otherProject, atlas, "Another Atlas", emptySet(), actor).snapshot
        store.create(otherProject, foreign, "Other Database", emptySet(), actor)
        val input = recording(postgres)
        val frame = assertIs<AssertionRepository.FrameInput.New>(input.frame)
        val invalid = listOf(
            recording(foreign),
            input.copy(frame = frame.copy(roleValues = mapOf(FrameDefinition.Role.Id("unknown") to listOf(EntityReference(atlas))))),
            input.copy(anchor = AssertionRepository.AnchorInput.Quote("Atlas uses MySQL.")),
            input.copy(anchor = AssertionRepository.AnchorInput.Range(1, 2)),
            input.copy(source = AssertionRepository.SourceInput.New("Malformed\uD800", null, null)),
        )
        for (record in invalid) assertFailsWith<IllegalArgumentException> { store.recordFixture(project, record, actor) }
        assertNull(store.findRevision(project, MemorySnapshot.Selection(revision = basis.revision + 1)))
        assertTrue(store.list(basis, atlas, 10).isEmpty())
        val valid = store.recordFixture(project, input, actor)
        assertEquals(basis.revision + 1, valid.snapshot.revision)
        val existingSource = AssertionRepository.SourceInput.Existing(valid.evidence.source.id)
        val existingFrame = AssertionRepository.FrameInput.Existing(valid.evidence.frame.id)
        assertFailsWith<IllegalArgumentException> { store.recordFixture(otherProject, input.copy(frame = existingFrame), actor) }
        assertFailsWith<IllegalArgumentException> { store.recordFixture(otherProject, input.copy(source = existingSource), actor) }
        assertFailsWith<IllegalArgumentException> { store.recordFixture(otherProject, input.copy(frame = frame.copy(
            definition = AssertionRepository.DefinitionInput.Existing(valid.evidence.definition.id))), actor) }
        val otherHead = assertNotNull(store.findRevision(otherProject, MemorySnapshot.Selection()))
        assertEquals(otherBasis.revision + 1, otherHead.number)
        assertTrue(store.list(MemorySnapshot(otherProject, otherHead.number), atlas, 10).isEmpty())
    }

    @Test
    fun `a late write failure rolls back every Assertion record and the revision`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        val postgres = Entity.Id("entity:postgres")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        val basis = store.create(project, postgres, "PostgreSQL", emptySet(), actor).snapshot
        val failing = PostgresSemanticMemoryStore(source.beforeWriteCommit { error("Synthetic late failure") }, Clock.System)
        val failure = assertFailsWith<IllegalStateException> { failing.recordFixture(project, recording(postgres), actor) }
        assertEquals("Synthetic late failure", failure.message)
        assertEquals(AssertionSearchRepository.Result(basis, emptyList(), true), store.searchAssertions(project, model, unitVector))
        assertNull(store.findRevision(project, MemorySnapshot.Selection(revision = basis.revision + 1)))
        source.connection.use { connection ->
            for (table in listOf("sources", "frame_definitions", "frame_definition_roles", "frames", "frame_role_values", "assertions", "entity_assertions")) {
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM semantic_memory_$table").use { rows ->
                        assertTrue(rows.next())
                        assertEquals(0, rows.getInt(1), table)
                    }
                }
            }
        }
        assertEquals(basis.revision + 1, store.recordFixture(project, recording(postgres), actor).snapshot.revision)
    }

    @Test
    fun `retraction stores its own Source anchor without creating an Assertion`() = withDatabase { source ->
        val initialTime = Instant.parse("2026-01-01T10:00:00Z")
        val retractedAt = initialTime + 10.seconds
        val store = PostgresSemanticMemoryStore(source, fixedClock(initialTime))
        val postgres = Entity.Id("entity:postgres")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        store.create(project, postgres, "PostgreSQL", emptySet(), actor)
        val original = store.recordFixture(project, recording(postgres), actor)
        val id = original.evidence.assertion.id
        val content = "Update: The Atlas team withdrew the database note."
        val quote = "The Atlas team withdrew the database note."
        val evidence = AssertionRepository.ExcerptInput(
            AssertionRepository.SourceInput.New(content, Source.Locator("document", "atlas-update"), initialTime - 30.seconds),
            AssertionRepository.AnchorInput.Quote(quote),
        )
        val writer = PostgresSemanticMemoryStore(source, fixedClock(retractedAt))
        val withdrawal = writer.changeFixture(project, AssertionRepository.ChangeRequest.Retract(id, evidence), agent)
        val change = withdrawal.change
        assertTrue(withdrawal.applied)
        assertNull(change.replacementAssertionId)
        val anchor = assertNotNull(change.sourceAnchor)
        val after = assertNotNull(store.findRevision(project, MemorySnapshot.Selection(knownAt = retractedAt)))
        val before = assertNotNull(store.findRevision(project, MemorySnapshot.Selection(knownAt = retractedAt - 1.nanoseconds)))
        assertEquals(original.snapshot.revision, before.number)
        assertEquals(original.snapshot.revision + 1, after.number)
        assertEquals(change.createdInRevision, after.number)
        assertEquals(agent.agentDefinitionId, after.agentDefinitionId)
        assertEquals(agent.userId, after.actorUserId)
        assertEquals(listOf(original.evidence), store.list(MemorySnapshot(project, before.number), atlas, 10))
        assertTrue(store.list(MemorySnapshot(project, after.number), atlas, 10).isEmpty())
        source.connection.use { connection ->
            connection.prepareStatement("""
                SELECT s.content, (SELECT count(*) FROM semantic_memory_assertions) AS assertion_count,
                       (SELECT count(*) FROM semantic_memory_frames) AS frame_count
                FROM semantic_memory_assertion_changes c
                JOIN semantic_memory_sources s USING (namespace, source_id)
                WHERE c.namespace = ? AND c.target_assertion_id = ? AND c.source_id = ?
            """.trimIndent()).use { statement ->
                statement.setString(1, project.value)
                statement.setString(2, id.value)
                statement.setString(3, anchor.sourceId.value)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals(content, rows.getString("content"))
                    assertEquals(quote, rows.getString("content").substring(anchor.startOffset, anchor.endOffset))
                    assertEquals(1, rows.getInt("assertion_count"))
                    assertEquals(1, rows.getInt("frame_count"))
                }
            }
        }
    }

    @Test
    fun `invalid or rolled back Assertion changes leave the original active`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        val postgres = Entity.Id("entity:postgres")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        store.create(project, postgres, "PostgreSQL", emptySet(), actor)
        val other = store.create(otherProject, atlas, "Other Atlas", emptySet(), actor)
        val input = recording(postgres)
        val original = store.recordFixture(project, input, actor)
        val id = original.evidence.assertion.id
        val retract = AssertionRepository.ChangeRequest.Retract(id)
        assertFailsWith<IllegalArgumentException> { store.changeFixture(otherProject, retract, actor) }
        assertFailsWith<IllegalArgumentException> {
            store.changeFixture(project, AssertionRepository.ChangeRequest.Revise(id,
                input.copy(anchor = AssertionRepository.AnchorInput.Quote("Not an excerpt"))), actor)
        }
        assertFailsWith<IllegalArgumentException> {
            store.changeFixture(project, retract.copy(evidence = AssertionRepository.ExcerptInput(input.source,
                AssertionRepository.AnchorInput.Range(1, 2))), actor)
        }
        val correction = "Atlas runs on PostgreSQL for now."
        val replacement = AssertionRepository.Recording(
            AssertionRepository.SourceInput.New(correction, null, null),
            AssertionRepository.AnchorInput.Quote(correction),
            AssertionRepository.FrameInput.Existing(original.evidence.frame.id),
        )
        val failing = PostgresSemanticMemoryStore(source.beforeWriteCommit { error("Synthetic late change failure") }, Clock.System)
        val failure = assertFailsWith<IllegalStateException> {
            failing.changeFixture(project, AssertionRepository.ChangeRequest.Revise(id, replacement), actor)
        }
        assertEquals("Synthetic late change failure", failure.message)
        assertEquals(other.snapshot.revision, store.findRevision(otherProject, MemorySnapshot.Selection())?.number)
        assertEquals(original.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
        assertEquals(listOf(original.evidence), store.list(original.snapshot, atlas, 10))
        val published = store.changeFixture(project, retract, actor)
        assertEquals(original.snapshot.revision + 1, published.change.createdInRevision)
        assertTrue(store.list(MemorySnapshot(project, published.change.createdInRevision), atlas, 10).isEmpty())
    }

    @Test
    fun `Undo of a rename reopens the previous version and never reuses the removed snapshot`() = withDatabase { source ->
        val firstAt = Instant.parse("2026-01-01T10:00:00Z")
        val renamedAt = firstAt + 10.seconds
        val undoneAt = firstAt + 20.seconds
        val original = PostgresSemanticMemoryStore(source, fixedClock(firstAt)).create(project, atlas, "Atlas", setOf("Orion"), actor)
        val store = PostgresSemanticMemoryStore(source, fixedClock(renamedAt))
        val renamed = store.rename(project, atlas, "Orion", actor, frameEmbedder)
        store.create(otherProject, atlas, "Other Atlas", emptySet(), actor)
        val other = store.rename(otherProject, atlas, "Other Orion", actor, frameEmbedder)
        assertFailsWith<IllegalArgumentException> { store.undoFixture(original.snapshot, actor) }
        assertEquals(renamed.entity, store.find(renamed.snapshot, atlas))

        val writer = PostgresSemanticMemoryStore(source, fixedClock(undoneAt))
        val undone = writer.undoFixture(renamed.snapshot, agent)
        assertEquals(renamed.snapshot.revision, undone.undoneRevision)
        assertEquals(original.snapshot, undone.snapshot)
        assertEquals(original.entity, store.find(undone.snapshot, atlas))
        assertEquals(listOf(original.entity.nameHit()), store.search(undone.snapshot, "Atlas", 10))
        assertEquals(listOf(original.entity.nameHit(EntitySearchHit.Match.EXACT_ALIAS)),
            store.search(project, MemorySnapshot.Selection(), "orion", 10).matches)
        assertFailsWith<IllegalArgumentException> { store.search(renamed.snapshot, "Orion", 10) }
        assertEquals(other.entity, store.find(other.snapshot, atlas))
        assertEquals(original.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
        assertEquals(original.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection(knownAt = firstAt))?.number)
        assertEquals(original.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection(knownAt = undoneAt))?.number)
        assertFailsWith<IllegalArgumentException> { store.find(renamed.snapshot, atlas) }
        assertFailsWith<IllegalArgumentException> { store.findRevision(project, MemorySnapshot.Selection(revision = renamed.snapshot.revision)) }
        assertFailsWith<IllegalArgumentException> { store.findRevision(project, MemorySnapshot.Selection(knownAt = undoneAt - 1.nanoseconds)) }
        assertFailsWith<IllegalArgumentException> { store.undoFixture(renamed.snapshot, actor) }

        val later = store.rename(project, atlas, "Vega", actor, frameEmbedder)
        assertEquals(renamed.snapshot.revision + 1, later.snapshot.revision)
        assertEquals(listOf(later.entity.nameHit()), store.search(later.snapshot, "Vega", 10))
        assertEquals(undoneAt, store.findRevision(project, MemorySnapshot.Selection(revision = later.snapshot.revision))?.recordedAt)
        assertFailsWith<IllegalArgumentException> { store.find(renamed.snapshot, atlas) }
    }

    @Test
    fun `Undo removes all records created in the revision and a failed Undo changes nothing`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        val postgres = Entity.Id("entity:postgres")
        val first = store.create(project, atlas, "Atlas", emptySet(), actor)
        val head = store.create(project, postgres, "PostgreSQL", emptySet(), actor)
        val mistake = store.recordFixture(project, recording(postgres), actor)
        val failing = PostgresSemanticMemoryStore(source.beforeWriteCommit { error("Synthetic Undo commit failure") }, Clock.System)
        val failure = assertFailsWith<IllegalStateException> { failing.undoFixture(mistake.snapshot, actor) }
        assertEquals("Synthetic Undo commit failure", failure.message)
        assertEquals(listOf(mistake.evidence), store.list(mistake.snapshot, atlas, 10))
        assertEquals(mistake.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)

        assertEquals(head.snapshot, store.undoFixture(mistake.snapshot, actor).snapshot)
        assertTrue(store.list(head.snapshot, atlas, 10).isEmpty())
        source.connection.use { connection ->
            for (table in listOf("sources", "frame_definitions", "frame_definition_roles", "frames", "frame_role_values", "assertions", "entity_assertions")) {
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM semantic_memory_$table").use { rows ->
                        assertTrue(rows.next())
                        assertEquals(0, rows.getInt(1), table)
                    }
                }
            }
        }
        assertEquals(first.snapshot, store.undoFixture(head.snapshot, actor).snapshot)
        assertEquals(first.entity, store.find(first.snapshot, atlas))
        assertNull(store.find(first.snapshot, postgres))
        assertEquals(MemorySnapshot(project, 0), store.undoFixture(first.snapshot, actor).snapshot)
        assertNull(store.findRevision(project, MemorySnapshot.Selection()))
        assertEquals(mistake.snapshot.revision + 1, store.create(project, atlas, "Atlas", emptySet(), actor).snapshot.revision)
    }

    @Test
    fun `existing Frames remain readable and can be found as duplicates after migration`() = withDatabase(includeRoleLiterals = false) { source ->
        val store = PostgresSemanticMemoryStore(source)
        store.create(project, atlas, "Atlas", emptySet(), actor)
        val definition = FrameDefinition(project, FrameDefinition.Id("definition:existing"), "uses", "A system uses a technology.",
            mapOf(usersRole to FrameDefinition.Role(usersRole, "The system.")), createdInRevision = 1)
        source.connection.use { connection ->
            connection.prepareStatement("""
                INSERT INTO semantic_memory_frame_definitions (
                    namespace, definition_id, name, description, created_in_revision, content_fingerprint
                ) VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent()).use { statement ->
                statement.setString(1, definition.namespace.value)
                statement.setString(2, definition.id.value)
                statement.setString(3, definition.name)
                statement.setString(4, definition.description)
                statement.setLong(5, definition.createdInRevision)
                statement.setBytes(6, definition.contentFingerprint())
                assertEquals(1, statement.executeUpdate())
            }
            connection.createStatement().use { statement ->
                statement.execute("""
                    INSERT INTO semantic_memory_frame_definition_roles (namespace, definition_id, role_id, description)
                    VALUES ('project:atlas', 'definition:existing', 'user', 'The system.');
                    INSERT INTO semantic_memory_frames (namespace, frame_id, definition_id, created_in_revision)
                    VALUES ('project:atlas', 'frame:existing', 'definition:existing', 1);
                    INSERT INTO semantic_memory_frame_role_values (namespace, frame_id, definition_id, role_id, ordinal, entity_id)
                    VALUES ('project:atlas', 'frame:existing', 'definition:existing', 'user', 0, 'entity:atlas');
                """.trimIndent())
            }
        }
        applyMemoryMigrations(source, ROLE_LITERALS_MIGRATION, FRAME_FINGERPRINTS_MIGRATION,
            ASSERTION_SEARCH_MIGRATION, SYNCHRONOUS_SEARCH_MIGRATION, EXACT_FRAME_READ_MIGRATION,
            FRAME_SEARCH_MIGRATION, FRAME_DEFINITION_NAME_MIGRATION, FRAME_DEFINITION_EMBEDDINGS_MIGRATION)
        val originalFrameId = Frame.Id("frame:existing")
        val input = recording(atlas)
        val duplicate = assertFailsWith<DuplicateMemoryRecordException> {
            store.recordFixture(project, input.copy(frame = AssertionRepository.FrameInput.New(
                AssertionRepository.DefinitionInput.Existing(FrameDefinition.Id("definition:existing")),
                mapOf(usersRole to listOf(EntityReference(atlas))),
            )), actor)
        }
        assertEquals(DuplicateMemoryRecordException.RecordType.FRAME, duplicate.recordType)
        assertEquals(originalFrameId.value, duplicate.existingId)
        assertEquals(MemorySnapshot(project, 1), duplicate.snapshot)

        val recorded = store.recordFixture(project, input.copy(frame = AssertionRepository.FrameInput.Existing(originalFrameId)), actor)
        assertEquals(originalFrameId, recorded.evidence.frame.id)
        assertEquals(1L, recorded.evidence.frame.createdInRevision)
        assertEquals(listOf<Frame.RoleValue>(EntityReference(atlas)), recorded.evidence.frame.roleValues[usersRole])
        assertEquals(2L, recorded.snapshot.revision)
        assertEquals(recorded.evidence, store.list(recorded.snapshot, atlas, 10).single())
    }

    @Test
    fun `Source fingerprint includes origin and stored observation time and checks exact fields`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        store.create(project, atlas, "Atlas", emptySet(), actor)
        val input = recording(atlas)
        val initial = input.source as AssertionRepository.SourceInput.New
        val first = store.recordFixture(project, input, actor)
        val meta = first.evidence.source
        val original = Source(meta.namespace, meta.id, initial.content, meta.locator, meta.observedAt, meta.createdInRevision)
        val observedAt = assertNotNull(initial.observedAt)
        assertFalse(original.contentFingerprint().contentEquals(
            original.copy(observedAt = observedAt + 1_000.nanoseconds).contentFingerprint(),
        ))
        val independent = initial.copy(locator = Source.Locator("document", "atlas-notes-mirror"))
        val next = input.copy(source = independent, frame = AssertionRepository.FrameInput.Existing(first.evidence.frame.id))
        val second = store.recordFixture(project, next, actor)
        source.simulateFingerprintMatch("semantic_memory_sources", "source_id", original.id.value, second.evidence.source.id.value)

        val duplicate = assertFailsWith<DuplicateMemoryRecordException> {
            store.recordFixture(project, next.copy(source = independent.copy(observedAt = observedAt + 999.nanoseconds)), actor)
        }
        assertEquals(DuplicateMemoryRecordException.RecordType.SOURCE, duplicate.recordType)
        assertEquals(second.evidence.source.id.value, duplicate.existingId)
        assertEquals(second.snapshot, duplicate.snapshot)
        assertEquals(second.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
    }

    @Test
    fun `FrameDefinition fingerprint ignores role map order and checks descriptions on a fingerprint match`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        store.create(project, atlas, "Atlas", emptySet(), actor)
        val input = recording(atlas)
        val first = store.recordFixture(project, input, actor)
        val frame = input.frame as AssertionRepository.FrameInput.New
        val definition = frame.definition as AssertionRepository.DefinitionInput.New
        val roles = definition.roles.mapValues { (id, role) ->
            if (id == usersRole) role.copy(description = "The component using the technology.") else role
        }
        val next = input.copy(source = AssertionRepository.SourceInput.Existing(first.evidence.source.id),
            frame = frame.copy(definition = definition.copy(roles = roles)))
        val second = store.recordFixture(project, next, actor)
        source.simulateFingerprintMatch("semantic_memory_frame_definitions", "definition_id",
            first.evidence.definition.id.value, second.evidence.definition.id.value)

        val reordered = linkedMapOf(toolRole to roles.getValue(toolRole), usersRole to roles.getValue(usersRole))
        val duplicate = assertFailsWith<DuplicateMemoryRecordException> {
            store.recordFixture(project, next.copy(frame = frame.copy(definition = definition.copy(roles = reordered))), actor)
        }
        assertEquals(DuplicateMemoryRecordException.RecordType.FRAME_DEFINITION, duplicate.recordType)
        assertEquals(second.evidence.definition.id.value, duplicate.existingId)
        assertEquals(second.snapshot, duplicate.snapshot)
        assertEquals(second.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
    }

    @Test
    fun `Frame fingerprint preserves typed role order and exact comparison skips a collision`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        store.create(project, atlas, "Atlas", emptySet(), actor)
        val typedValues = listOf(Frame.RoleValue.Text(Long.MAX_VALUE.toString()), Frame.RoleValue.Integer(Long.MAX_VALUE),
            Frame.RoleValue.Text("в проде 📌"))
        val input = recording(atlas)
        val firstDraft = (input.frame as AssertionRepository.FrameInput.New).copy(roleValues = mapOf(
            usersRole to listOf(EntityReference(atlas)), toolRole to typedValues,
        ))
        val first = store.recordFixture(project, input.copy(frame = firstDraft), actor)
        val reversed = listOf(typedValues[1], typedValues[0], typedValues[2])
        val secondDraft = AssertionRepository.FrameInput.New(
            AssertionRepository.DefinitionInput.Existing(first.evidence.definition.id),
            mapOf(usersRole to listOf(EntityReference(atlas)), toolRole to reversed),
        )
        val next = input.copy(source = AssertionRepository.SourceInput.Existing(first.evidence.source.id), frame = secondDraft)
        val second = store.recordFixture(project, next, actor)
        assertNotEquals(first.evidence.frame.id, second.evidence.frame.id)

        source.simulateFingerprintMatch("semantic_memory_frames", "frame_id", first.evidence.frame.id.value, second.evidence.frame.id.value)
        val mapInDifferentOrder = mapOf(toolRole to reversed, usersRole to listOf(EntityReference(atlas)))
        val duplicate = assertFailsWith<DuplicateMemoryRecordException> {
            store.recordFixture(project, next.copy(frame = secondDraft.copy(roleValues = mapInDifferentOrder)), actor)
        }
        assertEquals(DuplicateMemoryRecordException.RecordType.FRAME, duplicate.recordType)
        assertEquals(second.evidence.frame.id.value, duplicate.existingId)
        assertEquals(second.snapshot, duplicate.snapshot)
        assertEquals(second.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
    }

    // Give the older, different record the same fingerprint to exercise the exact comparison.
    private fun PGSimpleDataSource.simulateFingerprintMatch(table: String, idColumn: String, earlierId: String, laterId: String) {
        connection.use { connection ->
            connection.prepareStatement("""
                UPDATE $table earlier SET content_fingerprint = later.content_fingerprint
                FROM $table later
                WHERE earlier.namespace = ? AND later.namespace = earlier.namespace
                    AND earlier.$idColumn = ? AND later.$idColumn = ? AND earlier.content_fingerprint <> later.content_fingerprint
            """.trimIndent()).use { statement ->
                statement.setString(1, project.value)
                statement.setString(2, earlierId)
                statement.setString(3, laterId)
                assertEquals(1, statement.executeUpdate())
            }
        }
    }

    @Test
    fun `Assertion search follows active evidence immediately and never crosses banks`() = database { store ->
        val tool = Entity.Id("entity:postgres")
        for (bank in listOf(project, otherProject)) {
            store.create(bank, atlas, "Atlas", emptySet(), actor)
            store.create(bank, tool, "PostgreSQL", emptySet(), actor)
        }
        val local = store.record(project, recording(tool), actor, AssertionSearchRepository.QuoteEmbedder {
            MemoryEmbedding(model, listOf(0f, 1f, 0f))
        }, frameEmbedder)
        val foreign = store.recordFixture(otherProject, recording(tool), actor)
        assertEquals(AssertionSearchRepository.Result(local.snapshot, listOf(local.evidence), true),
            store.searchAssertions(project, model, unitVector))
        assertEquals(listOf(foreign.evidence), store.searchAssertions(otherProject, model, unitVector).assertions)
        assertTrue(store.prepareReindexBatch(project, model).excerpts.isEmpty())

        val revisedQuote = "Atlas runs PostgreSQL for reporting."
        val revise = store.change(project, AssertionRepository.ChangeRequest.Revise(local.evidence.assertion.id,
            recording(tool).withQuote(revisedQuote, local.evidence.frame.id)), actor, AssertionSearchRepository.QuoteEmbedder { quote ->
            assertEquals(revisedQuote, quote)
            MemoryEmbedding(model, unitVector)
        }, frameEmbedder)
        val replacement = assertNotNull(revise.change.replacementAssertionId)
        assertEquals(replacement, store.searchAssertions(project, model, unitVector).assertions.single().assertion.id)
        val restoredEmbedder = AssertionSearchRepository.QuoteEmbedder { quote ->
            assertEquals(local.evidence.quote, quote)
            MemoryEmbedding(model, unitVector)
        }
        store.undo(MemorySnapshot(project, revise.change.createdInRevision), actor, restoredEmbedder, frameEmbedder)
        assertEquals(listOf(local.evidence), store.searchAssertions(project, model, unitVector).assertions)

        val retracted = store.change(project, AssertionRepository.ChangeRequest.Retract(local.evidence.assertion.id), actor,
            AssertionSearchRepository.QuoteEmbedder { error("Retraction must not call the embedding model") },
            FrameSearchRepository.Embedder { error("Retraction must not embed Frames") })
        val withdrawnSnapshot = MemorySnapshot(project, retracted.change.createdInRevision)
        assertEquals(AssertionSearchRepository.Result(withdrawnSnapshot, emptyList(), true), store.searchAssertions(project, model, unitVector))
        assertEquals(listOf(local.evidence), store.list(local.snapshot, atlas, 1))
        assertTrue(store.prepareReindexBatch(project, model).excerpts.isEmpty())

        val failure = assertFailsWith<IllegalStateException> {
            store.undo(withdrawnSnapshot, actor, AssertionSearchRepository.QuoteEmbedder { error("Synthetic provider failure") }, frameEmbedder)
        }
        assertEquals("Synthetic provider failure", failure.message)
        assertEquals(withdrawnSnapshot, store.searchAssertions(project, model, unitVector).snapshot)
        assertTrue(store.searchAssertions(project, model, unitVector).assertions.isEmpty())
        store.undo(withdrawnSnapshot, actor, restoredEmbedder, frameEmbedder)
        assertEquals(AssertionSearchRepository.Result(local.snapshot, listOf(local.evidence), true),
            store.searchAssertions(project, model, unitVector))
    }

    @Test
    fun `quote embedding runs outside the bank lock and publication rechecks the draft`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        store.create(project, atlas, "Atlas", emptySet(), actor)
        val basis = store.create(project, Entity.Id("entity:postgres"), "PostgreSQL", emptySet(), actor).snapshot
        val input = recording(Entity.Id("entity:postgres"))
        val recorded = store.record(project, input, actor, AssertionSearchRepository.QuoteEmbedder {
            source.connection.use { connection ->
                connection.prepareStatement("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))").use { statement ->
                    statement.setString(1, "semantic-memory:${project.value}")
                    statement.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        assertTrue(rows.getBoolean(1), "Embedding must not hold the bank write lock")
                    }
                }
            }
            assertEquals(basis, store.searchAssertions(project, model, unitVector).snapshot)
            assertTrue(store.searchAssertions(project, model, unitVector).assertions.isEmpty())
            MemoryEmbedding(model, unitVector)
        }, frameEmbedder)
        val secondQuote = "Atlas schedules maintenance at dawn."
        val draft = input.withQuote(secondQuote, recorded.evidence.frame.id)
        val conflict = assertFailsWith<DuplicateMemoryRecordException> {
            store.record(project, draft, actor, AssertionSearchRepository.QuoteEmbedder {
                store.recordFixture(project, draft, actor)
                MemoryEmbedding(model, unitVector)
            }, frameEmbedder)
        }
        assertEquals(DuplicateMemoryRecordException.RecordType.SOURCE, conflict.recordType)
        val result = store.searchAssertions(project, model, unitVector)
        assertEquals(recorded.snapshot.revision + 1, result.snapshot.revision)
        assertEquals(setOf(recorded.evidence.quote, secondQuote), result.assertions.map { it.quote }.toSet())
    }

    @Test
    fun `explicit reindex fills bounded batches without mixing generations`() = database { store ->
        val newModel = MemoryEmbedding.Model("embedding-v2", "local", "test-v2", 2)
        val newVector = listOf(1f, 0f)
        val tool = Entity.Id("entity:postgres")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        store.create(project, tool, "PostgreSQL", emptySet(), actor)
        val first = store.recordFixture(project, recording(tool), actor)
        repeat(AssertionSearchRepository.REINDEX_BATCH_SIZE) { i ->
            store.recordFixture(project, recording(tool).withQuote("Atlas Postgres note $i.", first.evidence.frame.id), actor)
        }
        val old = store.searchAssertions(project, model, unitVector)
        assertEquals(AssertionSearchRepository.CANDIDATE_LIMIT, old.assertions.size)
        assertTrue(old.indexComplete)
        val obsolete = store.prepareReindexBatch(project, model)
        assertTrue(obsolete.excerpts.isEmpty())
        val changeWithoutReindex = assertFailsWith<IllegalStateException> {
            store.record(project, recording(tool).withQuote("Must not mix models.", first.evidence.frame.id), actor,
                AssertionSearchRepository.QuoteEmbedder { MemoryEmbedding(newModel, newVector) }, frameEmbedder)
        }
        assertContains(changeWithoutReindex.message.orEmpty(), "memory_assertion_reindex")
        assertEquals(old.snapshot, store.searchAssertions(project, model, unitVector).snapshot)
        assertEquals(AssertionSearchRepository.Result(old.snapshot, emptyList(), false), store.searchAssertions(project, newModel, newVector))

        val switched = store.prepareReindexBatch(project, newModel)
        assertEquals(AssertionSearchRepository.REINDEX_BATCH_SIZE, switched.excerpts.size)
        assertEquals(old, store.searchAssertions(project, model, unitVector), "Preparing a batch must not rotate the index")
        assertEquals(AssertionSearchRepository.ReindexResult(switched.excerpts.size, false),
            store.publishReindexBatch(switched, List(switched.excerpts.size) { newVector }))
        assertFailsWith<IllegalStateException> { store.publishReindexBatch(obsolete, emptyList()) }
        assertTrue(store.searchAssertions(project, model, unitVector).assertions.isEmpty())
        val last = store.prepareReindexBatch(project, newModel)
        assertNotEquals(switched.expectedGeneration, last.expectedGeneration)
        assertEquals(1, last.excerpts.size)
        assertEquals(AssertionSearchRepository.ReindexResult(1, true), store.publishReindexBatch(last, listOf(newVector)))
        assertTrue(store.searchAssertions(project, newModel, newVector).indexComplete)
        assertTrue(store.prepareReindexBatch(project, newModel).excerpts.isEmpty())
    }

    @Test
    fun `upgrade keeps indexed quotes and explicitly fills only missing active excerpts`() =
        withDatabase(includeAssertionSearch = false) { source ->
            val store = PostgresSemanticMemoryStore(source)
            val tool = Entity.Id("entity:postgres")
            store.create(project, atlas, "Atlas", emptySet(), actor)
            store.create(project, tool, "PostgreSQL", emptySet(), actor)

            // Seed records as they were written before V123 provided an index.
            val withdrawn = legacyWrite(source, recording(tool))
            source.connection.use { connection ->
                connection.autoCommit = false
                val revisions = PostgresSemanticRevisions(connection, project)
                val revision = revisions.next(Clock.System.now(), actor)
                revisions.publish(revision)
                PostgresSemanticAssertionRecords(connection).insertChange(Assertion.Change(project, withdrawn.assertion.id, revision.number), null)
                connection.commit()
            }
            val indexed = legacyWrite(source, recording(tool).withQuote("An already indexed quote.", withdrawn.frame.id))
            val quote = "Atlas will keep PostgreSQL."
            val missing = legacyWrite(source, recording(tool).withQuote(quote, withdrawn.frame.id).copy(
                source = AssertionRepository.SourceInput.New("📌 Header\n$quote\nFooter", locator = null, observedAt = null),
            ))
            applyMemoryMigrations(source, ASSERTION_SEARCH_MIGRATION)
            val before = store.prepareReindexBatch(project, model)
            assertEquals(setOf(indexed.assertion.id, missing.assertion.id), before.excerpts.map { it.assertionId }.toSet())
            val ready = before.copy(excerpts = before.excerpts.filter { it.assertionId == indexed.assertion.id })
            assertEquals(AssertionSearchRepository.ReindexResult(1, false), store.publishReindexBatch(ready, listOf(unitVector)))
            val searchBefore = store.searchAssertions(project, model, unitVector)
            assertEquals(listOf(indexed), searchBefore.assertions)

            applyMemoryMigrations(source, SYNCHRONOUS_SEARCH_MIGRATION)
            assertEquals(searchBefore, store.searchAssertions(project, model, unitVector))
            val backfill = store.prepareReindexBatch(project, model)
            assertEquals(listOf(AssertionSearchRepository.Excerpt(missing.assertion.id, quote)), backfill.excerpts)
            assertEquals(AssertionSearchRepository.ReindexResult(1, true), store.publishReindexBatch(backfill, listOf(unitVector)))
            val result = store.searchAssertions(project, model, unitVector)
            assertEquals(searchBefore.snapshot, result.snapshot, "Index maintenance does not publish a memory revision")
            assertTrue(result.indexComplete)
            assertEquals(setOf(indexed, missing), result.assertions.toSet())
        }

    @Test
    fun `rename publishes up to ten Frame vectors atomically and warns once above the limit`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        store.create(project, atlas, "Atlas", emptySet(), actor)
        val unused = Entity.Id("entity:unused")
        store.create(project, unused, "Unused", emptySet(), actor)
        val forbidden = FrameSearchRepository.Embedder { error("This rename must not call the model") }
        assertNull(store.rename(project, unused, "Still unused", actor, forbidden).warning)
        val first = store.recordFixture(project, portFrame(8000), actor).evidence
        for (port in 8001..8009) store.recordFixture(project, portFrame(port, first.definition.id), actor)
        // Two role references and two quotations still count as one affected Frame.
        store.recordFixture(project, recording(atlas).withQuote("Independent report on the first port.", first.frame.id), actor)
        val before = store.searchFrameContext(project, MemoryEmbedding(model, unitVector), 10)
        assertEquals(10, before.frames.size)
        val originalVectors = storedFrameVectors(source)
        assertEquals(10, originalVectors.size)

        val failure = assertFailsWith<IllegalStateException> {
            store.rename(project, atlas, "Orion", actor, FrameSearchRepository.Embedder { error("Frame provider unavailable") })
        }
        assertEquals("Frame provider unavailable", failure.message)
        assertEquals("Atlas", store.find(before.snapshot, atlas)?.canonicalName)
        assertEquals(before.snapshot, store.searchFrameContext(project, MemoryEmbedding(model, unitVector), 10).snapshot)
        assertEquals(originalVectors, storedFrameVectors(source))

        var calls = 0
        val renamedVector = MemoryEmbedding(model, listOf(0f, 1f, 0f))
        val renamed = store.rename(project, atlas, "Orion", actor, FrameSearchRepository.Embedder { texts ->
            calls++
            assertEquals(10, texts.size)
            assertTrue(texts.all { "Orion" in it && "Atlas" !in it && "entity:atlas" !in it })
            source.connection.use { connection ->
                connection.prepareStatement("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))").use { statement ->
                    statement.setString(1, "semantic-memory:${project.value}")
                    statement.executeQuery().use { rows -> assertTrue(rows.next()); assertTrue(rows.getBoolean(1)) }
                }
            }
            texts.map { renamedVector }
        })
        assertEquals(1, calls)
        assertNull(renamed.warning)
        assertEquals("Orion", store.find(renamed.snapshot, atlas)?.canonicalName)
        val changedVectors = storedFrameVectors(source)
        assertEquals(originalVectors.keys, changedVectors.keys)
        assertTrue(changedVectors.keys.all { changedVectors[it] != originalVectors[it] })
        val undone = store.undo(renamed.snapshot, actor, AssertionSearchRepository.QuoteEmbedder { error("Not a quote Undo") },
            FrameSearchRepository.Embedder { texts ->
                assertEquals(10, texts.size)
                assertTrue(texts.all { "Atlas" in it && "Orion" !in it })
                texts.map { MemoryEmbedding(model, unitVector) }
            })
        assertNull(undone.warning)
        assertEquals(before.snapshot, undone.snapshot)
        assertEquals(originalVectors, storedFrameVectors(source))

        store.recordFixture(project, portFrame(8010, first.definition.id), actor)
        val elevenVectors = storedFrameVectors(source)
        assertEquals(11, elevenVectors.size)
        val large = store.rename(project, atlas, "Vega", actor, forbidden)
        assertEquals(MemoryWriteWarning.FRAME_EMBEDDINGS_NOT_UPDATED, large.warning)
        assertEquals("Vega", store.find(large.snapshot, atlas)?.canonicalName)
        assertEquals(elevenVectors, storedFrameVectors(source))
        val search = store.searchFrameContext(project, MemoryEmbedding(model, unitVector), 10)
        assertEquals("Vega", search.entityNames[atlas])
        assertTrue(search.indexComplete, "Coverage does not track a skipped rename")
        val undoLarge = store.undo(large.snapshot, actor, fixtureEmbedder, forbidden)
        assertEquals(MemoryWriteWarning.FRAME_EMBEDDINGS_NOT_UPDATED, undoLarge.warning)
        assertEquals(elevenVectors, storedFrameVectors(source))
    }

    @Test
    fun `Frame search upgrade indexes active Frames in bounded batches without touching quote vectors`() =
        withDatabase(includeFrameSearch = false) { source ->
            val store = PostgresSemanticMemoryStore(source)
            store.create(project, atlas, "Atlas", emptySet(), actor)
            val first = legacyWrite(source, portFrame(8000), publishQuoteVector = true)
            for (port in 8001..8010) legacyWrite(source, portFrame(port, first.definition.id), publishQuoteVector = true)
            legacyWrite(source, recording(atlas).withQuote("Another quote for the first Frame.", first.frame.id), publishQuoteVector = true)
            val quotes = store.searchAssertions(project, model, unitVector)
            applyMemoryMigrations(source, FRAME_SEARCH_MIGRATION, FRAME_DEFINITION_NAME_MIGRATION, FRAME_DEFINITION_EMBEDDINGS_MIGRATION)
            val context = MemoryEmbedding(model, unitVector)
            val missing = store.searchFrameContext(project, context, 10)
            assertFalse(missing.indexComplete)
            assertTrue(missing.frames.isEmpty())
            val firstBatch = store.prepareFrameReindexBatch(project, model)
            assertEquals(FrameSearchRepository.REINDEX_BATCH_SIZE, firstBatch.documents.size)
            assertEquals(10, firstBatch.documents.map { it.frameId }.distinct().size)
            assertTrue(firstBatch.documents.all { "Atlas" in it.text && "Another quote" !in it.text && "entity:atlas" !in it.text })
            assertEquals(listOf(first.definition.id), firstBatch.definitionDocuments.map { it.definitionId })
            assertEquals(FrameSearchRepository.ReindexResult(10, 1, false),
                store.publishFrameReindexBatch(firstBatch, List(10) { context }, listOf(context)))
            val second = store.prepareFrameReindexBatch(project, model)
            assertEquals(1, second.documents.size)
            assertEquals(FrameSearchRepository.ReindexResult(1, 0, true),
                store.publishFrameReindexBatch(second, listOf(context), emptyList()))
            assertEquals(11, storedFrameVectors(source).size)
            assertEquals(quotes.snapshot, store.searchFrameContext(project, context, 10).snapshot)
            assertEquals(quotes, store.searchAssertions(project, model, unitVector))

            val otherModel = MemoryEmbedding.Model("another", "local", "test-v2", 2)
            val another = MemoryEmbedding(otherModel, listOf(1f, 0f))
            assertFalse(store.searchFrameContext(project, another, 10).indexComplete)
            val rotation = store.prepareFrameReindexBatch(project, otherModel)
            val obsolete = store.prepareFrameReindexBatch(project, model)
            assertEquals(FrameSearchRepository.ReindexResult(10, 1, false),
                store.publishFrameReindexBatch(rotation, List(10) { another }, listOf(another)))
            assertFalse(store.searchFrameContext(project, context, 10).indexComplete)
            assertTrue(store.searchFrameContext(project, context, 10).frames.isEmpty())
            assertTrue(store.searchFrameDefinitionContext(project, context, 10).definitions.isEmpty())
            assertEquals(listOf(first.definition), store.searchFrameDefinitionContext(project, another, 10).definitions)
            assertFailsWith<IllegalStateException> { store.publishFrameReindexBatch(obsolete, emptyList(), emptyList()) }
            assertEquals(quotes, store.searchAssertions(project, model, unitVector))
        }

    @Test
    fun `Frame definition migration backfills schemas without replacing existing Frame and quote vectors`() =
        withDatabase(includeDefinitionEmbeddings = false) { source ->
            val store = PostgresSemanticMemoryStore(source)
            store.create(project, atlas, "Atlas", emptySet(), actor)
            val first = legacyWrite(source, portFrame(8765), publishQuoteVector = true)
            val vector = MemoryEmbedding(model, unitVector)
            source.connection.use { connection ->
                connection.autoCommit = false
                PostgresSemanticFrameSearch(connection, project).put(first.frame.id, vector)
                connection.commit()
            }
            val precedingVectors = storedFrameVectors(source)
            val precedingQuotes = store.searchAssertions(project, model, unitVector)
            val preceding = store.searchFrameContext(project, vector, 10)
            applyMemoryMigrations(source, FRAME_DEFINITION_EMBEDDINGS_MIGRATION)
            assertEquals(preceding, store.searchFrameContext(project, vector, 10))
            val missing = store.searchFrameDefinitionContext(project, vector, 10)
            assertTrue(missing.definitions.isEmpty())
            assertFalse(missing.indexComplete)
            val batch = store.prepareFrameReindexBatch(project, model)
            assertTrue(batch.documents.isEmpty())
            val document = batch.definitionDocuments.single()
            assertEquals(first.definition.id, document.definitionId)
            assertContains(document.text, "port: Setting role.")
            assertFalse(document.text.contains("Atlas"))
            assertFalse(document.text.contains("8765"))
            assertEquals(FrameSearchRepository.ReindexResult(0, 1, true),
                store.publishFrameReindexBatch(batch, emptyList(), listOf(vector)))
            val indexed = store.searchFrameDefinitionContext(project, vector, 10)
            assertEquals(preceding.snapshot, indexed.snapshot)
            assertEquals(listOf(first.definition), indexed.definitions)
            assertTrue(indexed.indexComplete)
            assertEquals(precedingVectors, storedFrameVectors(source))
            assertEquals(precedingQuotes, store.searchAssertions(project, model, unitVector))
        }

    private fun storedFrameVectors(source: PGSimpleDataSource): Map<Frame.Id, String> = source.connection.use { connection ->
        connection.prepareStatement("SELECT frame_id, embedding::text FROM semantic_memory_frame_search_vectors WHERE namespace = ?").use {
            it.setString(1, project.value)
            it.executeQuery().use { rows -> buildMap { while (rows.next()) put(Frame.Id(rows.getString(1)), rows.getString(2)) } }
        }
    }

    private fun portFrame(port: Int, definitionId: FrameDefinition.Id? = null): AssertionRepository.Recording {
        val portRole = FrameDefinition.Role.Id("port")
        val definition = definitionId?.let { AssertionRepository.DefinitionInput.Existing(it) } ?: AssertionRepository.DefinitionInput.New(
            "service_settings", "Service listener settings.", listOf(usersRole, toolRole, portRole).associateWith { FrameDefinition.Role(it, "Setting role.") },
        )
        val quote = "The endpoint uses port $port."
        return AssertionRepository.Recording(
            AssertionRepository.SourceInput.New(quote, locator = null, observedAt = null),
            AssertionRepository.AnchorInput.Quote(quote),
            AssertionRepository.FrameInput.New(definition, mapOf(
                usersRole to listOf(EntityReference(atlas)), toolRole to listOf(EntityReference(atlas)),
                portRole to listOf(Frame.RoleValue.Integer(port.toLong())),
            )),
        )
    }

    private fun AssertionRepository.Recording.withQuote(quote: String, frameId: Frame.Id) = copy(
        source = AssertionRepository.SourceInput.New(quote, locator = null, observedAt = null),
        anchor = AssertionRepository.AnchorInput.Quote(quote),
        frame = AssertionRepository.FrameInput.Existing(frameId),
    )

    @Test
    fun `exact Frame reads use existing data without reading Source rows unless requested`() = withDatabase(includeFrameRead = false) { source ->
        val store = PostgresSemanticMemoryStore(source)
        val tool = Entity.Id("entity:postgres")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        store.create(project, tool, "PostgreSQL", emptySet(), actor)
        val write = legacyWrite(source, recording(tool), publishQuoteVector = true)
        val head = MemorySnapshot(project, write.assertion.createdInRevision)
        applyMemoryMigrations(source, EXACT_FRAME_READ_MIGRATION)

        val inspectedSql = mutableListOf<String>()
        val inspected = object : DataSource by source {
            override fun getConnection(): Connection {
                val connection = source.connection
                return object : Connection by connection {
                    override fun prepareStatement(sql: String): PreparedStatement {
                        inspectedSql += sql
                        return connection.prepareStatement(sql)
                    }
                }
            }
        }
        val migrated = PostgresSemanticMemoryStore(inspected)
        val selection = MemorySnapshot.Selection(revision = head.revision)
        val exact = FrameReadRepository.Exact(filters = listOf(FrameReadRepository.RoleFilter(EntityReference(atlas))))
        val expected = FrameReadRepository.Result(head, listOf(FrameReadRepository.Entry(write.frame, write.definition)))
        val ids = listOf(write.frame.id)
        assertEquals(expected, migrated.searchFrames(project, selection, exact, 4, null))
        assertEquals(expected, migrated.getFrames(project, selection, ids, includeQuotes = false))
        assertTrue(inspectedSql.none { "semantic_memory_sources" in it })
        val withQuotes = migrated.getFrames(project, selection, ids, includeQuotes = true)
        assertEquals(listOf(write), withQuotes.frames.single().quotes?.evidence)
        assertTrue(inspectedSql.any { "semantic_memory_sources" in it })
        assertEquals(listOf(write), migrated.searchAssertions(project, model, unitVector).assertions)
    }

    private fun legacyWrite(
        source: PGSimpleDataSource, recording: AssertionRepository.Recording, publishQuoteVector: Boolean = false,
    ): Assertion.Evidence = source.connection.use { connection ->
        connection.autoCommit = false
        val revisions = PostgresSemanticRevisions(connection, project)
        val head = MemorySnapshot(project, checkNotNull(revisions.find(MemorySnapshot.Selection())).number)
        val revision = revisions.next(Clock.System.now(), actor)
        val records = PostgresSemanticAssertionRecords(connection)
        val prepared = records.prepare(head, revision.number, recording)
        revisions.publish(revision)
        records.insert(prepared)
        if (publishQuoteVector) {
            val quotes = PostgresSemanticAssertionSearch(connection, project)
            quotes.add(prepared.evidence.assertion.id, quotes.generationForWrite(model), MemoryEmbedding(model, unitVector))
        }
        connection.commit()
        prepared.evidence
    }

    private suspend fun PostgresSemanticMemoryStore.recordFixture(
        namespace: MemoryNamespace, input: AssertionRepository.Recording, actor: MemoryRevision.Actor,
    ) = record(namespace, input, actor, fixtureEmbedder, frameEmbedder)

    private suspend fun PostgresSemanticMemoryStore.changeFixture(
        namespace: MemoryNamespace, input: AssertionRepository.ChangeRequest, actor: MemoryRevision.Actor,
    ) = change(namespace, input, actor, fixtureEmbedder, frameEmbedder)

    private suspend fun PostgresSemanticMemoryStore.undoFixture(expected: MemorySnapshot, actor: MemoryRevision.Actor) =
        undo(expected, actor, fixtureEmbedder, frameEmbedder)

    private fun Entity.State.nameHit(match: EntitySearchHit.Match = EntitySearchHit.Match.EXACT_CANONICAL_NAME) =
        EntitySearchHit(entity.id, canonicalName, match)

    private suspend fun PostgresSemanticMemoryStore.list(
        snapshot: MemorySnapshot,
        entityId: Entity.Id,
        limit: Int,
        after: AssertionRepository.Position? = null,
    ): List<Assertion.Evidence> =
        list(snapshot.namespace, MemorySnapshot.Selection(revision = snapshot.revision), entityId, limit, after).assertions

    private suspend fun PostgresSemanticMemoryStore.find(snapshot: MemorySnapshot, id: Entity.Id): Entity.State? =
        find(snapshot.namespace, MemorySnapshot.Selection(revision = snapshot.revision), id).entity

    private suspend fun PostgresSemanticMemoryStore.search(snapshot: MemorySnapshot, query: String, limit: Int): List<EntitySearchHit> =
        search(snapshot.namespace, MemorySnapshot.Selection(revision = snapshot.revision), query.entityNameKey(), limit).matches

    private val usersRole = FrameDefinition.Role.Id("user")
    private val toolRole = FrameDefinition.Role.Id("tool")

    private fun recording(tool: Entity.Id) = AssertionRepository.Recording(
        AssertionRepository.SourceInput.New("📌 Note: Atlas uses PostgreSQL.\n",
            Source.Locator("document", "atlas-notes"), Instant.parse("2025-12-31T23:55:00Z")),
        AssertionRepository.AnchorInput.Quote("Atlas uses PostgreSQL."),
        AssertionRepository.FrameInput.New(AssertionRepository.DefinitionInput.New("uses", "A system uses a technology.", mapOf(
            usersRole to FrameDefinition.Role(usersRole, "The user of the technology."),
            toolRole to FrameDefinition.Role(toolRole, "The technology used."),
        )), mapOf(usersRole to listOf(EntityReference(atlas)), toolRole to listOf(EntityReference(tool)))),
    )

    private fun database(block: suspend (PostgresSemanticMemoryStore) -> Unit) = withDatabase { source ->
        block(PostgresSemanticMemoryStore(source))
    }

    private fun withDatabase(
        includeRoleLiterals: Boolean = true,
        includeAssertionSearch: Boolean = includeRoleLiterals,
        includeFrameRead: Boolean = includeAssertionSearch,
        includeFrameSearch: Boolean = includeFrameRead,
        includeDefinitionEmbeddings: Boolean = includeFrameSearch,
        block: suspend (PGSimpleDataSource) -> Unit,
    ) = runBlocking<Unit> {
        val schema = "semantic_memory_${UUID.randomUUID().toString().replace("-", "")}"
        val admin = dataSource()
        admin.connection.use { connection -> connection.createStatement().use {
            it.execute("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public")
            it.execute("CREATE SCHEMA $schema")
        } }
        try {
            val source = dataSource("$schema,public")
            applyMemoryMigrations(source,
                "V116__semantic_memory_entities.sql", "V117__semantic_memory_assertions.sql",
                "V118__semantic_memory_assertion_changes.sql", "V119__semantic_memory_revision_undos.sql",
            )
            if (includeRoleLiterals) applyMemoryMigrations(source, ROLE_LITERALS_MIGRATION, FRAME_FINGERPRINTS_MIGRATION)
            if (includeAssertionSearch) applyMemoryMigrations(source, ASSERTION_SEARCH_MIGRATION, SYNCHRONOUS_SEARCH_MIGRATION)
            if (includeFrameRead) applyMemoryMigrations(source, EXACT_FRAME_READ_MIGRATION)
            if (includeFrameSearch) applyMemoryMigrations(source, FRAME_SEARCH_MIGRATION, FRAME_DEFINITION_NAME_MIGRATION)
            if (includeDefinitionEmbeddings) applyMemoryMigrations(source, FRAME_DEFINITION_EMBEDDINGS_MIGRATION)
            block(source)
        } finally {
            admin.connection.use { connection -> connection.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") } }
        }
    }

    private fun applyMemoryMigrations(source: PGSimpleDataSource, vararg files: String) {
        source.connection.use { connection -> connection.createStatement().use { statement ->
            for (file in files) {
                val migration = checkNotNull(javaClass.getResource("/db/migration/postgres/$file"))
                statement.execute(migration.readText())
            }
        } }
    }

    private fun fixedClock(at: Instant): Clock = object : Clock {
        override fun now(): Instant = at
    }

    private fun DataSource.beforeWriteCommit(assertions: () -> Unit): DataSource = object : DataSource by this {
        override fun getConnection(): Connection {
            val delegate = this@beforeWriteCommit.connection
            return object : Connection by delegate {
                override fun commit() {
                    if (!delegate.isReadOnly) assertions()
                    delegate.commit()
                }
            }
        }
    }

    private fun dataSource(schema: String? = null) = PGSimpleDataSource().apply {
        setURL(requireNotNull(System.getenv("GROMOZEKA_POSTGRES_URL")))
        user = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_USER"))
        password = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_PASSWORD"))
        currentSchema = schema
    }
}

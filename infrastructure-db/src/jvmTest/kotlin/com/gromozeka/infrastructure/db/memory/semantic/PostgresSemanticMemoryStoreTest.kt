package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.*
import com.gromozeka.domain.model.memory.semantic.Frame.RoleValue.EntityReference
import java.sql.Connection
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
        const val ROLE_LITERALS_MIGRATION = "V119__semantic_memory_frame_role_literals.sql"
        const val FRAME_FINGERPRINTS_MIGRATION = "V121__semantic_memory_frame_content_fingerprints.sql"
    }

    private val project = MemoryNamespace("project:atlas")
    private val otherProject = MemoryNamespace("project:other")
    private val actor = MemoryRevision.Actor(User.Id("operator"))
    private val agent = actor.copy(agentDefinitionId = AgentDefinition.Id("memory-editor"))
    private val atlas = Entity.Id("entity:atlas")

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
        val renamed = store.rename(project, atlas, "Orion", agent)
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
        assertEquals(listOf(first.entity), store.search(beforeRename, "atlas", 10).map { it.entity })
        assertTrue(store.search(beforeRename, "orion", 10).isEmpty())
        assertEquals(listOf(renamed.entity), store.search(renamed.snapshot, "orion", 10).map { it.entity })
        assertEquals(EntitySearchHit.Match.PREFIX, store.search(renamed.snapshot, "atlas", 10).single().match)
        val unchanged = store.rename(project, atlas, "Orion", actor)
        assertFalse(unchanged.changed)
        assertEquals(renamed.snapshot, unchanged.snapshot)
        assertEquals(published, store.findRevision(project, MemorySnapshot.Selection()))
    }

    @Test
    fun `ranks literal lexical matches without mixing namespaces or removed names`() = database { store ->
        suspend fun create(key: String, name: String, vararg aliases: String) =
            store.create(project, Entity.Id("entity:$key"), name, aliases.toSet(), actor).entity
        val canonical = create("canonical", "Лаборатория")
        val alias = create("alias", "Вега", "Лаборатория", "Вега Lab")
        val prefix = create("prefix", "Лаборатория Север")
        val substring = create("substring", "Новая Лаборатория")
        val literal = create("literal", "Room 100%_A")
        store.create(otherProject, literal.entity.id, "Лаборатория", emptySet(), actor)
        val snapshot = MemorySnapshot(project, 5)

        assertEquals(listOf(
            canonical to EntitySearchHit.Match.EXACT_CANONICAL_NAME,
            alias to EntitySearchHit.Match.EXACT_ALIAS,
            prefix to EntitySearchHit.Match.PREFIX,
            substring to EntitySearchHit.Match.SUBSTRING,
        ), store.search(snapshot, "лаборатория", 10).map { it.entity to it.match })
        assertEquals(canonical, store.search(snapshot, "ЛАБОРАТОРИЯ", 1).single().entity)
        assertEquals(literal, store.search(snapshot, "%_", 10).single().entity)
        assertNull(store.find(MemorySnapshot(otherProject, 1), canonical.entity.id))
        store.rename(project, canonical.entity.id, "Исследовательская группа", actor)
        val promotion = store.rename(project, alias.entity.id, "Лаборатория", actor)
        assertEquals(setOf("Вега Lab"), promotion.entity.aliases)
        assertEquals(EntitySearchHit.Match.EXACT_ALIAS, store.search(snapshot, "лаборатория", 10).first { it.entity == alias }.match)
        assertEquals(EntitySearchHit.Match.EXACT_CANONICAL_NAME,
            store.search(promotion.snapshot, "лаборатория", 10).first { it.entity == promotion.entity }.match)
        assertEquals(listOf(promotion.entity), store.search(promotion.snapshot, "Вега Lab", 10).map { it.entity })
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

        val renamed = store.rename(project, atlas, "IPEK", actor)
        assertEquals("IPEK", renamed.entity.canonicalName)
        assertTrue(renamed.entity.aliases.isEmpty())
        assertEquals(EntitySearchHit.Match.EXACT_CANONICAL_NAME,
            store.search(renamed.snapshot, "ipek", 10).single().match)
        assertTrue(store.search(renamed.snapshot, "i\u0307pek", 10).isEmpty())
        assertEquals(first.entity, store.search(first.snapshot, "i\u0307pek", 10).single().entity)
    }

    @Test
    fun `Greek sigma matches at the end of a prefix and inside an Entity name`() = database { store ->
        val created = store.create(project, atlas, "ΟΣΑ", emptySet(), actor)

        for (prefix in listOf("ΟΣ", "ος", "οσ")) {
            assertEquals(EntitySearchHit(created.entity, EntitySearchHit.Match.PREFIX),
                store.search(created.snapshot, prefix, 10).single())
        }
    }

    @Test
    fun `Unicode spaces match ASCII spaces without changing display names or aliases`() = database { store ->
        val name = "Atlas\u00A0Lab"
        val alias = "Research\u202FLab"
        val created = store.create(project, atlas, name, setOf(alias), actor)

        assertEquals(EntitySearchHit(created.entity, EntitySearchHit.Match.EXACT_CANONICAL_NAME),
            store.search(created.snapshot, "Atlas Lab", 10).single())
        assertEquals(EntitySearchHit(created.entity, EntitySearchHit.Match.EXACT_ALIAS),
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
            assertFailsWith<IllegalArgumentException> { store.rename(project, atlas, name, actor) }
            assertNull(store.findRevision(project, MemorySnapshot.Selection(revision = 2)))
            assertNull(store.find(first.snapshot, newId))
        }
        assertEquals(first.entity, store.find(first.snapshot, atlas))
        val supplementary = store.rename(project, atlas, "\uD801\uDC00 Lab", actor)
        assertEquals(2L, supplementary.snapshot.revision)
        assertEquals(supplementary.entity, store.search(supplementary.snapshot, "\uD801\uDC28 lab", 10).single().entity)
    }

    @Test
    fun `failed publication leaves no revision and reuses no partial state`() = database { store ->
        val first = store.create(project, atlas, "Atlas", emptySet(), actor)
        assertFailsWith<SQLException> { store.create(project, atlas, "Duplicate ID", emptySet(), actor) }
        assertFailsWith<IllegalArgumentException> { store.rename(project, Entity.Id("missing"), "Other", actor) }

        assertNull(store.findRevision(project, MemorySnapshot.Selection(revision = 2)))
        assertEquals(first.entity, store.find(first.snapshot, atlas))
        val renamed = store.rename(project, atlas, "Orion", actor)
        assertEquals(2L, renamed.snapshot.revision)
        assertTrue(store.search(renamed.snapshot, "atlas", 10).isEmpty())
        assertEquals(listOf(first.entity), store.search(first.snapshot, "atlas", 10).map { it.entity })
    }

    @Test
    fun `PostgreSQL enforces the ten alias limit`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        val aliases = (1..10).map { "Alias $it" }.toSet()
        val created = store.create(project, atlas, "Atlas", aliases, actor)
        val failure = assertFailsWith<SQLException> {
            source.connection.use { connection -> connection.createStatement().use { statement ->
                statement.executeUpdate("""
                    UPDATE semantic_memory_entity_versions
                    SET aliases = array_append(aliases, 'Another name'), alias_keys = array_append(alias_keys, 'another name')
                """.trimIndent())
            } }
        }
        assertEquals("23514", failure.sqlState)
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
        assertEquals(writes.map { it.entity }.toSet(), store.search(MemorySnapshot(project, 8), "item", 10).map { it.entity }.toSet())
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
        val original = store.record(project, recording(postgres).copy(source = AssertionRepository.SourceInput.New(
            "Atlas uses PostgreSQL. $laterQuote", null, null,
        )), actor)
        val sameExcerpt = AssertionRepository.Recording(
            AssertionRepository.SourceInput.Existing(original.evidence.source.id),
            AssertionRepository.AnchorInput.Quote(laterQuote),
            AssertionRepository.FrameInput.Existing(original.evidence.frame.id),
        )
        val writes = coroutineScope {
            List(6) { async { runCatching { store.record(project, sameExcerpt, actor) } } }.awaitAll()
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
        val writer = PostgresSemanticMemoryStore(source.beforeCommit {
            runBlocking {
                assertEquals(first.snapshot.revision, reader.findRevision(project, byTime)?.number)
                assertNull(reader.findRevision(project, byNumber))
                assertEquals(first.entity, reader.find(first.snapshot, atlas))
            }
        }, fixedClock(renameTime))

        val renamed = writer.rename(project, atlas, "Orion", actor)

        val revisionAtTime = assertNotNull(reader.findRevision(project, byTime))
        assertEquals(renameTime, revisionAtTime.recordedAt)
        assertEquals(reader.findRevision(project, byNumber), revisionAtTime)
        val snapshotAtTime = MemorySnapshot(project, revisionAtTime.number)
        assertEquals(renamed.snapshot, snapshotAtTime)
        assertEquals(renamed.entity, reader.find(snapshotAtTime, atlas))
        assertEquals(renamed.entity, reader.search(snapshotAtTime, "orion", 10).single().entity)
        assertTrue(reader.search(snapshotAtTime, "atlas", 10).isEmpty())
        assertEquals(first.entity, reader.find(first.snapshot, atlas))
    }

    @Test
    fun `clock moving backward never puts a new revision before its predecessor`() = withDatabase { source ->
        val firstTime = Instant.parse("2000-01-01T10:00:00Z")
        val first = PostgresSemanticMemoryStore(source, fixedClock(firstTime))
            .create(project, atlas, "Atlas", emptySet(), actor)
        val store = PostgresSemanticMemoryStore(source, fixedClock(firstTime - 1.seconds))
        val renamed = store.rename(project, atlas, "Orion", actor)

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
        val first = PostgresSemanticMemoryStore(source, fixedClock(firstAt)).record(project, recording, agent)
        val second = PostgresSemanticMemoryStore(source, fixedClock(secondAt)).record(project, recording.copy(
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
        val first = store.record(project, recording(postgres), actor)
        val second = store.record(project, AssertionRepository.Recording(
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
        for (record in invalid) assertFailsWith<IllegalArgumentException> { store.record(project, record, actor) }
        assertNull(store.findRevision(project, MemorySnapshot.Selection(revision = basis.revision + 1)))
        assertTrue(store.list(basis, atlas, 10).isEmpty())
        val valid = store.record(project, input, actor)
        assertEquals(basis.revision + 1, valid.snapshot.revision)
        val existingSource = AssertionRepository.SourceInput.Existing(valid.evidence.source.id)
        val existingFrame = AssertionRepository.FrameInput.Existing(valid.evidence.frame.id)
        assertFailsWith<IllegalArgumentException> { store.record(otherProject, input.copy(frame = existingFrame), actor) }
        assertFailsWith<IllegalArgumentException> { store.record(otherProject, input.copy(source = existingSource), actor) }
        assertFailsWith<IllegalArgumentException> { store.record(otherProject, input.copy(frame = frame.copy(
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
        val failing = PostgresSemanticMemoryStore(source.beforeCommit { error("Synthetic late failure") }, Clock.System)
        assertFailsWith<IllegalStateException> { failing.record(project, recording(postgres), actor) }
        assertNull(store.findRevision(project, MemorySnapshot.Selection(revision = basis.revision + 1)))
        source.connection.use { connection ->
            for (table in listOf("sources", "frame_definitions", "frame_definition_roles", "frames", "frame_role_values", "assertions")) {
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM semantic_memory_$table").use { rows ->
                        assertTrue(rows.next())
                        assertEquals(0, rows.getInt(1), table)
                    }
                }
            }
        }
        assertEquals(basis.revision + 1, store.record(project, recording(postgres), actor).snapshot.revision)
    }

    @Test
    fun `retraction stores its own Source anchor without creating an Assertion`() = withDatabase { source ->
        val initialTime = Instant.parse("2026-01-01T10:00:00Z")
        val retractedAt = initialTime + 10.seconds
        val store = PostgresSemanticMemoryStore(source, fixedClock(initialTime))
        val postgres = Entity.Id("entity:postgres")
        store.create(project, atlas, "Atlas", emptySet(), actor)
        store.create(project, postgres, "PostgreSQL", emptySet(), actor)
        val original = store.record(project, recording(postgres), actor)
        val id = original.evidence.assertion.id
        val content = "Update: The Atlas team withdrew the database note."
        val quote = "The Atlas team withdrew the database note."
        val evidence = AssertionRepository.ExcerptInput(
            AssertionRepository.SourceInput.New(content, Source.Locator("document", "atlas-update"), initialTime - 30.seconds),
            AssertionRepository.AnchorInput.Quote(quote),
        )
        val writer = PostgresSemanticMemoryStore(source, fixedClock(retractedAt))
        val withdrawal = writer.change(project, AssertionRepository.ChangeRequest.Retract(id, evidence), agent)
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
        val original = store.record(project, input, actor)
        val id = original.evidence.assertion.id
        val retract = AssertionRepository.ChangeRequest.Retract(id)
        assertFailsWith<IllegalArgumentException> { store.change(otherProject, retract, actor) }
        assertFailsWith<IllegalArgumentException> {
            store.change(project, AssertionRepository.ChangeRequest.Revise(id,
                input.copy(anchor = AssertionRepository.AnchorInput.Quote("Not an excerpt"))), actor)
        }
        assertFailsWith<IllegalArgumentException> {
            store.change(project, retract.copy(evidence = AssertionRepository.ExcerptInput(input.source,
                AssertionRepository.AnchorInput.Range(1, 2))), actor)
        }
        val correction = "Atlas runs on PostgreSQL for now."
        val replacement = AssertionRepository.Recording(
            AssertionRepository.SourceInput.New(correction, null, null),
            AssertionRepository.AnchorInput.Quote(correction),
            AssertionRepository.FrameInput.Existing(original.evidence.frame.id),
        )
        val failing = PostgresSemanticMemoryStore(source.beforeCommit { error("Synthetic late change failure") }, Clock.System)
        val failure = assertFailsWith<IllegalStateException> {
            failing.change(project, AssertionRepository.ChangeRequest.Revise(id, replacement), actor)
        }
        assertEquals("Synthetic late change failure", failure.message)
        assertEquals(other.snapshot.revision, store.findRevision(otherProject, MemorySnapshot.Selection())?.number)
        assertEquals(original.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
        assertEquals(listOf(original.evidence), store.list(original.snapshot, atlas, 10))
        val published = store.change(project, retract, actor)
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
        val renamed = store.rename(project, atlas, "Orion", actor)
        store.create(otherProject, atlas, "Other Atlas", emptySet(), actor)
        val other = store.rename(otherProject, atlas, "Other Orion", actor)
        assertFailsWith<IllegalArgumentException> { store.undo(original.snapshot, actor) }
        assertEquals(renamed.entity, store.find(renamed.snapshot, atlas))

        val writer = PostgresSemanticMemoryStore(source, fixedClock(undoneAt))
        val undone = writer.undo(renamed.snapshot, agent)
        assertEquals(renamed.snapshot.revision, undone.undoneRevision)
        assertEquals(original.snapshot, undone.snapshot)
        assertEquals(original.entity, store.find(undone.snapshot, atlas))
        assertEquals(other.entity, store.find(other.snapshot, atlas))
        assertEquals(original.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
        assertEquals(original.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection(knownAt = firstAt))?.number)
        assertEquals(original.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection(knownAt = undoneAt))?.number)
        assertFailsWith<IllegalArgumentException> { store.find(renamed.snapshot, atlas) }
        assertFailsWith<IllegalArgumentException> { store.findRevision(project, MemorySnapshot.Selection(revision = renamed.snapshot.revision)) }
        assertFailsWith<IllegalArgumentException> { store.findRevision(project, MemorySnapshot.Selection(knownAt = undoneAt - 1.nanoseconds)) }
        assertFailsWith<IllegalArgumentException> { store.undo(renamed.snapshot, actor) }

        val later = store.rename(project, atlas, "Vega", actor)
        assertEquals(renamed.snapshot.revision + 1, later.snapshot.revision)
        assertEquals(listOf(later.entity), store.search(later.snapshot, "Vega", 10).map { it.entity })
        assertEquals(undoneAt, store.findRevision(project, MemorySnapshot.Selection(revision = later.snapshot.revision))?.recordedAt)
        assertFailsWith<IllegalArgumentException> { store.find(renamed.snapshot, atlas) }
    }

    @Test
    fun `Undo removes all records created in the revision and a failed Undo changes nothing`() = withDatabase { source ->
        val store = PostgresSemanticMemoryStore(source)
        val postgres = Entity.Id("entity:postgres")
        val first = store.create(project, atlas, "Atlas", emptySet(), actor)
        val head = store.create(project, postgres, "PostgreSQL", emptySet(), actor)
        val mistake = store.record(project, recording(postgres), actor)
        val failing = PostgresSemanticMemoryStore(source.beforeCommit { error("Synthetic Undo commit failure") }, Clock.System)
        val failure = assertFailsWith<IllegalStateException> { failing.undo(mistake.snapshot, actor) }
        assertEquals("Synthetic Undo commit failure", failure.message)
        assertEquals(listOf(mistake.evidence), store.list(mistake.snapshot, atlas, 10))
        assertEquals(mistake.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)

        assertEquals(head.snapshot, store.undo(mistake.snapshot, actor).snapshot)
        assertTrue(store.list(head.snapshot, atlas, 10).isEmpty())
        source.connection.use { connection ->
            for (table in listOf("sources", "frame_definitions", "frame_definition_roles", "frames", "frame_role_values", "assertions")) {
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM semantic_memory_$table").use { rows ->
                        assertTrue(rows.next())
                        assertEquals(0, rows.getInt(1), table)
                    }
                }
            }
        }
        assertEquals(first.snapshot, store.undo(head.snapshot, actor).snapshot)
        assertEquals(first.entity, store.find(first.snapshot, atlas))
        assertNull(store.find(first.snapshot, postgres))
        assertEquals(MemorySnapshot(project, 0), store.undo(first.snapshot, actor).snapshot)
        assertNull(store.findRevision(project, MemorySnapshot.Selection()))
        assertEquals(mistake.snapshot.revision + 1, store.create(project, atlas, "Atlas", emptySet(), actor).snapshot.revision)
    }

    @Test
    fun `existing Frames remain readable and can be found as duplicates after migration`() = withDatabase(includeRoleLiterals = false) { source ->
        val store = PostgresSemanticMemoryStore(source)
        store.create(project, atlas, "Atlas", emptySet(), actor)
        source.connection.use { connection -> connection.createStatement().use { statement ->
            statement.execute("""
                INSERT INTO semantic_memory_frame_definitions (namespace, definition_id, name, description, created_in_revision)
                VALUES ('project:atlas', 'definition:existing', 'uses', 'A system uses a technology.', 1);
                INSERT INTO semantic_memory_frame_definition_roles (namespace, definition_id, role_id, description)
                VALUES ('project:atlas', 'definition:existing', 'user', 'The system.');
                INSERT INTO semantic_memory_frames (namespace, frame_id, definition_id, created_in_revision)
                VALUES ('project:atlas', 'frame:existing', 'definition:existing', 1);
                INSERT INTO semantic_memory_frame_role_values (namespace, frame_id, definition_id, role_id, ordinal, entity_id)
                VALUES ('project:atlas', 'frame:existing', 'definition:existing', 'user', 0, 'entity:atlas');
            """.trimIndent())
        } }
        applyMemoryMigrations(source, ROLE_LITERALS_MIGRATION, FRAME_FINGERPRINTS_MIGRATION)
        val originalFrameId = Frame.Id("frame:existing")
        val input = recording(atlas)
        val duplicate = assertFailsWith<DuplicateMemoryRecordException> {
            store.record(project, input.copy(frame = AssertionRepository.FrameInput.New(
                AssertionRepository.DefinitionInput.Existing(FrameDefinition.Id("definition:existing")),
                mapOf(usersRole to listOf(EntityReference(atlas))),
            )), actor)
        }
        assertEquals(DuplicateMemoryRecordException.RecordType.FRAME, duplicate.recordType)
        assertEquals(originalFrameId.value, duplicate.existingId)
        assertEquals(MemorySnapshot(project, 1), duplicate.snapshot)

        val recorded = store.record(project, input.copy(frame = AssertionRepository.FrameInput.Existing(originalFrameId)), actor)
        assertEquals(originalFrameId, recorded.evidence.frame.id)
        assertEquals(1L, recorded.evidence.frame.createdInRevision)
        assertEquals(listOf<Frame.RoleValue>(EntityReference(atlas)), recorded.evidence.frame.roleValues[usersRole])
        assertEquals(2L, recorded.snapshot.revision)
        assertEquals(recorded.evidence, store.list(recorded.snapshot, atlas, 10).single())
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
        val first = store.record(project, input.copy(frame = firstDraft), actor)
        val reversed = listOf(typedValues[1], typedValues[0], typedValues[2])
        val secondDraft = AssertionRepository.FrameInput.New(
            AssertionRepository.DefinitionInput.Existing(first.evidence.definition.id),
            mapOf(usersRole to listOf(EntityReference(atlas)), toolRole to reversed),
        )
        val next = input.copy(source = AssertionRepository.SourceInput.Existing(first.evidence.source.id), frame = secondDraft)
        val second = store.record(project, next, actor)
        assertNotEquals(first.evidence.frame.id, second.evidence.frame.id)

        // Give the older, different Frame the same fingerprint to exercise the exact comparison.
        source.connection.use { connection ->
            connection.prepareStatement("""
                UPDATE semantic_memory_frames earlier SET content_fingerprint = later.content_fingerprint
                FROM semantic_memory_frames later
                WHERE earlier.namespace = ? AND later.namespace = earlier.namespace
                    AND earlier.frame_id = ? AND later.frame_id = ? AND earlier.content_fingerprint <> later.content_fingerprint
            """.trimIndent()).use { statement ->
                statement.setString(1, project.value)
                statement.setString(2, first.evidence.frame.id.value)
                statement.setString(3, second.evidence.frame.id.value)
                assertEquals(1, statement.executeUpdate())
            }
        }
        val mapInDifferentOrder = mapOf(toolRole to reversed, usersRole to listOf(EntityReference(atlas)))
        val duplicate = assertFailsWith<DuplicateMemoryRecordException> {
            store.record(project, next.copy(frame = secondDraft.copy(roleValues = mapInDifferentOrder)), actor)
        }
        assertEquals(DuplicateMemoryRecordException.RecordType.FRAME, duplicate.recordType)
        assertEquals(second.evidence.frame.id.value, duplicate.existingId)
        assertEquals(second.snapshot, duplicate.snapshot)
        assertEquals(second.snapshot.revision, store.findRevision(project, MemorySnapshot.Selection())?.number)
    }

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

    private fun withDatabase(includeRoleLiterals: Boolean = true, block: suspend (PGSimpleDataSource) -> Unit) = runBlocking<Unit> {
        val schema = "semantic_memory_${UUID.randomUUID().toString().replace("-", "")}"
        val admin = dataSource()
        admin.connection.use { connection -> connection.createStatement().use { it.execute("CREATE SCHEMA $schema") } }
        try {
            val source = dataSource(schema)
            applyMemoryMigrations(source,
                "V115__semantic_memory_entities.sql", "V116__semantic_memory_assertions.sql",
                "V117__semantic_memory_assertion_changes.sql", "V118__semantic_memory_revision_undos.sql",
            )
            if (includeRoleLiterals) applyMemoryMigrations(source, ROLE_LITERALS_MIGRATION, FRAME_FINGERPRINTS_MIGRATION)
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

    private fun DataSource.beforeCommit(assertions: () -> Unit): DataSource = object : DataSource by this {
        override fun getConnection(): Connection {
            val delegate = this@beforeCommit.connection
            return object : Connection by delegate {
                override fun commit() {
                    assertions()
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

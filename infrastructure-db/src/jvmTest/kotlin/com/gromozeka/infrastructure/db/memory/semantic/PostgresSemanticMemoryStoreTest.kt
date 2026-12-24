package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.*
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
import org.postgresql.ds.PGSimpleDataSource

class PostgresSemanticMemoryStoreTest {
    private val project = MemoryNamespace("project:atlas")
    private val otherProject = MemoryNamespace("project:other")
    private val actor = MemoryRevision.Actor(User.Id("operator"))
    private val agent = actor.copy(agentDefinitionId = AgentDefinition.Id("memory-editor"))
    private val atlas = Entity.Id("entity:atlas")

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

    private fun database(block: suspend (PostgresSemanticMemoryStore) -> Unit) = withDatabase { source ->
        block(PostgresSemanticMemoryStore(source))
    }

    private fun withDatabase(block: suspend (PGSimpleDataSource) -> Unit) = runBlocking<Unit> {
        if (System.getenv("GROMOZEKA_POSTGRES_RUNTIME_TEST") != "true") return@runBlocking
        val schema = "semantic_memory_${UUID.randomUUID().toString().replace("-", "")}"
        val admin = dataSource()
        admin.connection.use { connection -> connection.createStatement().use { it.execute("CREATE SCHEMA $schema") } }
        try {
            val source = dataSource(schema)
            val migration = checkNotNull(javaClass.getResource("/db/migration/postgres/V114__semantic_memory_entities.sql"))
            source.connection.use { connection -> connection.createStatement().use { it.execute(migration.readText()) } }
            block(source)
        } finally {
            admin.connection.use { connection -> connection.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") } }
        }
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

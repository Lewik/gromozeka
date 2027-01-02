package com.gromozeka.application.service.memory

import com.gromozeka.application.service.ConversationArtifactApplicationService.Companion.MAX_TOOL_PREVIEW_CHARACTERS
import com.gromozeka.application.service.isAvailableForConversation
import com.gromozeka.application.service.memory.semantic.EntityApplicationService
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.*
import com.gromozeka.domain.model.safeToolOutputText
import com.gromozeka.domain.service.ProjectAccessDeniedException
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.tool.*
import kotlin.test.*
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.mockito.Mockito

class MemoryEntityToolCallbacksTest {
    private val user = User.Id("operator")
    private val agent = AgentDefinition.Id("agent")
    private val project = Project.Id("atlas")
    private val namespace = MemoryNamespace.forProject(project)
    private val id = Entity.Id("entity:atlas")
    private val recordedAt = Instant.parse("2026-12-24T10:11:12Z")
    private val version = MemoryRevision(namespace, 2, recordedAt, user, agent)
    private val requestedRevisions = mutableListOf<MemorySnapshot.Selection>()
    private val projects = Mockito.mock(ProjectAccessService::class.java)
    private val repository = RecordingRepository()
    private val service = EntityApplicationService(entities = repository, projects = projects,
        frames = FrameSearchRepository.Embedder { error("Unexpected Frame embedding") })

    private fun findRevision(bank: MemoryNamespace, selection: MemorySnapshot.Selection): MemoryRevision? {
        assertEquals(namespace, bank)
        requestedRevisions += selection
        return version.takeIf { (selection.revision == null || selection.revision == it.number) &&
            (selection.knownAt == null || it.recordedAt <= checkNotNull(selection.knownAt)) }
    }
    private val context = ToolExecutionContext(mapOf(
        TOOL_CONTEXT_USER_ID to user.value,
        TOOL_CONTEXT_PROJECT_ID to project.value,
        TOOL_CONTEXT_AGENT_DEFINITION_ID to agent.value,
    ))

    @Test
    fun `manual tools are available without enabling the legacy AI pipeline`() {
        val tools = listOf(MemoryEntityCreateToolCallback(service), MemoryEntityRenameToolCallback(service),
            MemoryEntityGetToolCallback(service), MemoryEntitySearchToolCallback(service))
        assertTrue(tools.all { it.isAvailableForConversation(memoryEnabled = false) })
        assertEquals(emptyList(), tools.forMemoryPipeline())
    }

    @Test
    fun `writes use trusted project and record the actual operator and agent`() = runBlocking<Unit> {
        val create = MemoryEntityCreateToolCallback(service).callResult("""{"canonical_name":"Atlas","aliases":["Lab"]}""", context).json()
        val rename = MemoryEntityRenameToolCallback(service).callResult("""{"entity_id":"${id.value}","canonical_name":"Atlas Lab"}""", context).json()
        assertEquals("created", create.getValue("status").jsonPrimitive.content)
        assertEquals(JsonPrimitive(3), rename["revision"])
        assertEquals(listOf(namespace to MemoryRevision.Actor(user, agent), namespace to MemoryRevision.Actor(user, agent)), repository.writes)
        Mockito.verify(projects, Mockito.times(2)).requirePermission(user, project, ProjectPermission.WRITE)
    }

    @Test
    fun `denied writes and conflicting read selectors never reach storage`() = runBlocking<Unit> {
        Mockito.`when`(projects.requirePermission(user, project, ProjectPermission.WRITE)).thenThrow(ProjectAccessDeniedException())
        assertFailsWith<ProjectAccessDeniedException> {
            MemoryEntityCreateToolCallback(service).callResult("""{"canonical_name":"Atlas"}""", context)
        }
        assertFailsWith<IllegalArgumentException> {
            MemoryEntitySearchToolCallback(service).callResult("""{"query":"Atlas","revision":2,"known_at":"$recordedAt"}""", context)
        }
        assertTrue(repository.writes.isEmpty() && repository.reads.isEmpty() && requestedRevisions.isEmpty())
    }

    @Test
    fun `historical get and exact search return the selected bank revision`() = runBlocking<Unit> {
        val get = MemoryEntityGetToolCallback(service).callResult("""{"entity_id":"${id.value}","known_at":"$recordedAt"}""", context).json()
        val search = MemoryEntitySearchToolCallback(service).callResult("""{"query":"  Atlas   Lab ","revision":2}""", context).json()
        assertEquals(listOf(MemorySnapshot.Selection(knownAt = recordedAt), MemorySnapshot.Selection(revision = 2)), requestedRevisions)
        assertEquals(listOf(MemorySnapshot(namespace, 2) to id.value, MemorySnapshot(namespace, 2) to "atlas lab"), repository.reads)
        assertEquals(JsonPrimitive(2), get["revision"])
        assertEquals(JsonPrimitive(2), search["revision"])
        assertFalse("to_revision" in get.getValue("entity").jsonObject)
        assertEquals(JsonArray(listOf(JsonPrimitive("Atlas Lab"))), get.getValue("entity").jsonObject["aliases"])
        val match = search.getValue("matches").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("exact_alias"), match["match"])
        assertEquals(buildJsonObject { put("id", id.value); put("canonical_name", "Atlas") }, match["entity"])
        assertEquals(JsonPrimitive(false), search["has_more"])
        Mockito.verify(projects, Mockito.times(2)).requirePermission(user, project, ProjectPermission.READ)
    }

    @Test
    fun `revision zero is a stable empty snapshot and unknown explicit revisions fail`() = runBlocking<Unit> {
        val tool = MemoryEntityGetToolCallback(service)
        val result = tool.callResult("""{"entity_id":"${id.value}","revision":0}""", context).json()
        assertEquals(JsonPrimitive(0), result["revision"])
        assertEquals("not_found", result.getValue("status").jsonPrimitive.content)
        assertTrue(requestedRevisions.isEmpty())
        assertFailsWith<IllegalArgumentException> {
            tool.callResult("""{"entity_id":"${id.value}","revision":9}""", context)
        }
        assertEquals(1, repository.reads.size)
    }

    @Test
    fun `invalid names and search limits cannot change the bank`() = runBlocking<Unit> {
        assertFailsWith<IllegalArgumentException> {
            MemoryEntityCreateToolCallback(service).callResult("""{"canonical_name":"Atlas","aliases":["Lab","Lab"]}""", context)
        }
        assertFailsWith<IllegalArgumentException> {
            MemoryEntitySearchToolCallback(service).callResult("""{"query":"Atlas","limit":0}""", context)
        }
        assertTrue(repository.writes.isEmpty() && repository.reads.isEmpty())
    }

    @Test
    fun `invalid Unicode input is rejected before calling the memory repositories`() = runBlocking<Unit> {
        for (input in listOf(
            """{"canonical_name":"Atlas\uD800"}""",
            """{"canonical_name":"Atlas","aliases":["Lab\uDC00"]}""",
        )) {
            assertFailsWith<IllegalArgumentException> { MemoryEntityCreateToolCallback(service).callResult(input, context) }
        }
        assertFailsWith<IllegalArgumentException> {
            MemoryEntityRenameToolCallback(service).callResult(
                """{"entity_id":"${id.value}","canonical_name":"Atlas\uDC00"}""", context,
            )
        }
        for (input in listOf("""{"query":"Atlas\uD800"}""", """{"query":"\u0085\u202F"}""")) {
            assertFailsWith<IllegalArgumentException> { MemoryEntitySearchToolCallback(service).callResult(input, context) }
        }
        assertTrue(repository.writes.isEmpty() && repository.reads.isEmpty() && requestedRevisions.isEmpty())
    }

    @Test
    fun `Entity creation accepts ten aliases and rejects eleven before storage`() = runBlocking<Unit> {
        val tool = MemoryEntityCreateToolCallback(service)
        fun request(aliasCount: Int) = buildJsonObject {
            put("canonical_name", "Atlas")
            put("aliases", JsonArray((1..aliasCount).map { JsonPrimitive("Atlas $it") }))
        }.toString()
        val created = tool.callResult(request(10), context).json()
        assertEquals(10, created.getValue("entity").jsonObject.getValue("aliases").jsonArray.size)
        val error = assertFailsWith<IllegalArgumentException> { tool.callResult(request(11), context) }
        assertContains(error.message.orEmpty(), "10 aliases")
        assertEquals(1, repository.writes.size)
        val aliasesSchema = Json.parseToJsonElement(tool.definition.inputSchema).jsonObject.getValue("properties").jsonObject
            .getValue("aliases").jsonObject
        assertEquals(JsonPrimitive(10), aliasesSchema["maxItems"])
    }

    @Test
    fun `compact exact matches fit Runtime after escaping and keep the first candidates`() = runBlocking<Unit> {
        val hits = (1..100).map { index ->
            val label = "Atlas $index"
            val entityId = Entity.Id("entity:atlas-$index")
            val name = label + "\u0080".repeat(Entity.MAX_ENTITY_NAME_LENGTH - label.length)
            EntitySearchHit(entityId, name, EntitySearchHit.Match.EXACT_ALIAS)
        }
        repository.searchHits = hits
        val result = MemoryEntitySearchToolCallback(service).callResult("""{"query":"Atlas","limit":100}""", context)
        val output = result.json()
        val preview = result.renderText().safeToolOutputText()
        assertTrue(preview.length <= MAX_TOOL_PREVIEW_CHARACTERS, "Too large for a complete Runtime preview")
        assertEquals(output, Json.parseToJsonElement(preview))
        assertEquals(JsonPrimitive(true), output["has_more"])
        val matches = output.getValue("matches").jsonArray
        assertTrue(matches.size in 1 until hits.size)
        assertEquals(JsonPrimitive(matches.size), output["count"])
        val entities = matches.map { it.jsonObject.getValue("entity").jsonObject }
        assertEquals(hits.take(matches.size).map { JsonPrimitive(it.entityId.value) }, entities.map { it["id"] })
        assertTrue(entities.all { it.keys == setOf("id", "canonical_name") })
    }

    private fun AiToolCallResult.json(): JsonObject = checkNotNull(structuredContent)

    private inner class RecordingRepository : EntityRepository {
        val writes = mutableListOf<Pair<MemoryNamespace, MemoryRevision.Actor>>()
        val reads = mutableListOf<Pair<MemorySnapshot, String>>()
        var searchHits = listOf(EntitySearchHit(id, "Atlas", EntitySearchHit.Match.EXACT_ALIAS))

        override suspend fun create(namespace: MemoryNamespace, id: Entity.Id, canonicalName: String, aliases: Set<String>,
            actor: MemoryRevision.Actor): EntityRepository.WriteResult {
            writes += namespace to actor
            return EntityRepository.WriteResult(MemorySnapshot(namespace, 1),
                Entity.State(Entity(namespace, id, 1), canonicalName, aliases, 1, recordedAt), changed = true)
        }

        override suspend fun rename(namespace: MemoryNamespace, id: Entity.Id, canonicalName: String,
            actor: MemoryRevision.Actor, frameEmbedder: FrameSearchRepository.Embedder): EntityRepository.WriteResult {
            writes += namespace to actor
            return EntityRepository.WriteResult(MemorySnapshot(namespace, 3),
                Entity.State(Entity(namespace, id, 1), canonicalName, emptySet(), 3, recordedAt), changed = true)
        }

        override suspend fun find(namespace: MemoryNamespace, selection: MemorySnapshot.Selection, id: Entity.Id): EntityRepository.FindResult {
            val snapshot = selection.resolve(namespace) { findRevision(namespace, selection) }
            reads += snapshot to id.value
            return EntityRepository.FindResult(snapshot, state.takeIf { snapshot.revision > 0 })
        }

        override suspend fun search(namespace: MemoryNamespace, selection: MemorySnapshot.Selection, nameKey: String,
            limit: Int): EntityRepository.SearchResult {
            val snapshot = selection.resolve(namespace) { findRevision(namespace, selection) }
            reads += snapshot to nameKey
            return EntityRepository.SearchResult(snapshot, if (snapshot.revision == 0L) emptyList() else searchHits.take(limit))
        }

        private val state get() = Entity.State(Entity(namespace, id, 1), "Atlas", setOf("Atlas Lab"), 1, recordedAt)
    }
}

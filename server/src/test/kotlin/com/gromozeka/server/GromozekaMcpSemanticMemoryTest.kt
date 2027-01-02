package com.gromozeka.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.gromozeka.application.service.ParallelToolExecutor
import com.gromozeka.application.service.memory.*
import com.gromozeka.application.service.memory.semantic.AssertionApplicationService
import com.gromozeka.application.service.memory.semantic.EntityApplicationService
import com.gromozeka.application.service.memory.semantic.FrameReadApplicationService
import com.gromozeka.application.service.memory.semantic.FrameSearchApplicationService
import com.gromozeka.application.service.memory.semantic.MemoryRevisionUndoService
import com.gromozeka.domain.model.AuthenticatedUser
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.UserSession
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.*
import com.gromozeka.domain.service.AiToolProvider
import com.gromozeka.domain.service.AuthenticationService
import com.gromozeka.domain.service.ProjectAccessDeniedException
import com.gromozeka.domain.tool.AiToolCallback
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.mockito.Mockito
import org.slf4j.LoggerFactory
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

class GromozekaMcpSemanticMemoryTest {
    private val embedder = AssertionSearchRepository.QuoteEmbedder { error("Unexpected model call") }
    private val frameEmbedder = FrameSearchRepository.Embedder { error("Unexpected Frame embedding") }

    @Test
    fun `only manual semantic memory tools are listed and require a project`() = runBlocking<Unit> {
        val (fixture, _) = fixture()
        val tools = fixture.service.list(fixture.caller)
        assertEquals(semanticMemoryToolNames - setOf(MEMORY_ASSERTION_SEARCH_TOOL_NAME, MEMORY_ASSERTION_REINDEX_TOOL_NAME), tools.map { it.name }.toSet())
        for (tool in tools) {
            val properties = Json.parseToJsonElement(tool.inputSchema).jsonObject.getValue("properties").jsonObject
            val envelope = properties.getValue("_grz").jsonObject
            assertEquals(setOf("project_id"), envelope.getValue("properties").jsonObject.keys)
            assertEquals(listOf("project_id"), envelope.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        }
        assertTrue(fixture.call("memory_remember").isError)
    }

    @Test
    fun `external writes use the selected project and authenticated caller with no invented agent`() = runBlocking<Unit> {
        val (fixture, repository) = fixture()
        val namespace = MemoryNamespace.forProject(fixture.project.id)
        val actor = MemoryRevision.Actor(fixture.user.id)
        val id = Entity.Id("entity:atlas")
        val state = Entity.State(Entity(namespace, id, 1), "Orion", emptySet(), 2, fixture.now)
        Mockito.`when`(repository.rename(namespace, id, "Orion", actor, frameEmbedder))
            .thenReturn(EntityRepository.WriteResult(MemorySnapshot(namespace, 2), state, changed = true))

        val token = "memory-test-session"
        val authentication = UnifiedMcpTestFixture.mock<AuthenticationService>()
        Mockito.`when`(authentication.authenticate(token)).thenReturn(AuthenticatedUser(fixture.user, UserSession.Id(token)))
        SpringHttpTestFixture(GromozekaStatelessMcpHttp(fixture.factory), authentication = authentication).use { http ->
            val response = http.perform(post("/mcp").secureTestRequest(token)
                .contentType("application/json").header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", "2025-06-18").content(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 1)
                    put("method", "tools/call")
                    putJsonObject("params") {
                        put("name", MEMORY_ENTITY_RENAME_TOOL_NAME)
                        putJsonObject("arguments") {
                            put("entity_id", id.value)
                            put("canonical_name", "Orion")
                            putJsonObject("_grz") { put("project_id", fixture.project.id.value) }
                        }
                    }
                }.toString()))
            assertEquals(200, response.status, response.contentAsString)
            val result = Json.parseToJsonElement(response.contentAsString).jsonObject.getValue("result").jsonObject
            assertFalse(result.getValue("isError").jsonPrimitive.boolean, response.contentAsString)
            assertEquals(JsonPrimitive(2), result.getValue("structuredContent").jsonObject["revision"])
        }
        Mockito.verify(fixture.projects).requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.WRITE)
        Mockito.verify(repository).rename(namespace, id, "Orion", actor, frameEmbedder)
    }

    @Test
    fun `external context cannot be guessed or overridden and project READ does not authorize a write`() = runBlocking<Unit> {
        val (fixture, repository) = fixture()
        assertTrue(fixture.call(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"Atlas"}""").isError)
        assertTrue(fixture.call(MEMORY_ENTITY_CREATE_TOOL_NAME,
            """{"canonical_name":"Atlas","_grz":{"project_id":"${fixture.project.id.value}","agent_id":"not-the-caller"}}""").isError)
        assertTrue(fixture.call(MEMORY_ENTITY_CREATE_TOOL_NAME,
            """{"canonical_name":"Atlas","namespace":"project:other","_grz":{"project_id":"${fixture.project.id.value}"}}""").isError)
        Mockito.`when`(fixture.projects.requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.WRITE))
            .thenThrow(ProjectAccessDeniedException())
        assertTrue(fixture.call(MEMORY_ENTITY_CREATE_TOOL_NAME,
            """{"canonical_name":"Atlas","_grz":{"project_id":"${fixture.project.id.value}"}}""").isError)
        Mockito.verifyNoInteractions(repository)
    }

    @Test
    fun `assertion tools require project READ for list and WRITE for record and change`() = runBlocking<Unit> {
        val assertions = UnifiedMcpTestFixture.mock<AssertionRepository>()
        val (fixture, _) = fixture(assertions)
        Mockito.`when`(fixture.projects.requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.WRITE))
            .thenThrow(ProjectAccessDeniedException())
        assertTrue(fixture.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, """{
            "source": {"content":"Atlas uses PostgreSQL."},
            "anchor": {"quote":"Atlas uses PostgreSQL."},
            "frame": {"id":"frame:existing"},
            "_grz": {"project_id":"${fixture.project.id.value}"}
        }""").isError)
        assertTrue(fixture.call(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{
            "assertion_id":"assertion:target","action":"retract",
            "_grz":{"project_id":"${fixture.project.id.value}"}
        }""").isError)
        Mockito.verify(fixture.projects, Mockito.times(2)).requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.WRITE)
        Mockito.verifyNoInteractions(assertions)

        Mockito.clearInvocations(fixture.projects)
        Mockito.`when`(fixture.projects.requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.READ))
            .thenReturn(null).thenThrow(ProjectAccessDeniedException())
        assertTrue(fixture.call(MEMORY_ASSERTION_LIST_TOOL_NAME,
            """{"entity_id":"entity:atlas","_grz":{"project_id":"${fixture.project.id.value}"}}""").isError)
        Mockito.verify(fixture.projects, Mockito.times(2)).requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.READ)
        Mockito.verifyNoInteractions(assertions)
    }

    @Test
    fun `Entity input errors name the problem without exposing input in results or logs`() = runBlocking<Unit> {
        val (fixture, repository) = fixture()
        val name = "synthetic-private-entity-name"
        val alias = "synthetic-private-alias"
        val query = "synthetic-private-query"
        val key = "synthetic-private-unknown-key"
        val time = "synthetic-private-invalid-time"
        val cases = listOf(
            InvalidInput(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"$name","aliases":["$alias",false]}""",
                "Invalid aliases: expected an array of strings"),
            InvalidInput(MEMORY_ENTITY_RENAME_TOOL_NAME, """{"entity_id":"entity:atlas","canonical_name":{"value":"$name"}}""",
                "Invalid canonical_name: expected a string"),
            InvalidInput(MEMORY_ENTITY_GET_TOOL_NAME, """{"entity_id":"entity:atlas","known_at":"$time"}""",
                "Invalid known_at: expected an ISO 8601 timestamp with a UTC offset"),
            InvalidInput(MEMORY_ENTITY_SEARCH_TOOL_NAME, """{"query":["$query"]}""",
                "Invalid query: expected a string"),
            InvalidInput(MEMORY_ENTITY_SEARCH_TOOL_NAME, """{"query":"$query","limit":"$query"}""",
                "Invalid limit: expected an integer"),
            InvalidInput(MEMORY_ENTITY_GET_TOOL_NAME, """{"entity_id":"entity:atlas","revision":"$time"}""",
                "Invalid revision: expected an integer"),
            InvalidInput(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"$name","$key":"$alias"}""",
                "Invalid Entity input: unexpected field"),
            InvalidInput(MEMORY_ENTITY_RENAME_TOOL_NAME, """{"entity_id":"entity:atlas"}""",
                "Invalid canonical_name: required field is missing"),
        )
        assertSafeInputErrors(fixture, cases, name, alias, query, key, time)
        Mockito.verifyNoInteractions(repository)
    }

    @Test
    fun `Assertion input errors do not put original Source text or invalid values in results or logs`() = runBlocking<Unit> {
        val assertions = UnifiedMcpTestFixture.mock<AssertionRepository>()
        val (fixture, _) = fixture(assertions)
        val sourceText = "synthetic-source-text-not-for-logs"
        val invalidTime = "synthetic-invalid-timestamp-not-for-logs"
        val inputs = listOf(
            """{"content":"$sourceText","unknown":true}""" to "Invalid source:",
            """{"content":"$sourceText","observed_at":"$invalidTime"}""" to "Invalid source.observed_at:",
            """{"id":"source:id","content":"$sourceText"}""" to "Invalid source:",
        )
        val cases = inputs.map { (source, expectedError) -> InvalidInput(MEMORY_ASSERTION_RECORD_TOOL_NAME, """{
            "source":$source, "anchor":{"quote":"Atlas"}, "frame":{"id":"frame:id"}
        }""", expectedError) }
        assertSafeInputErrors(fixture, cases, sourceText, invalidTime)
        Mockito.verifyNoInteractions(assertions)
    }

    @Test
    fun `change input rejects mixed actions and keeps evidence out of errors`() = runBlocking<Unit> {
        val assertions = UnifiedMcpTestFixture.mock<AssertionRepository>()
        val (fixture, _) = fixture(assertions)
        val hidden = "synthetic-withdrawal-note-not-for-logs"
        val evidence = """{"source":{"content":"$hidden"},"anchor":{"quote":"$hidden"}}"""
        val replacement = """{"source":{"content":"$hidden"},"anchor":{"quote":"$hidden"},"frame":{"id":"frame:test"}}"""
        val cases = listOf(
            InvalidInput(MEMORY_ASSERTION_CHANGE_TOOL_NAME,
                """{"assertion_id":"assertion:target","action":"revise"}""", "Invalid replacement:"),
            InvalidInput(MEMORY_ASSERTION_CHANGE_TOOL_NAME,
                """{"assertion_id":"assertion:target","action":"revise","replacement":$replacement,"evidence":$evidence}""", "Invalid evidence:"),
            InvalidInput(MEMORY_ASSERTION_CHANGE_TOOL_NAME,
                """{"assertion_id":"assertion:target","action":"retract","replacement":$replacement}""", "Invalid replacement:"),
            InvalidInput(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{
                "assertion_id":"assertion:target","action":"retract",
                "evidence":{"source":{"content":"$hidden","bad_field":true},"anchor":{"quote":"$hidden"}}
            }""", "Invalid evidence.source:"),
        )
        assertSafeInputErrors(fixture, cases, hidden)
        Mockito.verifyNoInteractions(assertions)
    }

    private data class InvalidInput(val tool: String, val arguments: String, val expectedError: String)

    private suspend fun assertSafeInputErrors(fixture: UnifiedMcpTestFixture, cases: List<InvalidInput>, vararg hidden: String) {
        val logger = LoggerFactory.getLogger(ParallelToolExecutor::class.java) as Logger
        val events = ListAppender<ILoggingEvent>().also {
            it.context = logger.loggerContext
            it.start()
            logger.addAppender(it)
        }
        try {
            val binding = buildJsonObject { put("project_id", fixture.project.id.value) }
            for (case in cases) {
                val arguments = Json.parseToJsonElement(case.arguments).jsonObject
                val result = fixture.service.call(fixture.caller, case.tool, JsonObject(arguments + ("_grz" to binding)))
                assertTrue(result.isError, case.tool)
                val error = result.renderText()
                assertFalse(hidden.any(error::contains), "${case.tool} exposed input in its error")
                assertContains(error, case.expectedError)
            }
            assertEquals(cases.size, events.list.count { it.formattedMessage.startsWith("Tool execution failed:") })
            for (event in events.list) {
                val logged = event.formattedMessage + (event.throwableProxy?.let(ThrowableProxyUtil::asString) ?: "")
                assertFalse(hidden.any(logged::contains), "The tool executor logged rejected input")
            }
        } finally {
            logger.detachAppender(events)
            events.stop()
        }
    }

    @Test
    fun `Undo is directly callable with WRITE and is described as destructive and irreversible`() = runBlocking<Unit> {
        val undo = UnifiedMcpTestFixture.mock<MemoryRevisionUndoRepository>()
        val (fixture, _) = fixture(undo = undo)
        val tool = fixture.service.list(fixture.caller).single { it.name == MEMORY_REVISION_UNDO_TOOL_NAME }
        assertEquals(true, tool.annotations?.destructiveHint)
        assertContains(tool.description, "There is no redo")
        assertContains(tool.description, "the user directly asks")
        assertContains(tool.description, "Never call it on your own initiative")

        val input = """{"expected_revision":7,"_grz":{"project_id":"${fixture.project.id.value}"}}"""
        assertTrue(fixture.call(MEMORY_REVISION_UNDO_TOOL_NAME, input.replace("\"expected_revision\":7", "\"expected_revision\":\"7\"")).isError)
        Mockito.`when`(fixture.projects.requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.WRITE))
            .thenThrow(ProjectAccessDeniedException())
        assertTrue(fixture.call(MEMORY_REVISION_UNDO_TOOL_NAME, input).isError)
        Mockito.verifyNoInteractions(undo)

        Mockito.doReturn(null).`when`(fixture.projects).requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.WRITE)
        val namespace = MemoryNamespace.forProject(fixture.project.id)
        val expected = MemorySnapshot(namespace, 7)
        val actor = MemoryRevision.Actor(fixture.user.id)
        Mockito.`when`(undo.undo(expected, actor, embedder, frameEmbedder)).thenReturn(MemoryRevision.UndoResult(7, MemorySnapshot(namespace, 6)))
        val result = fixture.call(MEMORY_REVISION_UNDO_TOOL_NAME, input)
        assertFalse(result.isError, result.renderText())
        assertEquals(JsonPrimitive(6), result.structuredContent?.get("revision"))
        Mockito.verify(undo).undo(expected, actor, embedder, frameEmbedder)
    }

    @Test
    fun `Frame read tools check project READ before accessing the bank`() = runBlocking<Unit> {
        val frames = UnifiedMcpTestFixture.mock<FrameReadRepository>()
        val (fixture, _) = fixture(frames = frames)
        Mockito.`when`(fixture.projects.requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.READ))
            .thenThrow(ProjectAccessDeniedException())
        val context = """"_grz":{"project_id":"${fixture.project.id.value}"}"""
        assertTrue(fixture.call(MEMORY_FRAME_SEARCH_TOOL_NAME,
            """{$context,"exact":{"filters":[{"value":{"integer":8765}}]}}""").isError)
        assertTrue(fixture.call(MEMORY_FRAME_GET_TOOL_NAME,
            """{$context,"frame_ids":["frame:test"]}""").isError)
        assertTrue(fixture.call(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME,
            """{$context,"name":"service_port"}""").isError)
        Mockito.verifyNoInteractions(frames)
    }

    private suspend fun fixture(
        assertions: AssertionRepository = UnifiedMcpTestFixture.mock(),
        undo: MemoryRevisionUndoRepository = UnifiedMcpTestFixture.mock(),
        frames: FrameReadRepository = UnifiedMcpTestFixture.mock(),
    ): Pair<UnifiedMcpTestFixture, EntityRepository> {
        var callbacks = emptyList<AiToolCallback>()
        val fixture = UnifiedMcpTestFixture(object : AiToolProvider { override fun getTools() = callbacks }).initialize()
        val repository = UnifiedMcpTestFixture.mock<EntityRepository>()
        val service = EntityApplicationService(repository, fixture.projects, frameEmbedder)
        val assertionService = AssertionApplicationService(assertions, fixture.projects, embedder, frameEmbedder)
        val frameService = FrameReadApplicationService(frames, fixture.projects)
        val contextSearch = UnifiedMcpTestFixture.mock<FrameSearchApplicationService>()
        callbacks = listOf(MemoryEntityCreateToolCallback(service), MemoryEntityGetToolCallback(service),
            MemoryEntitySearchToolCallback(service), MemoryEntityRenameToolCallback(service),
            MemoryAssertionRecordToolCallback(assertionService), MemoryAssertionChangeToolCallback(assertionService),
            MemoryAssertionListToolCallback(assertionService),
            MemoryFrameSearchToolCallback(frameService, contextSearch), MemoryFrameGetToolCallback(frameService),
            MemoryFrameDefinitionSearchToolCallback(frameService, contextSearch),
            MemoryFrameReindexToolCallback(contextSearch),
            MemoryRevisionUndoToolCallback(MemoryRevisionUndoService(undo, fixture.projects, embedder, frameEmbedder)),
            mcpTestTool("memory_remember"), mcpTestTool("memory_maintenance"))
        return fixture to repository
    }
}

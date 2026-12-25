package com.gromozeka.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.gromozeka.application.service.ParallelToolExecutor
import com.gromozeka.application.service.memory.*
import com.gromozeka.application.service.memory.semantic.AssertionApplicationService
import com.gromozeka.application.service.memory.semantic.EntityApplicationService
import com.gromozeka.application.service.memory.semantic.MemoryRevisionService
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
    @Test
    fun `only manual semantic memory tools are listed and require a project`() = runBlocking<Unit> {
        val (fixture, _) = fixture()
        val tools = fixture.service.list(fixture.caller)
        assertEquals(semanticMemoryToolNames, tools.map { it.name }.toSet())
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
        Mockito.`when`(repository.rename(namespace, id, "Orion", actor))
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
        Mockito.verify(repository).rename(namespace, id, "Orion", actor)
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
    fun `assertion tools require project READ for list and WRITE for record`() = runBlocking<Unit> {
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
        Mockito.verify(fixture.projects).requirePermission(fixture.user.id, fixture.project.id, ProjectPermission.WRITE)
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
    fun `Assertion input errors do not put original Source text or invalid values in results or logs`() = runBlocking<Unit> {
        val assertions = UnifiedMcpTestFixture.mock<AssertionRepository>()
        val (fixture, _) = fixture(assertions)
        val logger = LoggerFactory.getLogger(ParallelToolExecutor::class.java) as Logger
        val events = ListAppender<ILoggingEvent>().also {
            it.context = logger.loggerContext
            it.start()
            logger.addAppender(it)
        }
        val sourceText = "synthetic-source-text-not-for-logs"
        val invalidTime = "synthetic-invalid-timestamp-not-for-logs"
        try {
            val inputs = listOf(
                """{"content":"$sourceText","unknown":true}""" to "Invalid source:",
                """{"content":"$sourceText","observed_at":"$invalidTime"}""" to "Invalid source.observed_at:",
                """{"id":"source:id","content":"$sourceText"}""" to "Invalid source:",
            )
            for ((source, expectedError) in inputs) {
                val result = fixture.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, """{
                    "source":$source, "anchor":{"quote":"Atlas"}, "frame":{"id":"frame:id"},
                    "_grz":{"project_id":"${fixture.project.id.value}"}
                }""")
                assertTrue(result.isError)
                assertContains(result.renderText(), expectedError)
                assertFalse(sourceText in result.renderText())
                assertFalse(invalidTime in result.renderText())
            }
            assertEquals(inputs.size, events.list.count { it.formattedMessage.startsWith("Tool execution failed:") })
            for (event in events.list) {
                val logged = event.formattedMessage + (event.throwableProxy?.let(ThrowableProxyUtil::asString) ?: "")
                assertFalse(sourceText in logged)
                assertFalse(invalidTime in logged)
            }
            Mockito.verifyNoInteractions(assertions)
        } finally {
            logger.detachAppender(events)
            events.stop()
        }
    }

    private suspend fun fixture(
        assertions: AssertionRepository = UnifiedMcpTestFixture.mock(),
    ): Pair<UnifiedMcpTestFixture, EntityRepository> {
        var callbacks = emptyList<AiToolCallback>()
        val fixture = UnifiedMcpTestFixture(object : AiToolProvider { override fun getTools() = callbacks }).initialize()
        val repository = UnifiedMcpTestFixture.mock<EntityRepository>()
        val revisions = MemoryRevisionService { _, _ -> null }
        val service = EntityApplicationService(repository, revisions, fixture.projects)
        val assertionService = AssertionApplicationService(assertions, revisions, fixture.projects)
        callbacks = listOf(MemoryEntityCreateToolCallback(service), MemoryEntityGetToolCallback(service),
            MemoryEntitySearchToolCallback(service), MemoryEntityRenameToolCallback(service),
            MemoryAssertionRecordToolCallback(assertionService), MemoryAssertionListToolCallback(assertionService),
            mcpTestTool("memory_remember"), mcpTestTool("memory_maintenance"))
        return fixture to repository
    }
}

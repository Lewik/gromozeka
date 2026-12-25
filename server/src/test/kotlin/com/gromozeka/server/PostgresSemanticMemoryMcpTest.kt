package com.gromozeka.server

import com.gromozeka.application.service.memory.MEMORY_ASSERTION_LIST_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ASSERTION_RECORD_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ENTITY_CREATE_TOOL_NAME
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.Settings
import com.gromozeka.domain.service.AuthenticationService
import com.gromozeka.domain.service.FirstUserBootstrapToken
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.server.testsupport.app.ServerTestHarness
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

@EnabledIfEnvironmentVariable(named = "GROMOZEKA_POSTGRES_RUNTIME_TEST", matches = "true")
class PostgresSemanticMemoryMcpTest {
    @Test
    fun `MCP records two exact Source quotes for one Frame without rewriting earlier snapshots`() = runBlocking<Unit> {
        val url = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_URL"))
        val username = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_USER"))
        val password = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_PASSWORD"))
        val schema = "semantic_mcp_${UUID.randomUUID().toString().replace("-", "")}"
        try {
            ServerTestHarness(settings = Settings(), subscriptionSession = null, aiCatalogTransform = { it }, systemProperties = mapOf(
                "gromozeka.postgres.jdbc-url" to url, "gromozeka.postgres.username" to username,
                "gromozeka.postgres.password" to password, "gromozeka.postgres.schema" to schema,
                "gromozeka.llm.cassette.mode" to "replay-only",
            )).use { harness ->
                val context = harness.context
                val authentication = context.getBean(AuthenticationService::class.java)
                val session = authentication.createFirstUser(
                    assertNotNull(context.getBean(FirstUserBootstrapToken::class.java).currentToken()),
                    "semantic-owner", "Semantic memory test owner", "synthetic-test-password".toCharArray(), "semantic-mcp-test",
                )
                val projects = context.getBean(ProjectAccessService::class.java)
                val project = projects.create(session.user.id, "Atlas")
                SpringHttpTestFixture(GromozekaStatelessMcpHttp(context.getBean(GromozekaMcpServerFactory::class.java)),
                    authentication = authentication).use { http ->
                    val api = Caller(http, session.token, project.id)
                    val atlas = api.success(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"Atlas"}""").record("entity", "id")
                    val postgres = api.success(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"PostgreSQL"}""").record("entity", "id")
                    val firstInput = """{
                        "source":{"content":"📌 Note: Atlas uses PostgreSQL.\n","locator":{"kind":"document","external_id":"atlas-doc"}},
                        "anchor":{"quote":"Atlas uses PostgreSQL."},
                        "frame":{"definition":{"name":"uses","description":"A system uses a technology.","roles":{"user":"The user.","tool":"The technology."}},
                                 "role_values":{"user":[$atlas],"tool":[$postgres]}}
                    }"""
                    val first = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, firstInput)
                    val firstEvidence = first.getValue("evidence").jsonObject
                    val frame = firstEvidence.record("frame", "id")
                    val second = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, """{
                        "source":{"content":"Atlas runs on PostgreSQL.","locator":{"kind":"message","external_id":"secret://literal-reference"}},
                        "anchor":{"start_offset":0,"end_offset":25}, "frame":{"id":$frame}
                    }""")
                    val secondEvidence = second.getValue("evidence").jsonObject
                    assertEquals(frame, secondEvidence.record("frame", "id"))
                    assertNotEquals(firstEvidence.record("source", "id"), secondEvidence.record("source", "id"))
                    assertEquals(JsonPrimitive("Atlas uses PostgreSQL."), firstEvidence["quote"])
                    assertEquals(JsonPrimitive("Atlas runs on PostgreSQL."), secondEvidence["quote"])
                    val secondLocator = secondEvidence.getValue("source").jsonObject.getValue("locator").jsonObject
                    assertEquals(JsonPrimitive("secret://literal-reference"), secondLocator["external_id"])
                    assertEquals(JsonPrimitive(3), first["revision"])
                    assertEquals(JsonPrimitive(4), second["revision"])
                    assertEquals(emptyList(), api.list(atlas, revision = 2))
                    assertEquals(listOf(firstEvidence), api.list(atlas, revision = 3))
                    assertEquals(listOf(secondEvidence, firstEvidence), api.list(postgres))
                    assertFalse("content" in firstEvidence.getValue("source").jsonObject)

                    val bad = api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, firstInput.replace(
                        "\"quote\":\"Atlas uses PostgreSQL.\"", "\"quote\":\"Atlas uses MySQL.\""))
                    assertTrue(bad.getValue("isError").jsonPrimitive.boolean, bad.toString())
                    assertEquals(JsonPrimitive(4), api.success(MEMORY_ASSERTION_LIST_TOOL_NAME, """{"entity_id":$atlas}""")["revision"])
                }
            }
        } finally {
            DriverManager.getConnection(url, username, password).use { connection ->
                connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS $schema CASCADE") }
            }
        }
    }

    private class Caller(val http: SpringHttpTestFixture, val token: String, val project: Project.Id) {
        suspend fun call(name: String, input: String): JsonObject {
            val response = http.perform(post("/mcp").secureTestRequest(token).contentType("application/json")
                .header("Accept", "application/json, text/event-stream").header("MCP-Protocol-Version", "2025-06-18")
                .content(buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                    putJsonObject("params") {
                        put("name", name)
                        putJsonObject("arguments") {
                            Json.parseToJsonElement(input).jsonObject.forEach { (key, value) -> put(key, value) }
                            putJsonObject("_grz") { put("project_id", project.value) }
                        }
                    }
                }.toString()))
            assertEquals(200, response.status, response.contentAsString)
            return Json.parseToJsonElement(response.contentAsString).jsonObject.getValue("result").jsonObject
        }

        suspend fun success(name: String, input: String): JsonObject {
            val result = call(name, input)
            assertFalse(result.getValue("isError").jsonPrimitive.boolean, result.toString())
            return result.getValue("structuredContent").jsonObject
        }

        suspend fun list(entityId: JsonPrimitive, revision: Long? = null) = success(MEMORY_ASSERTION_LIST_TOOL_NAME,
            buildJsonObject {
                put("entity_id", entityId)
                revision?.let { put("revision", it) }
            }.toString()).getValue("assertions").jsonArray.toList()
    }

    private fun JsonObject.record(key: String, field: String) = getValue(key).jsonObject.getValue(field).jsonPrimitive
}

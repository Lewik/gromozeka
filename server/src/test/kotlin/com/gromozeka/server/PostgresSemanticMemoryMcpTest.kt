package com.gromozeka.server

import com.gromozeka.application.service.ConversationArtifactApplicationService
import com.gromozeka.application.service.memory.MEMORY_ASSERTION_CHANGE_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ASSERTION_LIST_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ASSERTION_RECORD_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ASSERTION_REINDEX_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ASSERTION_SEARCH_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ENTITY_CREATE_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ENTITY_GET_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ENTITY_RENAME_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_ENTITY_SEARCH_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_FRAME_GET_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_FRAME_REINDEX_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_FRAME_SEARCH_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_REVISION_UNDO_TOOL_NAME
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Conversation.Message.ContentItem
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.Settings
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiCallException
import com.gromozeka.domain.model.ai.AiCallFailure
import com.gromozeka.domain.model.ai.AiCatalog
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.resolveEmbeddingDimensions
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.safeToolOutputText
import com.gromozeka.domain.repository.NamedSecretRepository
import com.gromozeka.domain.repository.ProjectRepository
import com.gromozeka.domain.service.AiConfigurationService
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.AiEmbeddingResponse
import com.gromozeka.domain.service.AiEmbeddingVector
import com.gromozeka.domain.service.AiRequestResponseExecutionHandler
import com.gromozeka.domain.service.AuthenticationService
import com.gromozeka.domain.service.DirectAiEmbeddingProvider
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.ConversationRuntimeCapability
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity
import com.gromozeka.domain.service.ConversationRuntimeWorkerRegistration
import com.gromozeka.domain.service.ConversationRuntimeWorkerRegistry
import com.gromozeka.domain.service.ConversationRuntimeWorkerSessionId
import com.gromozeka.domain.service.FirstUserBootstrapToken
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.WorkerEnvironmentProfile
import com.gromozeka.domain.service.WorkerNativeShell
import com.gromozeka.domain.service.WorkerOperatingSystem
import com.gromozeka.remote.protocol.AiRequestResponseGatewayCodec
import com.gromozeka.remote.protocol.WorkerGatewayMessage
import com.gromozeka.remote.protocol.WorkerGatewayOperation
import com.gromozeka.server.testsupport.app.ServerTestHarness
import com.gromozeka.worker.runtime.KtorWorkerGatewayTransport
import com.gromozeka.worker.runtime.SnapshotWorkerRequestJournal
import com.gromozeka.worker.runtime.WorkerGatewayOutbound
import com.gromozeka.worker.runtime.WorkerGatewayRuntime
import com.gromozeka.worker.runtime.WorkerRequestHandler
import com.gromozeka.worker.runtime.WorkerRequestSnapshotStore
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.*
import kotlin.time.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mockito.Mockito
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

@EnabledIfEnvironmentVariable(named = "GROMOZEKA_POSTGRES_RUNTIME_TEST", matches = "true")
class PostgresSemanticMemoryMcpTest {
    @Test
    fun `MCP records two exact Source quotes for one Frame without rewriting earlier snapshots`() = withGateway { api, _, _ ->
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

    @Test
    fun `list returns exact quotes with UTF-16 offsets for supplementary Unicode characters`() = withGateway { api, _, _ ->
        val atlas = api.createEntity("Atlas")
        val firstQuote = "Atlas reports 🧪 results."
        val secondQuote = "📌 Follow-up: Cafe\u0301 is ready."
        val content = "📎 Notes: $firstQuote\n" + "🌍 $secondQuote"
        val first = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, """{
            "source":{"content":${JsonPrimitive(content)}},"anchor":{"quote":${JsonPrimitive(firstQuote)}},
            "frame":{"definition":{"name":"reports","description":"A component reports a result.","roles":{"component":"The component."}},
                     "role_values":{"component":[$atlas]}}
        }""").getValue("evidence").jsonObject
        val source = first.record("source", "id")
        val frame = first.record("frame", "id")
        val start = content.indexOf(secondQuote)
        val second = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, """{
            "source":{"id":$source},"anchor":{"start_offset":$start,"end_offset":${start + secondQuote.length}},
            "frame":{"id":$frame}
        }""").getValue("evidence").jsonObject

        val listed = api.list(atlas)
        assertEquals(listOf(second, first), listed)
        for ((evidence, quote) in listOf(first to firstQuote, second to secondQuote)) {
            assertEquals(JsonPrimitive(quote), evidence["quote"])
            assertFalse("content" in evidence.getValue("source").jsonObject)
            val anchor = evidence.getValue("assertion").jsonObject.getValue("source_anchor").jsonObject
            val offset = content.indexOf(quote)
            assertEquals(JsonPrimitive(offset), anchor["start_offset"])
            assertEquals(JsonPrimitive(offset + quote.length), anchor["end_offset"])
        }
    }

    @Test
    fun `revision and retraction change one Assertion without changing old snapshots`() = withGateway { api, _, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val sqlite = api.createEntity("SQLite")
        val initial = api.recordSource(atlas, postgres, "Atlas uses PostgreSQL.").getValue("evidence").jsonObject
        val oldId = initial.record("assertion", "id")
        val independent = api.recordSource(atlas, postgres, "Atlas runs on PostgreSQL.", initial.record("frame", "id"))
        val independentEvidence = independent.getValue("evidence").jsonObject
        val oldRevision = independent.getValue("revision").jsonPrimitive.long
        val oldPage = api.success(MEMORY_ASSERTION_LIST_TOOL_NAME, """{"entity_id":$atlas,"limit":1}""")
        assertEquals(independentEvidence, oldPage.getValue("assertions").jsonArray.single())
        val cursor = oldPage.getValue("next_cursor").jsonObject
        val definition = initial.record("definition", "id")
        val correctionInput = """{
            "assertion_id":$oldId,"action":"revise",
            "replacement":{
                "source":{"content":"Correction: Atlas uses SQLite."},
                "anchor":{"quote":"Atlas uses SQLite."},
                "frame":{"definition":{"id":$definition},"role_values":{"user":[$atlas],"tool":[$sqlite]}}
            }
        }"""
        val correction = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, correctionInput)
        assertEquals(JsonPrimitive("revised"), correction["status"])
        assertEquals(oldId, correction["assertion_id"])
        val correctionRevision = correction.getValue("revision").jsonPrimitive.long
        val replacementId = correction.getValue("replacement_assertion_id").jsonPrimitive
        assertEquals(oldRevision + 1, correctionRevision)
        val revisedList = api.list(atlas)
        val replacement = revisedList.first().jsonObject
        assertEquals(replacementId, replacement.record("assertion", "id"))
        assertEquals(JsonPrimitive("Atlas uses SQLite."), replacement["quote"])
        assertEquals(JsonPrimitive(correctionRevision), replacement.record("assertion", "created_in_revision"))
        assertEquals(listOf<JsonElement>(replacement, independentEvidence), revisedList)
        assertEquals(listOf(independentEvidence), api.list(postgres))
        assertEquals(listOf(replacement), api.list(sqlite))
        assertTrue(api.call(MEMORY_ASSERTION_CHANGE_TOOL_NAME, correctionInput).getValue("isError").jsonPrimitive.boolean)

        val retractionQuote = "The Atlas team withdrew its latest database note."
        val retractionInput = """{
            "assertion_id":$replacementId,"action":"retract",
            "evidence":{"source":{"content":"Update: $retractionQuote"},"anchor":{"quote":"$retractionQuote"}}
        }"""
        val retraction = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, retractionInput)
        assertEquals(JsonPrimitive("retracted"), retraction["status"])
        assertEquals(JsonPrimitive(correctionRevision + 1), retraction["revision"])
        assertFalse("replacement_assertion_id" in retraction)
        val anchor = retraction.getValue("source_anchor").jsonObject
        assertEquals(JsonPrimitive(8), anchor["start_offset"])
        assertEquals(JsonPrimitive(8 + retractionQuote.length), anchor["end_offset"])
        val replay = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{"assertion_id":$replacementId,"action":"retract"}""")
        assertEquals(JsonPrimitive("already_retracted"), replay["status"])
        assertEquals(retraction["revision"], replay["revision"])
        assertEquals(anchor, replay["source_anchor"])

        assertEquals(listOf(independentEvidence), api.list(atlas))
        assertTrue(api.list(sqlite).isEmpty())
        assertEquals(listOf(independentEvidence, initial), api.list(atlas, revision = oldRevision))
        assertEquals(revisedList, api.list(atlas, revision = correctionRevision))
        val restOfOldPage = api.page(atlas, cursor).body
        assertEquals(JsonPrimitive(oldRevision), restOfOldPage["revision"])
        assertEquals(initial, restOfOldPage.getValue("assertions").jsonArray.single())
        assertEquals(retraction["revision"], api.page(atlas).body["revision"])
    }

    @Test
    fun `Undo of a mistaken correction restores its target and invalidates only the undone snapshot`() = withGateway { api, _, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val sqlite = api.createEntity("SQLite")
        val original = api.recordSource(atlas, postgres, "Atlas uses PostgreSQL.").getValue("evidence").jsonObject
        val originalId = original.record("assertion", "id")
        val independent = api.recordSource(atlas, postgres, "Atlas runs on PostgreSQL.", original.record("frame", "id"))
        val previous = independent.getValue("revision").jsonPrimitive.long
        val earlier = api.list(atlas, previous)
        val mistaken = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{
            "assertion_id":$originalId,"action":"revise",
            "replacement":{"source":{"content":"Atlas uses SQLite."},"anchor":{"quote":"Atlas uses SQLite."},
                "frame":{"definition":{"id":${original.record("definition", "id")}},"role_values":{"user":[$atlas],"tool":[$sqlite]}}}
        }""")
        val revision = mistaken.getValue("revision").jsonPrimitive.long
        val oldPage = api.success(MEMORY_ASSERTION_LIST_TOOL_NAME, """{"entity_id":$atlas,"limit":1}""")
        val invalidatedCursor = oldPage.getValue("next_cursor").jsonObject
        val undone = api.success(MEMORY_REVISION_UNDO_TOOL_NAME, """{"expected_revision":$revision}""")
        assertEquals(JsonPrimitive(revision), undone["undone_revision"])
        assertEquals(JsonPrimitive(previous), undone["revision"])
        assertEquals(earlier, api.list(atlas))
        assertTrue(api.list(sqlite).isEmpty())
        for (input in listOf(api.listInput(atlas, revision = revision), api.listInput(atlas, cursor = invalidatedCursor))) {
            val failure = api.call(MEMORY_ASSERTION_LIST_TOOL_NAME, input)
            assertTrue(failure.getValue("isError").jsonPrimitive.boolean)
            assertContains(failure.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content,
                "permanently removed by Undo")
        }
        val later = api.recordSource(atlas, postgres, "The upgrade guide confirms the PostgreSQL dependency.", original.record("frame", "id"))
        assertEquals(JsonPrimitive(revision + 1), later["revision"])
        assertTrue(api.call(MEMORY_REVISION_UNDO_TOOL_NAME, """{"expected_revision":$revision}""").getValue("isError").jsonPrimitive.boolean)
        assertEquals(later["revision"], api.page(atlas).body["revision"])
        assertEquals(earlier, api.list(atlas, previous))
    }

    @Test
    fun `list shows each Assertion once and keeps a fixed cursor across retraction and Undo`() = withGateway { api, _, _ ->
        val atlas = api.createEntity("Atlas")
        val first = api.recordSource(atlas, atlas, "Atlas uses its own task runner.").getValue("evidence").jsonObject
        val frame = first.record("frame", "id")
        val second = api.recordSource(atlas, atlas, "The guide confirms Atlas runs its own tasks.", frame)
        val newest = second.getValue("evidence").jsonObject
        val firstPage = api.success(MEMORY_ASSERTION_LIST_TOOL_NAME, """{"entity_id":$atlas,"limit":1}""")
        assertEquals(newest, firstPage.getValue("assertions").jsonArray.single().jsonObject)
        val cursor = firstPage.getValue("next_cursor").jsonObject
        val retracted = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{
            "assertion_id":${first.record("assertion", "id")},"action":"retract"
        }""")
        assertEquals(listOf(newest), api.list(atlas))
        val pinned = api.page(atlas, cursor).body
        assertEquals(second["revision"], pinned["revision"])
        assertEquals(first, pinned.getValue("assertions").jsonArray.single().jsonObject)
        assertFalse("next_cursor" in pinned)

        api.success(MEMORY_REVISION_UNDO_TOOL_NAME, """{"expected_revision":${retracted.getValue("revision")}}""")
        assertEquals(listOf(newest, first), api.list(atlas))
        assertEquals(pinned, api.page(atlas, cursor).body)
    }

    @Test
    fun `pages keep complete Runtime JSON and do not move when another Assertion is written`() = withGateway { api, context, user ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val first = api.recordSource(atlas, postgres, "Atlas uses PostgreSQL.").getValue("evidence").jsonObject
        val frame = first.record("frame", "id")
        val expected = mutableListOf<JsonElement>(first)
        repeat(12) { index ->
            // C1 controls occupy more characters in the actual Runtime preview than in the wire JSON.
            val quote = "Atlas ${"\u0085".repeat(3500)} PostgreSQL $index."
            expected += api.recordSource(atlas, postgres, quote, frame).getValue("evidence").jsonObject
        }
        val conversation = context.getBean(ConversationDomainService::class.java).create(
            api.project, setOf(Conversation.Participant.User(user)), "Assertion paging test",
        )
        val artifacts = context.getBean(ConversationArtifactApplicationService::class.java)
        var page = api.page(atlas)
        val snapshotRevision = page.body.getValue("revision")
        assertTrue("next_cursor" in page.body, "Valid quotes exceed one Runtime page")
        api.recordSource(atlas, postgres, "A later source says Atlas uses PostgreSQL.", frame)
        assertNotEquals(snapshotRevision, api.page(atlas).body["revision"])
        val cursor = page.body.getValue("next_cursor").jsonObject
        for (badInput in listOf(
            api.listInput(postgres, cursor = cursor),
            api.listInput(atlas, revision = snapshotRevision.jsonPrimitive.long, cursor = cursor),
            api.listInput(atlas, cursor = JsonObject(cursor + ("project_id" to JsonPrimitive("some-other-project")))),
        )) {
            assertTrue(api.call(MEMORY_ASSERTION_LIST_TOOL_NAME, badInput).getValue("isError").jsonPrimitive.boolean)
        }
        val seen = mutableListOf<JsonElement>()
        var pageCount = 0
        while (true) {
            pageCount++
            assertTrue(pageCount <= expected.size, "Continuation must advance")
            assertEquals(snapshotRevision, page.body["revision"])
            val toolResult = ContentItem.ToolResult(
                ContentItem.ToolCall.Id("assertion-page-$pageCount"), MEMORY_ASSERTION_LIST_TOOL_NAME,
                listOf(ContentItem.ToolResult.Data.Text(page.text)),
            )
            val stored = artifacts.persistAndCommitToolResults(conversation, user, listOf(toolResult)).single()
            val persistedText = stored.result.filterIsInstance<ContentItem.ToolResult.Data.Text>().single().content
            assertTrue(persistedText.length <= 65_536)
            assertEquals(page.body, Json.parseToJsonElement(persistedText))
            val assertions = page.body.getValue("assertions").jsonArray
            assertTrue(assertions.isNotEmpty())
            assertEquals(assertions.size, page.body.getValue("count").jsonPrimitive.int)
            seen.addAll(assertions)
            val next = page.body["next_cursor"]?.jsonObject ?: break
            page = api.page(atlas, next)
        }
        assertTrue(pageCount > 1)
        assertEquals(expected.reversed(), seen)
    }

    @Test
    fun `evidence too large for one result is rejected before publication`() = withGateway { api, _, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val quote = "Atlas uses PostgreSQL."
        val input = buildJsonObject {
            putJsonObject("source") { put("content", quote) }
            putJsonObject("anchor") { put("quote", quote) }
            putJsonObject("frame") {
                putJsonObject("definition") {
                    put("name", "uses")
                    put("description", "Technology use.")
                    putJsonObject("roles") { repeat(32) { put("role$it", "D" + "\u0085".repeat(511)) } }
                }
                putJsonObject("role_values") {
                    put("role0", JsonArray(listOf(atlas)))
                    put("role1", JsonArray(listOf(postgres)))
                }
            }
        }
        val response = api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, input.toString())
        assertTrue(response.getValue("isError").jsonPrimitive.boolean)
        assertContains(response.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content,
            "Assertion evidence is too large for one tool result")
        val bank = api.page(atlas).body
        assertEquals(JsonPrimitive(2), bank["revision"])
        assertEquals(JsonArray(emptyList()), bank["assertions"])
    }

    @Test
    fun `MCP treats Entity names aliases and search terms as literal data`() =
        withGateway(additionalSources = listOf(UnusedNamedSecretStore::class.java)) { api, context, _ ->
            val name = "secret://entity-name-fixture"
            val alias = "secret://entity-alias-fixture"
            val renamed = "secret://entity-renamed-fixture"
            val miss = api.success(MEMORY_ENTITY_SEARCH_TOOL_NAME, """{"query":"$name"}""")
            assertEquals(JsonPrimitive(name), miss["query"])
            assertEquals(JsonArray(emptyList()), miss["matches"])

            val created = api.success(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"$name","aliases":["$alias"]}""")
            val id = created.record("entity", "id")
            val lookup = """{"entity_id":$id}"""
            val stored = api.success(MEMORY_ENTITY_GET_TOOL_NAME, lookup)
            assertEquals(JsonPrimitive(name), stored.record("entity", "canonical_name"))
            assertEquals(JsonArray(listOf(JsonPrimitive(alias))), stored.getValue("entity").jsonObject["aliases"])

            api.success(MEMORY_ENTITY_RENAME_TOOL_NAME, """{"entity_id":$id,"canonical_name":"$renamed"}""")
            val updated = api.success(MEMORY_ENTITY_GET_TOOL_NAME, lookup)
            assertEquals(JsonPrimitive(renamed), updated.record("entity", "canonical_name"))
            val match = api.success(MEMORY_ENTITY_SEARCH_TOOL_NAME, """{"query":"$alias"}""")
                .getValue("matches").jsonArray.single().jsonObject
            assertEquals(id, match.record("entity", "id"))
            assertEquals(JsonPrimitive("exact_alias"), match["match"])
            Mockito.verifyNoInteractions(context.getBean(NamedSecretRepository::class.java))
        }

    @Test
    fun `MCP finds an Entity by alias without returning aliases in search`() = withGateway { api, _, _ ->
        val aliases = (1..10).map { index ->
            val label = "Atlas alias $index"
            label + "\u0080".repeat(512 - label.length)
        }
        fun request(name: String, inputAliases: List<String>) = buildJsonObject {
            put("canonical_name", name)
            put("aliases", JsonArray(inputAliases.map(::JsonPrimitive)))
        }.toString()
        val created = api.success(MEMORY_ENTITY_CREATE_TOOL_NAME, request("Atlas", aliases))
        val rejected = api.call(MEMORY_ENTITY_CREATE_TOOL_NAME, request("Other", aliases + "Another name"))
        assertTrue(rejected.getValue("isError").jsonPrimitive.boolean)

        val search = api.success(MEMORY_ENTITY_SEARCH_TOOL_NAME, buildJsonObject {
            put("query", aliases.first())
        }.toString())
        assertEquals(created["revision"], search["revision"])
        val hit = search.getValue("matches").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("exact_alias"), hit["match"])
        val match = hit.getValue("entity").jsonObject
        assertEquals(buildJsonObject { put("id", created.record("entity", "id")); put("canonical_name", "Atlas") }, match)
        assertEquals(JsonPrimitive(false), search["has_more"])

        val get = api.success(MEMORY_ENTITY_GET_TOOL_NAME, buildJsonObject {
            put("entity_id", match.getValue("id"))
            put("revision", search.getValue("revision"))
        }.toString())
        val returnedAliases = get.getValue("entity").jsonObject.getValue("aliases").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(aliases.sorted(), returnedAliases)
        assertTrue(get.toString().safeToolOutputText().length <= 65_536)
    }

    @Test
    fun `MCP matches whole Entity names and reports more exact candidates than fit the limit`() = withGateway { api, _, _ ->
        api.createEntity("Atlas Service")
        api.createEntity("Managed Atlas")
        val noMatch = api.success(MEMORY_ENTITY_SEARCH_TOOL_NAME, """{"query":"atlas"}""")
        assertEquals(JsonPrimitive(0), noMatch["count"])
        assertEquals(JsonPrimitive(false), noMatch["has_more"])

        val canonical = api.createEntity("Atlas")
        val alias = api.success(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"Orion","aliases":["Atlas"]}""")
            .record("entity", "id")
        val first = api.success(MEMORY_ENTITY_SEARCH_TOOL_NAME, """{"query":" ATLAS ","limit":1}""")
        assertEquals(JsonPrimitive(true), first["has_more"])
        assertEquals(canonical, first.getValue("matches").jsonArray.single().jsonObject.record("entity", "id"))
        val both = api.success(MEMORY_ENTITY_SEARCH_TOOL_NAME, """{"query":"Atlas"}""")
        assertEquals(JsonPrimitive(false), both["has_more"])
        assertEquals(listOf(canonical, alias), both.getValue("matches").jsonArray.map { it.jsonObject.record("entity", "id") })
    }

    @Test
    fun `Frame literals survive MCP recording and correction on their own bank revisions`() = withGateway { api, _, _ ->
        val server = api.createEntity("Gromozeka Server")
        val oldQuote = "The default server port is 8765. It listens on the loopback interface."
        val oldValues = Json.parseToJsonElement("""{
            "component":[$server],"port":[{"integer":8765}],"interfaces":[{"text":"127.0.0.1"},{"text":"localhost"}]
        }""").jsonObject
        val schema = """{"name":"default_listener","description":"The default listener settings of a component.",
            "roles":{"component":"The component.","port":"The TCP port.","interfaces":"The interface labels."}}"""
        fun recording(quote: String, definition: JsonObject, values: JsonObject) = buildJsonObject {
            putJsonObject("source") { put("content", quote) }
            putJsonObject("anchor") { put("quote", quote) }
            putJsonObject("frame") { put("definition", definition); put("role_values", values) }
        }
        val first = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME,
            recording(oldQuote, Json.parseToJsonElement(schema).jsonObject, oldValues).toString())
        val firstEvidence = first.getValue("evidence").jsonObject
        val firstRevision = first.getValue("revision").jsonPrimitive.long
        assertEquals(oldValues, firstEvidence.getValue("frame").jsonObject["role_values"])

        val definition = buildJsonObject { put("id", firstEvidence.record("definition", "id")) }
        val currentQuote = "Correction: the default server port is 9443."
        val newValues = buildJsonObject {
            oldValues.forEach { (key, value) -> if (key != "port") put(key, value) }
            putJsonArray("port") { add(buildJsonObject { put("integer", 9443) }) }
        }
        val revision = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, buildJsonObject {
            put("assertion_id", firstEvidence.record("assertion", "id"))
            put("action", "revise")
            put("replacement", recording(currentQuote, definition, newValues))
        }.toString()).getValue("revision")
        val replacement = api.list(server).single().jsonObject
        assertEquals(JsonPrimitive(currentQuote), replacement["quote"])
        assertEquals(newValues, replacement.getValue("frame").jsonObject["role_values"])
        assertEquals(firstEvidence, api.list(server, firstRevision).single().jsonObject)

        val invalidValues = listOf(
            """{"port":[{"integer":8765}]}""",
            """{"component":[$server],"port":[{"integer":"8765"}]}""",
            """{"component":[$server],"port":[{"integer":8765.5}]}""",
            """{"component":[$server],"port":[{"integer":8765,"text":"8765"}]}""",
        )
        for (values in invalidValues) {
            val invalid = recording(oldQuote, definition, Json.parseToJsonElement(values).jsonObject)
            assertTrue(api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, invalid.toString()).getValue("isError").jsonPrimitive.boolean)
        }
        assertEquals(revision, api.page(server).body["revision"])
    }

    @Test
    fun `HTTP MCP validates Frame integers without rounding`() = withGateway { api, _, _ ->
        val component = api.createEntity("Gromozeka Server")
        val schema = """{"name":"reported_offset","description":"A component reports a byte offset.",
            "roles":{"component":"The component.","offset":"The byte offset."}}"""
        fun recording(definition: String, number: String) = """{
            "source":{"content":"The reported byte offset is $number."},
            "anchor":{"quote":"The reported byte offset is $number."},
            "frame":{"definition":$definition,"role_values":{"component":[$component],"offset":[{"integer":$number}]}}
        }"""
        fun offset(evidence: JsonObject) = evidence.getValue("frame").jsonObject
            .getValue("role_values").jsonObject.getValue("offset").jsonArray.single().jsonObject.getValue("integer")

        val first = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, recording(schema, "9007199254740993.0"))
        val evidence = first.getValue("evidence").jsonObject
        assertEquals(JsonPrimitive(9_007_199_254_740_993L), offset(evidence))
        val definition = """{"id":${evidence.record("definition", "id")}}"""
        fun correction(assertion: JsonPrimitive, number: String) = """{
            "assertion_id":$assertion,"action":"revise","replacement":${recording(definition, number)}
        }"""
        val revised = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME,
            correction(evidence.record("assertion", "id"), "9223372036854775807.0"))
        val replacement = api.list(component).single().jsonObject
        assertEquals(JsonPrimitive(Long.MAX_VALUE), offset(replacement))
        assertEquals(evidence, api.list(component, first.getValue("revision").jsonPrimitive.long).single())

        val assertion = replacement.record("assertion", "id")
        for (invalid in listOf("1.00000000000000001", "9223372036854775808.0")) {
            val results = listOf(
                api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, recording(definition, invalid)),
                api.call(MEMORY_ASSERTION_CHANGE_TOOL_NAME, correction(assertion, invalid)),
            )
            for (result in results) {
                assertTrue(result.getValue("isError").jsonPrimitive.boolean, "Expected $invalid to fail: $result")
                assertContains(result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content,
                    "expected a signed 64-bit integer")
            }
            assertEquals(revised["revision"], api.page(component).body["revision"])
            assertEquals(listOf(replacement), api.list(component))
        }
    }

    @Test
    fun `record and revise reject duplicate active evidence without changing history`() = withGateway { api, _, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val quote = "Atlas uses PostgreSQL."
        val first = api.recordSource(atlas, postgres, quote)
        val evidence = first.getValue("evidence").jsonObject
        val assertion = evidence.record("assertion", "id")
        val frame = evidence.record("frame", "id")
        val source = evidence.record("source", "id")
        val exactEvidence = """{
            "source":{"id":$source},
            "anchor":{"start_offset":0,"end_offset":${quote.length}},"frame":{"id":$frame}
        }"""
        val independent = api.recordSource(atlas, postgres, "Our guide also says Atlas uses PostgreSQL.", frame)
        val secondEvidence = independent.getValue("evidence").jsonObject
        val head = independent.getValue("revision").jsonPrimitive
        api.expectDuplicate(MEMORY_ASSERTION_RECORD_TOOL_NAME, exactEvidence, "assertion", assertion, head)
        api.expectDuplicate(MEMORY_ASSERTION_RECORD_TOOL_NAME,
            """{"source":{"content":"$quote"},"anchor":{"quote":"$quote"},"frame":{"id":$frame}}""", "source", source, head)
        for (target in listOf(assertion, secondEvidence.record("assertion", "id"))) {
            api.expectDuplicate(MEMORY_ASSERTION_CHANGE_TOOL_NAME,
                """{"assertion_id":$target,"action":"revise","replacement":$exactEvidence}""", "assertion", assertion, head)
        }
        assertEquals(head, api.page(atlas).body["revision"])
        assertEquals(listOf(secondEvidence, evidence), api.list(atlas))

        val retracted = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{"assertion_id":$assertion,"action":"retract"}""")
        assertEquals(JsonPrimitive(head.long + 1), retracted["revision"])
        assertEquals(listOf(secondEvidence), api.list(atlas))
        assertEquals(listOf(evidence), api.list(atlas, first.getValue("revision").jsonPrimitive.long))
        val restored = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, exactEvidence)
        assertEquals(JsonPrimitive(head.long + 2), restored["revision"])
        assertNotEquals(assertion, restored.getValue("evidence").jsonObject.record("assertion", "id"))
    }

    @Test
    fun `new evidence rejects exact Source FrameDefinition and Frame duplicates separately`() = withGateway { api, _, _ ->
        val atlas = api.createEntity("Atlas")
        val occurrences = """"users":[$atlas],"environments":[{"text":"prod"},{"text":"staging"}]"""
        val roles = """{"users":"The component.","environments":"Deployed environments."}"""
        val schema = """{"name":"deployed_in","description":"A deployment.","roles":$roles}"""
        fun reference(id: JsonPrimitive) = """{"id":$id}"""
        fun frame(definition: String, values: String = occurrences) = """{"definition":$definition,"role_values":{$values}}"""
        val quote = "Atlas runs in prod and staging."
        fun source(locator: String, observedAt: String = "2026-12-20T12:00:00Z") = """{
            "content":"$quote","locator":{"kind":"document","external_id":"$locator"},"observed_at":"$observedAt"
        }"""
        fun recording(source: String, frame: String) = """{"source":$source,"anchor":{"quote":"$quote"},"frame":$frame}"""
        val original = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, recording(source("guide"), frame(schema)))
        val evidence = original.getValue("evidence").jsonObject
        val frameId = evidence.record("frame", "id")
        val definitionId = evidence.record("definition", "id")
        val sourceId = evidence.record("source", "id")
        val head = original.getValue("revision").jsonPrimitive
        api.expectDuplicate(MEMORY_ASSERTION_RECORD_TOOL_NAME,
            recording(source("guide"), reference(frameId)), "source", sourceId, head)
        api.expectDuplicate(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{
            "assertion_id":${evidence.record("assertion", "id")},"action":"retract",
            "evidence":{"source":${source("guide")},"anchor":{"quote":"$quote"}}
        }""", "source", sourceId, head)
        val reorderedRoles = """{"environments":"Deployed environments.","users":"The component."}"""
        api.expectDuplicate(MEMORY_ASSERTION_RECORD_TOOL_NAME,
            recording(source("other-guide"), frame(schema.replace(roles, reorderedRoles))), "frame_definition", definitionId, head)
        api.expectDuplicate(MEMORY_ASSERTION_RECORD_TOOL_NAME,
            recording(source("other-guide"), frame(reference(definitionId))), "frame", frameId, head)
        assertEquals(head, api.page(atlas).body["revision"])
        assertEquals(listOf(evidence), api.list(atlas))

        val independent = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, recording(source("other-guide"), reference(frameId)))
        val independentSource = independent.getValue("evidence").jsonObject.record("source", "id")
        assertNotEquals(sourceId, independentSource)
        assertEquals(JsonPrimitive(head.long + 1), independent["revision"])
        val laterObservation = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME,
            recording(source("guide", "2026-12-21T12:00:00Z"), reference(frameId)))
        assertNotEquals(sourceId, laterObservation.getValue("evidence").jsonObject.record("source", "id"))
        val changedOrder = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, recording(reference(sourceId), frame(reference(definitionId),
            """"users":[$atlas],"environments":[{"text":"staging"},{"text":"prod"}]""")))
        assertNotEquals(frameId, changedOrder.getValue("evidence").jsonObject.record("frame", "id"))
        val distinctDefinition = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME,
            recording(reference(sourceId), frame(schema.replace("A deployment.", "A verified deployment."))))
        assertNotEquals(definitionId, distinctDefinition.getValue("evidence").jsonObject.record("definition", "id"))
        assertEquals(JsonPrimitive(head.long + 4), api.page(atlas).body["revision"])
    }

    @Test
    fun `a current canonical Entity name can only belong to one Entity within a project`() = withGateway { api, _, _ ->
        val atlas = api.createEntity("Atlas Lab")
        val beta = api.success(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"Beta","aliases":["Atlas Lab"]}""")
        val betaId = beta.record("entity", "id")
        val head = beta.getValue("revision").jsonPrimitive
        fun rename(id: JsonPrimitive, name: String) = """{"entity_id":$id,"canonical_name":"$name"}"""
        api.expectDuplicate(MEMORY_ENTITY_CREATE_TOOL_NAME, """{"canonical_name":"ATLAS\u00a0LAB"}""", "entity", atlas, head)
        api.expectDuplicate(MEMORY_ENTITY_RENAME_TOOL_NAME, rename(betaId, "atlas lab"), "entity", atlas, head)
        assertEquals(head, api.page(atlas).body["revision"])
        assertEquals(JsonPrimitive("Beta"), api.success(MEMORY_ENTITY_GET_TOOL_NAME, """{"entity_id":$betaId}""")
            .record("entity", "canonical_name"))

        val renamed = api.success(MEMORY_ENTITY_RENAME_TOOL_NAME, rename(atlas, "Atlas Billing"))
        val promoted = api.success(MEMORY_ENTITY_RENAME_TOOL_NAME, rename(betaId, "Atlas Lab"))
        assertEquals(JsonPrimitive(head.long + 1), renamed["revision"])
        assertEquals(JsonPrimitive(head.long + 2), promoted["revision"])
        assertEquals(JsonPrimitive("Atlas Lab"), promoted.record("entity", "canonical_name"))
        assertEquals(JsonArray(emptyList()), promoted.getValue("entity").jsonObject["aliases"])
        val historical = api.success(MEMORY_ENTITY_GET_TOOL_NAME, """{"entity_id":$atlas,"revision":$head}""")
        assertEquals(JsonPrimitive("Atlas Lab"), historical.record("entity", "canonical_name"))
    }

    @Test
    fun `deleting a project retains its memory bank but removes tool access`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val quote = "Atlas uses PostgreSQL."
        val recorded = api.recordSource(atlas, postgres, quote)
        val evidence = recorded.getValue("evidence").jsonObject
        val snapshot = MemorySnapshot(MemoryNamespace.forProject(api.project), recorded.getValue("revision").jsonPrimitive.long)

        val deletion = api.call("grz_project_delete", buildJsonObject {
            put("projectId", api.project.value)
        }.toString(), includeProjectContext = false)
        assertFalse(deletion.getValue("isError").jsonPrimitive.boolean, deletion.toString())
        val deleted = deletion.getValue("structuredContent").jsonObject.getValue("result").jsonObject
        assertEquals(JsonPrimitive(true), deleted["deleted"])
        assertNull(context.getBean(ProjectRepository::class.java).findById(api.project))

        val denied = api.call(MEMORY_ASSERTION_LIST_TOOL_NAME, api.listInput(atlas))
        assertTrue(denied.getValue("isError").jsonPrimitive.boolean, denied.toString())
        val retained = context.getBean(AssertionRepository::class.java).list(snapshot.namespace,
            MemorySnapshot.Selection(revision = snapshot.revision), Entity.Id(atlas.content), limit = 2).assertions.single()
        assertEquals(evidence.record("assertion", "id").content, retained.assertion.id.value)
        assertEquals(evidence.record("source", "id").content, retained.source.id.value)
        assertEquals(quote, retained.quote)
    }

    @Test
    fun `Frame definition search finds and reuses exact same-name definitions even after withdrawal`() = withGateway { api, context, owner ->
        val atlas = api.createEntity("Atlas")
        val first = api.recordServiceFrame(atlas, """{"integer":8765}""", """{"integer":600}""", "First service settings.")
        val firstDefinition = first.getValue("definition").jsonObject
        val firstId = first.record("definition", "id")
        val firstRevision = first.record("assertion", "created_in_revision")
        val second = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, """{
            "source":{"content":"Atlas dashboard uses port 9000."},"anchor":{"quote":"Atlas dashboard uses port 9000."},
            "frame":{"definition":{"name":"service_settings","description":"Dashboard listener settings.",
                "roles":{"service":"Dashboard service.","port":"Dashboard port."}},
                "role_values":{"service":[$atlas],"port":[{"integer":9000}]}}
        }""").getValue("evidence").jsonObject
        val secondDefinition = second.getValue("definition").jsonObject
        assertNotEquals(firstId, second.record("definition", "id"))
        val firstAssertion = first.record("assertion", "id")
        val retracted = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{"assertion_id":$firstAssertion,"action":"retract"}""")
        assertTrue(api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"exact":{"definition_id":$firstId}}""").frameIds().isEmpty())

        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val beforeSearch = provider.inputs.toList()
        val name = """{"name":"service_settings"}"""
        val current = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, name)
        assertEquals(retracted["revision"], current["revision"])
        assertEquals(JsonArray(listOf(firstDefinition, secondDefinition)), current["definitions"])
        assertEquals(JsonPrimitive(false), current["has_more"])
        val limited = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, """{"name":"service_settings","limit":1}""")
        assertEquals(JsonArray(listOf(firstDefinition)), limited["definitions"])
        assertEquals(JsonPrimitive(true), limited["has_more"])
        val historical = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, """{"name":"service_settings","revision":$firstRevision}""")
        assertEquals(firstRevision, historical["revision"])
        assertEquals(JsonArray(listOf(firstDefinition)), historical["definitions"])
        assertEquals(JsonPrimitive(false), historical["has_more"])
        val prefix = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, """{"name":"service"}""")
        assertEquals(JsonArray(emptyList()), prefix["definitions"])
        assertEquals(JsonPrimitive(false), prefix["has_more"])
        for (invalid in listOf("""{"name":"Service settings"}""", """{"name":"service_settings","limit":0}""")) {
            assertTrue(api.call(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, invalid).getValue("isError").jsonPrimitive.boolean)
        }
        val other = context.getBean(ProjectAccessService::class.java).create(owner, "Another bank")
        val foreign = Caller(api.http, api.token, other.id).success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, name)
        assertEquals(JsonArray(emptyList()), foreign["definitions"])
        assertEquals(beforeSearch, provider.inputs.toList(), "Definition search must not call embeddings")

        val existingId = current.getValue("definitions").jsonArray.first().jsonObject.getValue("id").jsonPrimitive
        val reused = api.recordServiceFrame(atlas, """{"integer":9443}""", """{"integer":650}""", "Updated service setting.", existingId)
        assertEquals(firstDefinition, reused["definition"])
        assertNotEquals(first.record("frame", "id"), reused.record("frame", "id"))
    }

    @Test
    fun `MCP searches definitions by meaning without indexing the instance values or needing an active Frame`() = withGateway { api, context, owner ->
        val atlas = api.createEntity("Atlas")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val fragment = "Schema for the network port a service listens on"
        provider.featuresFor = { text ->
            if (text == fragment || text.startsWith("Definition: service settings:")) listOf(1f, 0f)
            else listOf(0f, 1f)
        }
        val first = api.recordServiceFrame(atlas, """{"integer":8765}""", """{"integer":600}""", "Private example of a listening port.")
        val definitionText = provider.requests.last().last()
        assertContains(definitionText, "Definition: service settings: Settings for a service.")
        assertContains(definitionText, "port: Network port.")
        assertFalse(definitionText.contains("Atlas"))
        assertFalse(definitionText.contains("8765"))
        assertFalse(definitionText.contains("Private example"))
        val definition = first.getValue("definition").jsonObject
        val beforeReuse = provider.inputs.count { it.startsWith("Definition:") }
        api.recordServiceFrame(atlas, """{"integer":9443}""", """{"integer":700}""", "Other service port.", definition.getValue("id").jsonPrimitive)
        assertEquals(beforeReuse, provider.inputs.count { it.startsWith("Definition:") })
        val other = api.recordSource(atlas, atlas, "The service uses synthetic tooling.")
        val otherDefinition = other.getValue("evidence").jsonObject.getValue("definition")
        val search = """{"context":${JsonPrimitive(fragment)}}"""
        val result = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, search)
        assertEquals(fragment, provider.inputs.last())
        assertEquals(JsonArray(listOf(definition, otherDefinition)), result["definitions"])
        assertEquals(other["revision"], result["revision"])
        assertEquals(JsonPrimitive(true), result["index_complete"])
        assertNull(result["next_cursor"])
        val limited = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, """{"context":${JsonPrimitive(fragment)},"limit":1}""")
        assertEquals(JsonArray(listOf(definition)), limited["definitions"])
        val beforeInvalid = provider.requests.size
        for (invalid in listOf(
            """{"context":"$fragment","name":"service_settings"}""",
            """{"context":"$fragment","revision":1}""",
            """{"context":"$fragment","limit":11}""",
        )) assertTrue(api.call(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, invalid).getValue("isError").jsonPrimitive.boolean)
        assertEquals(beforeInvalid, provider.requests.size)
        val decoyAssertion = other.getValue("evidence").jsonObject.record("assertion", "id")
        api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{"assertion_id":$decoyAssertion,"action":"retract"}""")
        val withoutActive = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, search)
        assertEquals(JsonArray(listOf(definition, otherDefinition)), withoutActive["definitions"])
        val otherProject = context.getBean(ProjectAccessService::class.java).create(owner, "Empty bank")
        val foreign = Caller(api.http, api.token, otherProject.id).success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, search)
        assertEquals(JsonArray(emptyList()), foreign["definitions"])
    }

    @Test
    fun `MCP rejects a new definition atomically if its embedding fails and Undo removes a published vector`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val quote = "Atlas uses PostgreSQL for reports."
        provider.rejectInput = { it.startsWith("Definition:") }
        provider.failure = tokenLimitRejection
        val failure = api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, api.recordInput(atlas, postgres, quote))
        assertTrue(failure.getValue("isError").jsonPrimitive.boolean)
        assertContains(failure.toString(), "Frame search text is too long")
        assertEquals(JsonPrimitive(2), api.page(atlas).body["revision"])
        assertTrue(api.list(atlas).isEmpty())
        val byName = """{"name":"uses"}"""
        val byMeaning = """{"context":"A system uses a tool"}"""
        assertEquals(JsonArray(emptyList()), api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, byName)["definitions"])
        assertEquals(JsonArray(emptyList()), api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, byMeaning)["definitions"])

        provider.failure = null
        val recorded = api.recordSource(atlas, postgres, quote)
        assertEquals(1, api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, byMeaning).getValue("definitions").jsonArray.size)
        api.success(MEMORY_REVISION_UNDO_TOOL_NAME, """{"expected_revision":${recorded.getValue("revision")}}""")
        val afterUndo = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, byMeaning)
        assertEquals(JsonArray(emptyList()), afterUndo["definitions"])
        assertEquals(JsonPrimitive(true), afterUndo["index_complete"])
        assertEquals(JsonArray(emptyList()), api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, byName)["definitions"])
    }

    @Test
    fun `Frame search matches typed values in any role and returns one card per Frame`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val boreal = api.createEntity("Boreal")
        val port = """{"integer":8765}"""
        val first = api.recordServiceFrame(atlas, port, port, "Atlas service setting recorded.")
        val frame = first.record("frame", "id")
        val definition = first.record("definition", "id")
        api.addFrameQuote(frame, "Atlas service setting was also reported in the release notes.")
        val otherRole = api.recordServiceFrame(boreal, """{"integer":9000}""", port,
            "Boreal service setting recorded.", definition).record("frame", "id")
        val text = api.recordServiceFrame(atlas, """{"text":"8765"}""", """{"integer":600}""",
            "Atlas service setting as text.", definition).record("frame", "id")
        val longPort = api.recordServiceFrame(atlas, """{"integer":9223372036854775807}""", """{"integer":700}""",
            "Atlas maximum test setting.", definition).record("frame", "id")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val callsBefore = provider.inputs.toList()
        val filters = """{"value":$port}"""
        val all = api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"exact":{"filters":[$filters]}}""")
        assertEquals(listOf(frame, otherRole).sortedBy { it.content }, all.frameIds())
        val card = all.getValue("frames").jsonArray.map { it.jsonObject }.single { it["frame_id"] == frame }
        assertEquals(JsonPrimitive("service_settings"), card["definition_name"])
        assertEquals(Json.parseToJsonElement("""[["port","timeout"]]"""), card["matched_roles"])
        assertEquals(JsonPrimitive(atlas.content), card.getValue("role_values_preview").jsonObject.getValue("service").jsonArray.single())
        assertFalse(all.toString().contains("service setting recorded"))

        suspend fun find(filters: String) = api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"exact":{"filters":[$filters]}}""").frameIds()
        assertEquals(listOf(frame), find("""{"role_id":"port","value":$port}"""))
        assertEquals(listOf(otherRole), find("""$filters,{"value":$boreal}"""))
        assertTrue(find("""{"role_id":"port","value":$port},{"value":$boreal}""").isEmpty())
        assertEquals(listOf(text), find("""{"value":{"text":"8765"}}"""))
        assertEquals(listOf(longPort), find("""{"value":{"integer":9223372036854775807}}"""))
        assertEquals(setOf(frame, otherRole, text, longPort), api.success(MEMORY_FRAME_SEARCH_TOOL_NAME,
            """{"exact":{"definition_id":$definition}}""").frameIds().toSet())
        for (input in listOf(
            "{}", """{"exact":{}}""", """{"exact":{"filters":[{"value":{"integer":9223372036854775808}}]}}""",
            """{"exact":{"filters":[{"value":{"integer":1.25}}]}}""",
        )) assertTrue(api.call(MEMORY_FRAME_SEARCH_TOOL_NAME, input).getValue("isError").jsonPrimitive.boolean)
        assertEquals(callsBefore, provider.inputs.toList())
    }

    @Test
    fun `Frame get preserves ID order and returns exact quotes only on request`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val port = """{"integer":8765}"""
        val first = api.recordServiceFrame(atlas, port, port, "First report on Atlas.")
        val frame = first.record("frame", "id")
        val second = api.recordServiceFrame(atlas, """{"integer":9000}""", port, "A second Atlas setting.", first.record("definition", "id"))
        val other = second.record("frame", "id")
        val extras = listOf("Report 2 about Atlas.", "Report 3 about Atlas.", "Report 4 🧪 about Atlas.")
        var revision = second.getValue("assertion").jsonObject.getValue("created_in_revision")
        for (quote in extras) revision = api.addFrameQuote(frame, quote).getValue("revision")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val callsBefore = provider.inputs.toList()
        val ids = """[$other,"frame:missing",$frame]"""
        val bare = api.success(MEMORY_FRAME_GET_TOOL_NAME, """{"frame_ids":$ids,"revision":$revision}""")
        assertEquals(revision, bare["revision"])
        assertEquals(Json.parseToJsonElement("""["frame:missing"]"""), bare["not_found_ids"])
        val bareFrames = bare.getValue("frames").jsonArray.map { it.jsonObject }
        assertEquals(listOf(other, frame), bareFrames.map { it.record("frame", "id") })
        assertTrue(bareFrames.all { "quotes" !in it && "has_more_quotes" !in it })
        assertEquals(first["frame"], bareFrames.last()["frame"])
        assertEquals(first["definition"], bareFrames.last()["definition"])
        val withQuotes = api.success(MEMORY_FRAME_GET_TOOL_NAME,
            """{"frame_ids":$ids,"revision":$revision,"include_quotes":true}""")
        val quoted = withQuotes.getValue("frames").jsonArray.map { it.jsonObject }
        assertEquals(listOf(other, frame), quoted.map { it.record("frame", "id") })
        assertEquals(JsonPrimitive(false), quoted.first()["has_more_quotes"])
        assertEquals(JsonPrimitive(true), quoted.last()["has_more_quotes"])
        val quotes = quoted.last().getValue("quotes").jsonArray.map { it.jsonObject }
        assertEquals(extras.reversed().map(::JsonPrimitive), quotes.map { it["quote"] })
        assertTrue(quotes.all { "content" !in it.getValue("source").jsonObject && it.record("assertion", "frame_id") == frame })
        assertFalse(withQuotes.toString().contains("Fixture prefix"))
        assertTrue(api.call(MEMORY_FRAME_GET_TOOL_NAME, """{"frame_ids":[$frame,$frame]}""").getValue("isError").jsonPrimitive.boolean)
        assertEquals(callsBefore, provider.inputs.toList())
    }

    @Test
    fun `Frame cursor keeps its snapshot through writes and a last withdrawal and cannot cross projects`() = withGateway { api, context, owner ->
        val atlas = api.createEntity("Atlas")
        val port = """{"integer":8765}"""
        val first = api.recordServiceFrame(atlas, port, """{"integer":600}""", "Atlas port first report.")
        val definition = first.record("definition", "id")
        val second = api.recordServiceFrame(atlas, port, """{"integer":700}""", "Atlas port second report.", definition)
        val byId = listOf(first, second).associateBy { it.record("frame", "id") }
        val exact = """{"exact":{"filters":[{"value":$port}]},"limit":1}"""
        val page = api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, exact)
        val head = page.getValue("revision")
        val cursor = page.getValue("next_cursor")
        val other = (byId.keys - page.frameIds().toSet()).single()
        val target = byId.getValue(other).record("assertion", "id")
        val independent = api.addFrameQuote(other, "Another independent report about the same port.")
        api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{"assertion_id":$target,"action":"retract"}""")
        val stillVisible = api.success(MEMORY_FRAME_GET_TOOL_NAME, """{"frame_ids":[$other],"include_quotes":true}""")
        val active = stillVisible.getValue("frames").jsonArray.single().jsonObject.getValue("quotes").jsonArray.single().jsonObject
        assertEquals(independent.getValue("evidence").jsonObject.record("assertion", "id"), active.record("assertion", "id"))
        val last = active.record("assertion", "id")
        api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{"assertion_id":$last,"action":"retract"}""")
        api.recordServiceFrame(atlas, port, """{"integer":800}""", "New Atlas port report.", definition)

        val next = api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"cursor":$cursor}""")
        assertEquals(head, next["revision"])
        assertEquals(listOf(other), next.frameIds())
        assertNull(next["next_cursor"])
        assertFalse(api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"exact":{"filters":[{"value":$port}]}}""").frameIds().contains(other))
        val current = api.success(MEMORY_FRAME_GET_TOOL_NAME, """{"frame_ids":[$other]}""")
        assertEquals(JsonArray(listOf(other)), current["not_found_ids"])
        val historical = api.success(MEMORY_FRAME_GET_TOOL_NAME, """{"frame_ids":[$other],"revision":$head,"include_quotes":true}""")
        val quote = historical.getValue("frames").jsonArray.single().jsonObject.getValue("quotes").jsonArray.single().jsonObject
        assertEquals(target, quote.record("assertion", "id"))
        assertTrue(api.call(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"cursor":$cursor,"revision":$head}""").getValue("isError").jsonPrimitive.boolean)

        val foreignProject = context.getBean(ProjectAccessService::class.java).create(owner, "Another bank")
        val foreign = Caller(api.http, api.token, foreignProject.id)
        assertTrue(foreign.success(MEMORY_FRAME_SEARCH_TOOL_NAME, exact).frameIds().isEmpty())
        val unreadable = foreign.success(MEMORY_FRAME_GET_TOOL_NAME, """{"frame_ids":[$other],"include_quotes":true}""")
        assertEquals(JsonArray(listOf(other)), unreadable["not_found_ids"])
        assertTrue(unreadable.getValue("frames").jsonArray.isEmpty())
        assertTrue(foreign.call(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"cursor":$cursor}""").getValue("isError").jsonPrimitive.boolean)
    }

    @Test
    fun `MCP enriches a fragment with different Frames and never sends Source text for Frame embeddings`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val boreal = api.createEntity("Boreal")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val fragment = "Atlas staging: connection parameters and the release gate"
        provider.featuresFor = { text -> when {
            text == fragment -> listOf(2f, 1f, 0f)
            "service settings:" in text && "Atlas" in text -> listOf(1f, 0f, 0f)
            "release precondition:" in text && "Atlas" in text -> listOf(0f, 1f, 0f)
            else -> listOf(0f, 0f, 1f)
        } }
        val quote = "Verified port 8765 from synthetic notes."
        val port = api.recordServiceFrame(atlas, """{"integer":8765}""", """{"integer":600}""", quote)
        val portId = port.record("frame", "id")
        val firstInputs = provider.inputs.toList()
        assertEquals(3, firstInputs.size)
        assertEquals(quote, firstInputs.first())
        val frameText = firstInputs[1]
        assertContains(frameText, "service settings:")
        assertContains(frameText, "port (Network port.): 8765")
        assertContains(frameText, "service (Service using these settings.): Atlas")
        assertFalse(frameText.contains(atlas.content))
        assertFalse(frameText.contains("Fixture prefix"))
        assertFalse(frameText.contains(quote))
        val extra = "Independent synthetic listener note."
        api.addFrameQuote(portId, extra)
        assertEquals(firstInputs + extra, provider.inputs.toList())

        val policy = api.success(MEMORY_ASSERTION_RECORD_TOOL_NAME, """{
          "source":{"content":"Back up the test environment before release."},
          "anchor":{"quote":"Back up the test environment before release."},
          "frame":{"definition":{"name":"release_precondition","description":"Requirement before deployment.","roles":{"service":"Service to deploy.","condition":"Required step."}},
                   "role_values":{"service":[$atlas],"condition":[{"text":"Take staging snapshot"}]}}
        }""")
        val policyEvidence = policy.getValue("evidence").jsonObject
        val policyId = policyEvidence.record("frame", "id")
        val decoy = api.recordServiceFrame(boreal, """{"integer":8765}""", """{"integer":600}""", "Synthetic Boreal port note.", port.record("definition", "id"))
        val contextInput = """{"context":${JsonPrimitive(fragment)},"limit":2}"""
        val result = api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, contextInput)
        assertEquals(fragment, provider.inputs.last())
        assertEquals(decoy.getValue("assertion").jsonObject["created_in_revision"], result["revision"])
        assertEquals(listOf(portId, policyId), result.frameIds())
        assertEquals(JsonPrimitive(true), result["index_complete"])
        assertNull(result["next_cursor"])
        val cards = result.getValue("frames").jsonArray.map { it.jsonObject }
        assertTrue(cards.all { it.getValue("entity_names").jsonObject[atlas.content] == JsonPrimitive("Atlas") && "quotes" !in it })
        val matching = api.success(MEMORY_FRAME_GET_TOOL_NAME,
            """{"frame_ids":[$portId,$policyId],"revision":${result.getValue("revision")}}""")
        assertTrue(matching.getValue("frames").jsonArray.all { "quotes" !in it.jsonObject })
        val beforeBadInputs = provider.inputs.toList()
        for (invalid in listOf(
            """{"context":${JsonPrimitive(fragment)},"revision":${result.getValue("revision")}}""",
            """{"context":${JsonPrimitive(fragment)},"exact":{"definition_id":${port.record("definition", "id")}}}""",
            """{"context":${JsonPrimitive(fragment)},"limit":11}""", """{"context":"  "}""",
        )) assertTrue(api.call(MEMORY_FRAME_SEARCH_TOOL_NAME, invalid).getValue("isError").jsonPrimitive.boolean)
        assertEquals(beforeBadInputs, provider.inputs.toList())

        val policyAssertion = policyEvidence.record("assertion", "id")
        val retracted = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{"assertion_id":$policyAssertion,"action":"retract"}""")
        assertFalse(api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, contextInput).frameIds().contains(policyId))
        api.success(MEMORY_REVISION_UNDO_TOOL_NAME, """{"expected_revision":${retracted.getValue("revision")}}""")
        assertEquals(listOf(portId, policyId), api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, contextInput).frameIds())
    }

    @Test
    fun `Frame embedding failure leaves the quote and new records unpublished`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val quote = "Atlas uses PostgreSQL for reports."
        provider.rejectInput = { "uses: A system uses a technology." in it }
        provider.failure = tokenLimitRejection
        val result = api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, api.recordInput(atlas, postgres, quote))
        assertTrue(result.getValue("isError").jsonPrimitive.boolean)
        assertContains(result.toString(), "Frame search text is too long")
        assertEquals(3, provider.inputs.size)
        assertEquals(quote, provider.inputs.first())
        assertEquals(JsonPrimitive(2), api.page(atlas).body["revision"])
        assertTrue(api.list(atlas).isEmpty())
        assertTrue(api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"context":"Atlas reports"}""").frameIds().isEmpty())
        val quoteSearch = api.success(MEMORY_ASSERTION_SEARCH_TOOL_NAME, """{"query":"Atlas reports"}""")
        assertTrue(quoteSearch.getValue("matches").jsonArray.isEmpty())
    }

    @Test
    fun `MCP rename emits a one-time warning for more than ten Frames`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val timeout = """{"integer":700}"""
        val first = api.recordServiceFrame(atlas, """{"integer":8000}""", timeout, "Atlas listener 8000.")
        val definition = first.record("definition", "id")
        for (port in 8001..8009) {
            api.recordServiceFrame(atlas, """{"integer":$port}""", timeout, "Atlas listener $port.", definition)
        }
        val beforeRename = provider.requests.size
        val small = api.success(MEMORY_ENTITY_RENAME_TOOL_NAME, """{"entity_id":$atlas,"canonical_name":"Orion"}""")
        assertEquals(JsonPrimitive("renamed"), small["status"])
        assertNull(small["warning"])
        assertEquals(beforeRename + 1, provider.requests.size)
        assertEquals(10, provider.requests.last().size)
        assertTrue(provider.requests.last().all { "Orion" in it && "Atlas" !in it })
        api.recordServiceFrame(atlas, """{"integer":8010}""", timeout, "Another listener 8010.", definition)
        val beforeLarge = provider.requests.size
        val large = api.success(MEMORY_ENTITY_RENAME_TOOL_NAME, """{"entity_id":$atlas,"canonical_name":"Vega"}""")
        assertEquals(JsonPrimitive("renamed"), large["status"])
        assertContains(large.getValue("warning").jsonPrimitive.content, "Their embeddings were not updated")
        assertEquals(beforeLarge, provider.requests.size)
        val read = api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"context":"Vega listener settings"}""")
        assertNull(read["warning"])
        assertEquals(JsonPrimitive(true), read["index_complete"])
        assertTrue(read.getValue("frames").jsonArray.all { it.jsonObject.getValue("entity_names").jsonObject[atlas.content] == JsonPrimitive("Vega") })
        assertEquals(JsonPrimitive(0), api.success(MEMORY_FRAME_REINDEX_TOOL_NAME, "{}")["indexed"])
    }

    @Test
    fun `MCP requires a manual memory model for embedding without blocking exact reads`() = withGateway(enableManualEmbeddings = false) { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val response = api.rawCall(MEMORY_ASSERTION_SEARCH_TOOL_NAME, """{"query":"parallel writes"}""")
        assertNull(response["result"])
        assertNotNull(response["error"]?.jsonObject)
        val failure = api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, api.recordInput(atlas, postgres, "A synthetic quote."))
        assertTrue(failure.getValue("isError").jsonPrimitive.boolean)
        assertContains(failure.toString(), "Configure an enabled embedding model")
        assertEquals(JsonPrimitive(2), api.page(atlas).body["revision"])
        assertTrue(api.list(atlas).isEmpty())
        assertTrue(api.success(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"exact":{"filters":[{"value":$atlas}]}}""").frameIds().isEmpty())
        val definitions = api.success(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, """{"name":"uses"}""")
        assertEquals(JsonArray(emptyList()), definitions["definitions"])
        assertTrue(api.call(MEMORY_FRAME_SEARCH_TOOL_NAME, """{"context":"Atlas reports"}""").getValue("isError").jsonPrimitive.boolean)
        assertTrue(api.call(MEMORY_FRAME_DEFINITION_SEARCH_TOOL_NAME, """{"context":"A tool used by a system"}""").getValue("isError").jsonPrimitive.boolean)
        assertTrue(context.getBean(SearchFixtureEmbeddingProvider::class.java).inputs.isEmpty())
    }

    @Test
    fun `MCP Assertion search sees the quote immediately on its publication revision`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val quote = longQuoteEndingWith("Atlas uses PostgreSQL for parallel writes.")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val recorded = api.recordSource(atlas, postgres, quote)
        val published = provider.inputs.toList()
        assertEquals(3, published.size)
        assertEquals(quote, published.first())
        assertContains(published[1], "PostgreSQL")
        assertContains(published[2], "Definition: uses:")
        val result = api.success(MEMORY_ASSERTION_SEARCH_TOOL_NAME, """{"query":"parallel writes"}""")
        assertEquals(recorded["revision"], result["revision"])
        assertEquals(JsonPrimitive(true), result["index_complete"])
        assertEquals(listOf(recorded.getValue("evidence")), result.getValue("matches").jsonArray.toList())
        val missingProject = api.rawCall(MEMORY_ASSERTION_SEARCH_TOOL_NAME,
            """{"query":"parallel writes"}""", includeProjectContext = false)
        assertTrue(missingProject["error"] != null ||
            missingProject["result"]?.jsonObject?.get("isError")?.jsonPrimitive?.boolean == true)
        assertEquals(published + "parallel writes", provider.inputs.toList())
    }

    @Test
    fun `MCP embedding failure publishes no Assertion or correction and does not block withdrawal`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val original = longQuoteEndingWith("Atlas uses PostgreSQL for reporting.")
        provider.failure = tokenLimitRejection
        val initialFailure = api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, api.recordInput(atlas, postgres, original))
        assertTrue(initialFailure.getValue("isError").jsonPrimitive.boolean)
        assertQuoteLengthAdvice(initialFailure)
        assertEquals(JsonPrimitive(2), api.page(atlas).body["revision"])
        assertTrue(api.list(atlas).isEmpty())
        assertEquals(listOf(original), provider.inputs.toList(), "The failed operation must not enqueue a retry")

        provider.failure = null
        val recorded = api.recordSource(atlas, postgres, original)
        val evidence = recorded.getValue("evidence").jsonObject
        val id = evidence.record("assertion", "id")
        val frameId = evidence.record("frame", "id")
        provider.failure = AiCallFailure(AiCallFailure.Kind.HTTP_ERROR, AiCallFailure.Outcome.UNKNOWN,
            attempts = 1, httpStatus = 503)
        val newQuote = longQuoteEndingWith("Atlas uses PostgreSQL for imports.")
        val replacement = api.recordInput(atlas, postgres, newQuote, frameId)
        val rejected = api.call(MEMORY_ASSERTION_CHANGE_TOOL_NAME,
            """{"assertion_id":$id,"action":"revise","replacement":$replacement}""")
        assertTrue(rejected.getValue("isError").jsonPrimitive.boolean)
        assertContains(rejected.toString(), "AI endpoint returned an HTTP error")
        assertFalse(rejected.toString().contains("shorter exact excerpt"))
        assertEquals(newQuote, provider.inputs.last())
        assertEquals(recorded["revision"], api.page(atlas).body["revision"])
        assertEquals(listOf(evidence), api.list(atlas))

        val callsBeforeWithdrawal = provider.inputs.toList()
        val retracted = api.success(MEMORY_ASSERTION_CHANGE_TOOL_NAME, """{"assertion_id":$id,"action":"retract"}""")
        assertEquals(callsBeforeWithdrawal, provider.inputs.toList())
        val undo = """{"expected_revision":${retracted.getValue("revision")}}"""
        provider.failure = tokenLimitRejection
        assertQuoteLengthAdvice(api.call(MEMORY_REVISION_UNDO_TOOL_NAME, undo))
        assertEquals(original, provider.inputs.last())
        assertEquals(retracted["revision"], api.page(atlas).body["revision"])
        assertTrue(api.list(atlas).isEmpty())
        provider.failure = null
        val restored = api.success(MEMORY_REVISION_UNDO_TOOL_NAME, undo)
        assertEquals(original, provider.inputs.takeLast(2).first())
        assertContains(provider.inputs.last(), "uses: A system uses a technology.")
        val result = api.success(MEMORY_ASSERTION_SEARCH_TOOL_NAME, """{"query":"reporting"}""")
        assertEquals(restored["revision"], result["revision"])
        assertEquals(JsonPrimitive(true), result["index_complete"])
        assertEquals(listOf(evidence), result.getValue("matches").jsonArray.toList())
    }

    @Test
    fun `MCP exposes quote length advice without publishing when a Worker rejects the embedding`() = withGateway(
        enableWorkerEnrollment = true,
    ) { api, context, owner ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val quote = longQuoteEndingWith("Atlas uses PostgreSQL for reporting.")
        val received = CompletableDeferred<AiEmbeddingRequest>()
        val handler = object : AiRequestResponseExecutionHandler by Mockito.mock(AiRequestResponseExecutionHandler::class.java) {
            override suspend fun embed(runtime: ResolvedAiRuntime, request: AiEmbeddingRequest): AiEmbeddingResponse {
                check(runtime.connection.executionTarget is AiExecutionTarget.Worker)
                check(received.complete(request)) { "Expected one Worker embedding request" }
                throw AiCallException(tokenLimitRejection)
            }
        }
        withEmbeddingWorker(context, owner, handler) { workerId ->
            val configuration = context.getBean(AiConfigurationService::class.java)
            val baseline = configuration.snapshot
            val selection = assertNotNull(baseline.catalog.runtimeSelectionFor(AiRuntimeAssignment.Purpose.MANUAL_MEMORY_EMBEDDINGS))
            val runtime = assertNotNull(baseline.resolveRuntimeIfAvailable(selection))
            val connection = assertIs<AiConnection.OpenAiApi>(runtime.connection).copy(executionTarget = AiExecutionTarget.Worker(workerId.value))
            configuration.replaceCatalog(baseline.catalog.copy(connections = baseline.catalog.connections.map {
                if (it.id == connection.id) connection else it
            }), baseline.revision)

            val response = api.call(MEMORY_ASSERTION_RECORD_TOOL_NAME, api.recordInput(atlas, postgres, quote))
            assertTrue(received.isCompleted, "The embedding did not reach the Worker: $response")
            val request = received.await()
            assertEquals(listOf(quote), request.inputs)
            assertFalse(request.useCache)
            assertTrue(context.getBean(SearchFixtureEmbeddingProvider::class.java).inputs.isEmpty())
            assertQuoteLengthAdvice(response)
            assertEquals(JsonPrimitive(2), api.page(atlas).body["revision"])
            assertTrue(api.list(atlas).isEmpty())
        }
    }

    @Test
    fun `MCP explicitly reindexes one project when its embedding model changes`() = withGateway { api, context, _ ->
        val atlas = api.createEntity("Atlas")
        val postgres = api.createEntity("PostgreSQL")
        val quote = longQuoteEndingWith("Atlas uses PostgreSQL for reports.")
        val recorded = api.recordSource(atlas, postgres, quote)
        val provider = context.getBean(SearchFixtureEmbeddingProvider::class.java)
        val published = provider.inputs.toList()
        assertEquals(3, published.size)
        assertEquals(quote, published.first())
        val configuration = context.getBean(AiConfigurationService::class.java)
        val baseline = configuration.snapshot
        val replacement = baseline.catalog.modelConfigurations.single { it.providerModelId == "text-embedding-3-small" }
        val newModel = baseline.catalog.copy(runtimeAssignments = baseline.catalog.runtimeAssignments.map {
            if (it.purpose == AiRuntimeAssignment.Purpose.MANUAL_MEMORY_EMBEDDINGS) {
                it.copy(selection = it.selection.copy(modelConfigurationId = replacement.id))
            } else it
        })
        configuration.replaceCatalog(newModel, baseline.revision)

        val query = """{"query":"reports"}"""
        val before = api.success(MEMORY_ASSERTION_SEARCH_TOOL_NAME, query)
        assertEquals(JsonPrimitive(false), before["index_complete"])
        assertTrue(before.getValue("matches").jsonArray.isEmpty())

        provider.failure = tokenLimitRejection
        assertQuoteLengthAdvice(api.call(MEMORY_ASSERTION_REINDEX_TOOL_NAME, "{}"))
        assertEquals(quote, provider.inputs.last())
        provider.failure = null
        configuration.replaceCatalog(baseline.catalog, configuration.snapshot.revision)
        val unchanged = api.success(MEMORY_ASSERTION_SEARCH_TOOL_NAME, query)
        assertEquals(JsonPrimitive(true), unchanged["index_complete"])
        assertEquals(recorded["revision"], unchanged["revision"])
        assertEquals(listOf(recorded.getValue("evidence")), unchanged.getValue("matches").jsonArray.toList())
        configuration.replaceCatalog(newModel, configuration.snapshot.revision)

        val rebuilt = api.success(MEMORY_ASSERTION_REINDEX_TOOL_NAME, "{}")
        assertEquals(JsonPrimitive(1), rebuilt["indexed"])
        assertEquals(JsonPrimitive(true), rebuilt["index_complete"])
        val after = api.success(MEMORY_ASSERTION_SEARCH_TOOL_NAME, query)
        assertEquals(recorded["revision"], after["revision"])
        assertEquals(listOf(recorded.getValue("evidence")), after.getValue("matches").jsonArray.toList())
        assertEquals(published + listOf("reports", quote, "reports", quote, "reports"), provider.inputs.toList())
        val complete = api.success(MEMORY_ASSERTION_REINDEX_TOOL_NAME, "{}")
        assertEquals(JsonPrimitive(0), complete["indexed"])
        assertEquals(JsonPrimitive(true), complete["index_complete"])
        assertEquals(8, provider.inputs.size)
    }

    private fun withEmbeddingWorker(
        context: ConfigurableApplicationContext,
        owner: User.Id,
        handler: AiRequestResponseExecutionHandler,
        block: suspend (ConversationRuntimeWorkerId) -> Unit,
    ) = testApplication {
        val enrollment = context.getBean(WorkerEnrollmentService::class.java)
        val bootstrap = enrollment.consume(enrollment.create(owner).token, "semantic-memory-worker")
        val workerId = ConversationRuntimeWorkerId(bootstrap.workerId)
        val identity = ConversationRuntimeWorkerIdentity(workerId, ConversationRuntimeWorkerSessionId("semantic-memory-session"))
        val capabilities = setOf(ConversationRuntimeCapability.AI_REQUEST_RESPONSE)
        val now = Clock.System.now()
        val registration = ConversationRuntimeWorkerRegistration(
            identity, capabilities, tools = emptyList(),
            environmentProfile = WorkerEnvironmentProfile(
                observedAt = now,
                operatingSystem = WorkerOperatingSystem(WorkerOperatingSystem.Family.LINUX, "Linux", "test"),
                architecture = "x86_64",
                nativeShell = WorkerNativeShell(WorkerNativeShell.Kind.POSIX_SH, "/bin/sh"),
                timezoneId = "UTC", localeTag = "en-US", logicalProcessorCount = 1,
                totalMemoryBytes = null, availableExecutables = emptyList(),
            ),
            version = "test", startedAt = now, lastHeartbeatAt = now,
        )
        val auth = context.getBean(WorkerGatewayAuthenticationService::class.java)
        val gateway = context.getBean(WorkerGatewayService::class.java)
        val workers = context.getBean(ConversationRuntimeWorkerRegistry::class.java)
        application {
            install(ServerWebSockets)
            routing {
                webSocket("/worker/ws") {
                    gateway.handle(KtorPeerSocket(this), checkNotNull(auth.authenticate(call.request.headers[HttpHeaders.Authorization])))
                }
            }
        }
        val client = createClient { install(ClientWebSockets) }
        val worker = WorkerGatewayRuntime(
            transport = KtorWorkerGatewayTransport(client, "/worker/ws", bootstrap.gatewayCredential),
            journal = SnapshotWorkerRequestJournal(object : WorkerRequestSnapshotStore {
                private var snapshot: String? = null
                override suspend fun read(): String? = snapshot
                override suspend fun write(snapshot: String) { this.snapshot = snapshot }
            }),
            registration = { registration },
            outbound = WorkerGatewayOutbound(capabilities),
            handler = WorkerRequestHandler { request ->
                check(request.operation == WorkerGatewayOperation.AI_REQUEST_RESPONSE)
                val payload = AiRequestResponseGatewayCodec.execute(request.payload, handler, workerId)
                WorkerGatewayMessage.Response(request.id, WorkerGatewayMessage.Response.Status.SUCCEEDED, payload)
            },
            prepare = { WorkerGatewayMessage.Ready(emptyList()) },
            updateCatalog = {},
            onFailure = { error, _ -> throw error },
        )
        coroutineScope {
            val job = launch { worker.run() }
            try {
                withTimeout(5_000) { while (workers.find(workerId)?.identity != identity) delay(10) }
                block(workerId)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    private val tokenLimitRejection = AiCallFailure(AiCallFailure.Kind.INPUT_TOKEN_LIMIT, AiCallFailure.Outcome.REJECTED,
        attempts = 1, httpStatus = 400)

    private fun longQuoteEndingWith(fact: String): String = "界".repeat(3_000) + " " + fact

    private fun assertQuoteLengthAdvice(result: JsonObject) {
        assertTrue(result.getValue("isError").jsonPrimitive.boolean)
        assertContains(result.toString(), "too long for the selected embedding model")
        assertContains(result.toString(), "shorter exact excerpt that preserves the key fact and important qualifications")
    }

    private fun withFixtureEmbeddings(catalog: AiCatalog, enableManualEmbeddings: Boolean): AiCatalog {
        val enabled = ServerTestHarness.openAiSubscriptionCatalog(catalog, "gpt-5.5")
        val selection = requireNotNull(enabled.runtimeSelectionFor(AiRuntimeAssignment.Purpose.MEMORY_EMBEDDINGS))
        val assignment = AiRuntimeAssignment(AiRuntimeAssignment.Purpose.MANUAL_MEMORY_EMBEDDINGS, selection)
        return enabled.copy(
            connections = enabled.connections.map { connection ->
                if (connection is AiConnection.OpenAiApi) connection.copy(baseUrl = "http://127.0.0.1:1") else connection
            },
            runtimeAssignments = if (enableManualEmbeddings) enabled.runtimeAssignments + assignment else enabled.runtimeAssignments,
        )
    }

    @TestConfiguration(proxyBeanMethods = false)
    class AssertionSearchTestConfiguration {
        @Bean
        @Primary
        fun searchFixtureEmbeddingProvider(): SearchFixtureEmbeddingProvider = SearchFixtureEmbeddingProvider()
    }

    class SearchFixtureEmbeddingProvider : DirectAiEmbeddingProvider {
        val requests = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val inputs: List<String> get() = requests.flatten()
        @Volatile var failure: AiCallFailure? = null
        @Volatile var rejectInput: (String) -> Boolean = { true }
        @Volatile var featuresFor: (String) -> List<Float> = { listOf(1f) }

        override suspend fun embed(runtime: ResolvedAiRuntime, request: AiEmbeddingRequest): AiEmbeddingResponse {
            assertFalse(request.useCache)
            requests += request.inputs
            failure?.takeIf { request.inputs.any(rejectInput) }?.let { throw AiCallException(it) }
            val configuration = runtime.modelConfiguration
            val dimensions = configuration.resolveEmbeddingDimensions(runtime.modelSpec)
            return AiEmbeddingResponse(configuration.providerModelId, dimensions, request.inputs.mapIndexed { index, input ->
                val features = featuresFor(input)
                AiEmbeddingVector(index, List(dimensions) { features.getOrElse(it) { 0f } })
            })
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class UnusedNamedSecretStore {
        @Bean
        @Primary
        fun unusedNamedSecretRepository(): NamedSecretRepository = Mockito.mock(NamedSecretRepository::class.java)
    }

    private fun withGateway(
        additionalSources: List<Class<*>> = emptyList(),
        enableManualEmbeddings: Boolean = true,
        enableWorkerEnrollment: Boolean = false,
        block: suspend (Caller, ConfigurableApplicationContext, User.Id) -> Unit,
    ) = runBlocking<Unit> {
        val url = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_URL"))
        val username = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_USER"))
        val password = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_PASSWORD"))
        val schema = "semantic_mcp_${UUID.randomUUID().toString().replace("-", "")}"
        try {
            ServerTestHarness(settings = Settings(), subscriptionSession = null, aiCatalogTransform = { it },
                additionalSources = listOf(AssertionSearchTestConfiguration::class.java) + additionalSources,
                systemProperties = mapOf(
                "gromozeka.postgres.jdbc-url" to url, "gromozeka.postgres.username" to username,
                "gromozeka.postgres.password" to password, "gromozeka.postgres.schema" to schema,
                "gromozeka.llm.cassette.mode" to "off",
                "gromozeka.worker-enrollment.enabled" to enableWorkerEnrollment.toString(),
            )).use { harness ->
                val context = harness.context
                val configuration = context.getBean(AiConfigurationService::class.java)
                val baseline = configuration.snapshot
                val catalog = withFixtureEmbeddings(baseline.catalog, enableManualEmbeddings)
                configuration.replaceCatalog(catalog, baseline.revision)
                val authentication = context.getBean(AuthenticationService::class.java)
                val session = authentication.createFirstUser(
                    assertNotNull(context.getBean(FirstUserBootstrapToken::class.java).currentToken()),
                    "semantic-owner", "Semantic memory test owner", "synthetic-test-password".toCharArray(), "semantic-mcp-test",
                )
                val projects = context.getBean(ProjectAccessService::class.java)
                val project = projects.create(session.user.id, "Atlas")
                SpringHttpTestFixture(GromozekaStatelessMcpHttp(context.getBean(GromozekaMcpServerFactory::class.java)),
                    authentication = authentication).use { http ->
                    block(Caller(http, session.token, project.id), context, session.user.id)
                }
            }
        } finally {
            DriverManager.getConnection(url, username, password).use { connection ->
                connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS $schema CASCADE") }
            }
        }
    }

    private class Caller(val http: SpringHttpTestFixture, val token: String, val project: Project.Id) {
        suspend fun call(name: String, input: String, includeProjectContext: Boolean = true): JsonObject =
            rawCall(name, input, includeProjectContext).getValue("result").jsonObject

        suspend fun rawCall(name: String, input: String, includeProjectContext: Boolean = true): JsonObject {
            val response = http.perform(post("/mcp").secureTestRequest(token).contentType("application/json")
                .header("Accept", "application/json, text/event-stream").header("MCP-Protocol-Version", "2025-06-18")
                .content(buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                    putJsonObject("params") {
                        put("name", name)
                        putJsonObject("arguments") {
                            Json.parseToJsonElement(input).jsonObject.forEach { (key, value) -> put(key, value) }
                            if (includeProjectContext) putJsonObject("_grz") { put("project_id", project.value) }
                        }
                    }
                }.toString()))
            assertEquals(200, response.status, response.contentAsString)
            return Json.parseToJsonElement(response.contentAsString).jsonObject
        }

        suspend fun success(name: String, input: String): JsonObject {
            val result = call(name, input)
            assertFalse(result.getValue("isError").jsonPrimitive.boolean, result.toString())
            return result.getValue("structuredContent").jsonObject
        }

        suspend fun expectDuplicate(name: String, input: String, kind: String, existingId: JsonPrimitive, head: JsonPrimitive) {
            val expected = buildJsonObject {
                put("status", "duplicate")
                put("record_type", kind)
                put("existing_id", existingId)
                put("revision", head)
            }
            assertEquals(expected, success(name, input))
        }

        suspend fun createEntity(name: String) = success(MEMORY_ENTITY_CREATE_TOOL_NAME,
            buildJsonObject { put("canonical_name", name) }.toString()).record("entity", "id")

        suspend fun recordSource(atlas: JsonPrimitive, postgres: JsonPrimitive, quote: String, frameId: JsonPrimitive? = null) =
            success(MEMORY_ASSERTION_RECORD_TOOL_NAME, recordInput(atlas, postgres, quote, frameId))

        fun recordInput(atlas: JsonPrimitive, postgres: JsonPrimitive, quote: String, frameId: JsonPrimitive? = null) =
            buildJsonObject {
                putJsonObject("source") { put("content", quote) }
                putJsonObject("anchor") { put("quote", quote) }
                putJsonObject("frame") {
                    if (frameId != null) put("id", frameId) else {
                        putJsonObject("definition") {
                            put("name", "uses")
                            put("description", "A system uses a technology.")
                            putJsonObject("roles") { put("user", "The user."); put("tool", "The technology.") }
                        }
                        putJsonObject("role_values") {
                            put("user", JsonArray(listOf(atlas))); put("tool", JsonArray(listOf(postgres)))
                        }
                    }
                }
            }.toString()

        suspend fun recordServiceFrame(entity: JsonPrimitive, port: String, timeout: String, quote: String, definitionId: JsonPrimitive? = null): JsonObject {
            val recorded = success(MEMORY_ASSERTION_RECORD_TOOL_NAME, buildJsonObject {
                putJsonObject("source") { put("content", "Fixture prefix: $quote") }
                putJsonObject("anchor") { put("quote", quote) }
                putJsonObject("frame") {
                    putJsonObject("definition") {
                        if (definitionId != null) put("id", definitionId) else {
                            put("name", "service_settings")
                            put("description", "Settings for a service.")
                            putJsonObject("roles") { put("port", "Network port."); put("timeout", "Timeout in milliseconds."); put("service", "Service using these settings.") }
                        }
                    }
                    putJsonObject("role_values") {
                        put("service", JsonArray(listOf(entity)))
                        put("port", JsonArray(listOf(Json.parseToJsonElement(port))))
                        put("timeout", JsonArray(listOf(Json.parseToJsonElement(timeout))))
                    }
                }
            }.toString())
            return recorded.getValue("evidence").jsonObject
        }

        suspend fun addFrameQuote(frameId: JsonPrimitive, quote: String) = success(MEMORY_ASSERTION_RECORD_TOOL_NAME, buildJsonObject {
            putJsonObject("source") { put("content", "Fixture prefix: $quote") }
            putJsonObject("anchor") { put("quote", quote) }
            putJsonObject("frame") { put("id", frameId) }
        }.toString())

        suspend fun list(entityId: JsonPrimitive, revision: Long? = null) = success(MEMORY_ASSERTION_LIST_TOOL_NAME,
            listInput(entityId, revision = revision)).getValue("assertions").jsonArray.toList()

        suspend fun page(entityId: JsonPrimitive, cursor: JsonObject? = null): Page {
            val response = call(MEMORY_ASSERTION_LIST_TOOL_NAME, listInput(entityId, cursor = cursor))
            assertFalse(response.getValue("isError").jsonPrimitive.boolean, response.toString())
            return Page(response.getValue("structuredContent").jsonObject,
                response.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)
        }

        fun listInput(entityId: JsonPrimitive, revision: Long? = null, cursor: JsonObject? = null) = buildJsonObject {
            put("entity_id", entityId)
            revision?.let { put("revision", it) }
            cursor?.let { put("cursor", it) }
        }.toString()
    }

    private data class Page(val body: JsonObject, val text: String)
}

private fun JsonObject.frameIds() = getValue("frames").jsonArray.map { it.jsonObject.getValue("frame_id").jsonPrimitive }

private fun JsonObject.record(key: String, field: String) = getValue(key).jsonObject.getValue(field).jsonPrimitive

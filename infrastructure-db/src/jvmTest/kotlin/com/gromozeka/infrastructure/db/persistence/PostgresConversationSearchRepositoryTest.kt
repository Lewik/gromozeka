package com.gromozeka.infrastructure.db.persistence

import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.UserIdentity
import kotlinx.serialization.json.Json
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import com.gromozeka.domain.model.ConversationSearchHit
import com.gromozeka.domain.model.ConversationSearchRequest
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import kotlinx.coroutines.runBlocking
import org.postgresql.ds.PGSimpleDataSource
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PostgresConversationSearchRepositoryTest {
    @Test
    fun `fresh database migrations preserve searchable tool content beyond its message preview`() = runBlocking {
        if (System.getenv("GROMOZEKA_POSTGRES_RUNTIME_TEST") != "true") return@runBlocking
        val schema = "artifact_search_${UUID.randomUUID().toString().replace("-", "")}"
        val source = dataSource("$schema,public")
        try {
            Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration/postgres").load().migrate()
            Database.connect(source)
            val now = kotlin.time.Instant.parse("2026-12-02T12:00:00.123456Z")
            val owner = ExposedIdentityRepository().observeTelegramIdentity(UserIdentity.Telegram(123, "Owner"), now)
            val project = ExposedProjectRepository().save(Project(Project.Id("p"), "Project", createdAt = now, lastUsedAt = now))
            val conversation = ExposedConversationRepository().create(Conversation(
                Conversation.Id("c"), project.id, setOf(Conversation.Participant.User(owner.id)),
                currentThread = Conversation.Thread.Id("t"), createdAt = now, updatedAt = now,
            ))
            ExposedThreadRepository().save(Conversation.Thread(conversation.currentThread, conversation.id, createdAt = now, updatedAt = now))
            val fullText = "x".repeat(70_000) + " searchable-after-preview"
            val artifacts = ExposedArtifactRepository()
            val artifact = artifacts.save(Artifact(
                Artifact.Id("output"), project.id, conversation.id, owner.id, "stdout.bin", "application/octet-stream",
                fullText.length.toLong(), Artifact.ContentSource.Managed("a".repeat(64)), Artifact.Purpose.TOOL_OUTPUT,
                Artifact.State.COMMITTED, now, now,
            ), fullText)
            val image = artifacts.save(Artifact(
                id = Artifact.Id("image"),
                projectId = project.id,
                conversationId = conversation.id,
                createdByUserId = owner.id,
                fileName = "screenshot.png",
                mediaType = "image/png",
                sizeBytes = 123,
                source = Artifact.ContentSource.Managed("b".repeat(64)),
                purpose = Artifact.Purpose.USER_SCREENSHOT,
                state = Artifact.State.COMMITTED,
                createdAt = now,
                committedAt = now,
                imageDimensions = Conversation.Message.ImageDimensions(1920, 1080),
            ), null)
            assertEquals(image, artifacts.findById(image.id))
            val message = Conversation.Message(
                Conversation.Message.Id("m"), conversation.id, role = Conversation.Message.Role.USER,
                content = listOf(Conversation.Message.ContentItem.ToolResult(
                    Conversation.Message.ContentItem.ToolCall.Id("call"), "grz_execute_command",
                    result = listOf(
                        Conversation.Message.ContentItem.ToolResult.Data.Text("bounded preview"),
                        Conversation.Message.ContentItem.ToolResult.Data.ArtifactData(artifact.reference()),
                    ),
                )), createdAt = now,
            )
            val messages = ExposedMessageRepository(Json)
            messages.save(message)
            ExposedThreadMessageRepository(Json).add(conversation.currentThread, message.id, 0)
            assertEquals(listOf(message.id), ExposedThreadMessageRepository(Json).readArchiveForTest(conversation.currentThread).map { it.id })
            val search = PostgresConversationSearchRepository(source)
            val found = search.search(ConversationSearchRequest("searchable-after-preview", includeMetadataMatches = false), setOf(project.id), owner.id)
            assertEquals(listOf(message.id), found.hits.mapNotNull { it.messageId })
            for (query in listOf("searchable-after-preview", "bounded preview")) {
                assertTrue(search.search(ConversationSearchRequest(query, includeMetadataMatches = false,
                    roles = setOf(Conversation.Message.Role.USER)), setOf(project.id), owner.id, includeToolResults = false).hits.isEmpty())
            }
            val mixed = message.copy(id = Conversation.Message.Id("mixed"), content =
                listOf(Conversation.Message.ContentItem.UserMessage("Visible human phrase")) + message.content)
            messages.save(mixed)
            ExposedThreadMessageRepository(Json).add(conversation.currentThread, mixed.id, 1)
            assertEquals(listOf(mixed.id), search.search(ConversationSearchRequest("Visible human phrase", includeMetadataMatches = false),
                setOf(project.id), owner.id, includeToolResults = false).hits.mapNotNull { it.messageId })
            assertTrue(search.search(ConversationSearchRequest("searchable-after-preview", includeMetadataMatches = false),
                setOf(project.id), owner.id, includeToolResults = false).hits.isEmpty())
            assertEquals(message, messages.findById(message.id))
            assertTrue(search.search(ConversationSearchRequest("searchable-after-preview"), emptySet(), owner.id).hits.isEmpty())
        } finally {
            source.connection.use { it.createStatement().use { statement -> statement.execute("DROP SCHEMA IF EXISTS $schema CASCADE") } }
        }
    }

    @Test
    fun `search respects branches access pagination metadata and literal wildcards`() = runBlocking {
        if (System.getenv("GROMOZEKA_POSTGRES_RUNTIME_TEST") != "true") return@runBlocking

        val schema = "conversation_search_test_${UUID.randomUUID().toString().replace("-", "")}"
        val adminDataSource = dataSource()
        adminDataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public")
                statement.execute("CREATE SCHEMA $schema")
            }
        }

        try {
            val repositoryDataSource = dataSource("$schema,public")
            createBaselineSchema(repositoryDataSource)
            seed(repositoryDataSource)
            applySearchMigration(repositoryDataSource)
            val repository = PostgresConversationSearchRepository(repositoryDataSource)
            val readableProjects = setOf(Project.Id("project-1"))
            val participantUserId = User.Id("user-1")

            val firstPage = repository.search(
                ConversationSearchRequest(
                    query = "needle",
                    includeMetadataMatches = false,
                    limit = 1,
                ),
                readableProjects,
                participantUserId,
            )
            assertEquals(listOf("message-assistant"), firstPage.hits.mapNotNull { it.messageId?.value })
            val cursor = assertNotNull(firstPage.nextCursor)

            val secondPage = repository.search(
                ConversationSearchRequest(
                    query = "needle",
                    includeMetadataMatches = false,
                    limit = 1,
                    cursor = cursor,
                ),
                readableProjects,
                participantUserId,
            )
            assertEquals(listOf("message-current"), secondPage.hits.mapNotNull { it.messageId?.value })
            assertEquals(null, secondPage.nextCursor)

            val allBranches = repository.search(
                ConversationSearchRequest(
                    query = "needle",
                    includeMetadataMatches = false,
                    threadScope = ConversationSearchRequest.ThreadScope.ALL,
                ),
                readableProjects,
                participantUserId,
            )
            assertEquals(
                listOf("message-assistant", "message-current", "message-old"),
                allBranches.hits.mapNotNull { it.messageId?.value },
            )

            val literalWildcard = repository.search(
                ConversationSearchRequest(
                    query = "100%_done",
                    includeMetadataMatches = false,
                ),
                readableProjects,
                participantUserId,
            )
            assertEquals(listOf("message-literal"), literalWildcard.hits.mapNotNull { it.messageId?.value })

            val metadata = repository.search(
                ConversationSearchRequest(query = "Project One"),
                readableProjects,
                participantUserId,
            )
            assertTrue(metadata.hits.any { it.matchKind == ConversationSearchHit.MatchKind.PROJECT })

            val inaccessible = repository.search(
                ConversationSearchRequest(
                    query = "private needle",
                    includeMetadataMatches = false,
                ),
                readableProjects,
                participantUserId,
            )
            assertTrue(inaccessible.hits.isEmpty())

            val toolJson = """{"content":[{"toolUseId":"call","result":[{"content":"binary-search\u0000needle"}]}]}"""
            repositoryDataSource.connection.use { connection ->
                connection.prepareStatement("UPDATE messages SET message_json = ? WHERE id = 'message-literal'").use {
                    it.setString(1, toolJson)
                    it.executeUpdate()
                }
            }
            val migrations = org.flywaydb.core.Flyway.configure()
                .dataSource(repositoryDataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration/postgres")
                .baselineOnMigrate(true).baselineVersion("60").target("61").load()
            assertEquals(1, migrations.migrate().migrationsExecuted)
            val toolMatches = repository.search(
                ConversationSearchRequest(query = "binary-search", includeMetadataMatches = false),
                readableProjects, participantUserId,
            )
            assertEquals(listOf("message-literal"), toolMatches.hits.mapNotNull { it.messageId?.value })
            repositoryDataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT message_json FROM messages WHERE id = 'message-literal'").use {
                        assertTrue(it.next())
                        assertEquals(toolJson, it.getString(1))
                    }
                }
            }
        } finally {
            adminDataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP SCHEMA $schema CASCADE")
                }
            }
        }
    }

    @Test
    fun `message-only migration backfills legacy mixed messages without indexing tool JSON or visual snapshots`() = runBlocking {
        org.junit.Assume.assumeTrue(System.getenv("GROMOZEKA_POSTGRES_RUNTIME_TEST") == "true")
        val schema = "message_text_${UUID.randomUUID().toString().replace("-", "")}"
        val source = dataSource("$schema,public")
        source.connection.use { it.createStatement().use { s ->
            s.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public")
            s.execute("CREATE SCHEMA $schema")
        } }
        try {
            createBaselineSchema(source)
            seed(source)
            applySearchMigration(source)
            val originals = mapOf(
                "message-current" to """{"content":[{"type":"Message","text":"human-only\u0000needle"},{"type":"ToolResult","result":[{"content":"possibly_truncated"}]}]}""",
                "message-literal" to """{"content":[{"type":"ToolResult","result":[{"content":"possibly_truncated"}]}]}""",
                "message-similar" to """{"content":[{"type":"visual_interaction","visualTitle":"Панель","buttonLabel":"Запустить","snapshot":{"data":{"hidden":"possibly_truncated"}}}]}""",
            )
            source.connection.use { c ->
                c.prepareStatement("UPDATE messages SET message_json = ?, search_text = 'possibly_truncated' WHERE id = ?").use { s ->
                    originals.forEach { (id, json) -> s.setString(1, json); s.setString(2, id); s.executeUpdate() }
                }
            }
            val migration = Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration/postgres").baselineOnMigrate(true).baselineVersion("81").target("82").load()
            assertEquals(1, migration.migrate().migrationsExecuted)
            val repository = PostgresConversationSearchRepository(source)
            val projects = setOf(Project.Id("project-1"))
            val user = User.Id("user-1")
            fun request(query: String) = ConversationSearchRequest(query, includeMetadataMatches = false)
            assertTrue(repository.search(request("possibly_truncated"), projects, user, includeToolResults = false).hits.isEmpty())
            assertEquals(3, repository.search(request("possibly_truncated"), projects, user).hits.size)
            assertEquals(listOf("message-current"), repository.search(request("human-only"), projects, user,
                includeToolResults = false).hits.map { it.messageId!!.value })
            assertEquals(listOf("message-assistant"), repository.search(request("needle assistant"), projects, user,
                includeToolResults = false).hits.map { it.messageId!!.value })
            assertEquals(listOf("message-similar"), repository.search(request("Панель → Запустить"), projects, user,
                includeToolResults = false).hits.map { it.messageId!!.value })
            source.connection.use { c ->
                c.createStatement().use { s -> s.executeQuery("SELECT id, message_json, message_text FROM messages").use { rows ->
                    while (rows.next()) {
                        originals[rows.getString(1)]?.let { assertEquals(it, rows.getString(2)) }
                        if (rows.getString(1) == "message-current") assertEquals("human-only\\u0000needle", rows.getString(3))
                    }
                } }
            }
        } finally {
            source.connection.use { it.createStatement().use { s -> s.execute("DROP SCHEMA $schema CASCADE") } }
        }
    }

    private fun dataSource(schema: String? = null): PGSimpleDataSource =
        PGSimpleDataSource().apply {
            setURL(System.getenv("GROMOZEKA_POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/gromozeka")
            user = System.getenv("GROMOZEKA_POSTGRES_USER") ?: "gromozeka"
            password = System.getenv("GROMOZEKA_POSTGRES_PASSWORD") ?: "gromozeka"
            currentSchema = schema
        }

    private fun createBaselineSchema(dataSource: DataSource) {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                        CREATE TABLE projects (
                            id TEXT PRIMARY KEY,
                            name TEXT NOT NULL,
                            description TEXT NULL,
                            created_at TIMESTAMPTZ NOT NULL,
                            last_used_at TIMESTAMPTZ NOT NULL
                        )
                    """.trimIndent()
                )
                statement.execute(
                    """
                        CREATE TABLE conversations (
                            id TEXT PRIMARY KEY,
                            project_id TEXT NOT NULL,
                            agent_definition_id TEXT NOT NULL,
                            display_name TEXT NOT NULL,
                            current_thread_id TEXT NOT NULL,
                            created_at TIMESTAMPTZ NOT NULL,
                            updated_at TIMESTAMPTZ NOT NULL
                        )
                    """.trimIndent()
                )
                statement.execute(
                    """
                        CREATE TABLE threads (
                            id TEXT PRIMARY KEY,
                            conversation_id TEXT NOT NULL,
                            created_at TIMESTAMPTZ NOT NULL,
                            updated_at TIMESTAMPTZ NOT NULL
                        )
                    """.trimIndent()
                )
                statement.execute(
                    """
                        CREATE TABLE messages (
                            id TEXT PRIMARY KEY,
                            conversation_id TEXT NOT NULL,
                            role TEXT NOT NULL,
                            created_at TIMESTAMPTZ NOT NULL,
                            message_json TEXT NOT NULL
                        )
                    """.trimIndent()
                )
                statement.execute(
                    """
                        CREATE TABLE thread_messages (
                            thread_id TEXT NOT NULL,
                            message_id TEXT NOT NULL,
                            position INTEGER NOT NULL,
                            PRIMARY KEY (thread_id, message_id)
                        )
                    """.trimIndent()
                )
                statement.execute(
                    """
                        CREATE TABLE conversation_user_participants (
                            conversation_id TEXT NOT NULL,
                            user_id TEXT NOT NULL,
                            PRIMARY KEY (conversation_id, user_id)
                        )
                    """.trimIndent()
                )
                statement.execute(
                    """
                        CREATE TABLE conversation_agent_participants (
                            conversation_id TEXT NOT NULL,
                            agent_definition_id TEXT NOT NULL,
                            PRIMARY KEY (conversation_id, agent_definition_id)
                        )
                    """.trimIndent()
                )
            }
        }
    }

    private fun seed(dataSource: DataSource) {
        dataSource.connection.use { connection ->
            connection.insertProject("project-1", "Project One")
            connection.insertProject("project-2", "Private Project")
            connection.insertConversation("conversation-1", "project-1", "thread-current", "Conversation One")
            connection.insertConversation("conversation-2", "project-2", "thread-private", "Private Conversation")
            connection.insertConversation("conversation-3", "project-1", "thread-non-participant", "Other Conversation")
            connection.insertParticipant("conversation-1", "user-1")
            connection.insertParticipant("conversation-2", "user-1")
            connection.insertParticipant("conversation-3", "user-2")
            connection.insertThread("thread-old", "conversation-1", "2026-08-19T09:00:00Z")
            connection.insertThread("thread-current", "conversation-1", "2026-08-19T13:00:00Z")
            connection.insertThread("thread-private", "conversation-2", "2026-08-19T13:00:00Z")
            connection.insertThread("thread-non-participant", "conversation-3", "2026-08-19T13:00:00Z")
            connection.insertMessage("message-old", "conversation-1", "USER", "needle old", "2026-08-19T10:00:00Z")
            connection.insertMessage("message-current", "conversation-1", "USER", "needle current", "2026-08-19T12:00:00.123800Z")
            connection.insertMessage("message-assistant", "conversation-1", "ASSISTANT", "needle assistant", "2026-08-19T12:00:00.123900Z", assistant = true)
            connection.insertMessage("message-literal", "conversation-1", "USER", "literal 100%_done", "2026-08-19T13:00:00Z")
            connection.insertMessage("message-similar", "conversation-1", "USER", "literal 100XXdone", "2026-08-19T13:01:00Z")
            connection.insertMessage("message-private", "conversation-2", "USER", "private needle", "2026-08-19T14:00:00Z")
            connection.insertMessage("message-non-participant", "conversation-3", "USER", "needle hidden", "2026-08-19T14:00:00Z")
            connection.link("thread-old", "message-old", 0)
            connection.link("thread-current", "message-current", 0)
            connection.link("thread-current", "message-assistant", 1)
            connection.link("thread-current", "message-literal", 2)
            connection.link("thread-current", "message-similar", 3)
            connection.link("thread-private", "message-private", 0)
            connection.link("thread-non-participant", "message-non-participant", 0)
        }
    }

    private fun Connection.insertProject(id: String, name: String) {
        prepareStatement(
            "INSERT INTO projects(id, name, description, created_at, last_used_at) VALUES (?, ?, NULL, ?, ?)"
        ).use { statement ->
            val timestamp = Timestamp.from(Instant.parse("2026-08-19T09:00:00Z"))
            statement.setString(1, id)
            statement.setString(2, name)
            statement.setTimestamp(3, timestamp)
            statement.setTimestamp(4, timestamp)
            statement.executeUpdate()
        }
    }

    private fun Connection.insertConversation(id: String, projectId: String, currentThreadId: String, name: String) {
        prepareStatement(
            """
                INSERT INTO conversations(
                    id, project_id, agent_definition_id, display_name, current_thread_id, created_at, updated_at
                ) VALUES (?, ?, 'agent-1', ?, ?, ?, ?)
            """.trimIndent()
        ).use { statement ->
            val timestamp = Timestamp.from(Instant.parse("2026-08-19T09:00:00Z"))
            statement.setString(1, id)
            statement.setString(2, projectId)
            statement.setString(3, name)
            statement.setString(4, currentThreadId)
            statement.setTimestamp(5, timestamp)
            statement.setTimestamp(6, timestamp)
            statement.executeUpdate()
        }
    }

    private fun Connection.insertThread(id: String, conversationId: String, updatedAt: String) {
        prepareStatement(
            "INSERT INTO threads(id, conversation_id, created_at, updated_at) VALUES (?, ?, ?, ?)"
        ).use { statement ->
            val timestamp = Timestamp.from(Instant.parse(updatedAt))
            statement.setString(1, id)
            statement.setString(2, conversationId)
            statement.setTimestamp(3, timestamp)
            statement.setTimestamp(4, timestamp)
            statement.executeUpdate()
        }
    }

    private fun Connection.insertParticipant(conversationId: String, userId: String) {
        prepareStatement(
            "INSERT INTO conversation_user_participants(conversation_id, user_id) VALUES (?, ?)"
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, userId)
            statement.executeUpdate()
        }
    }

    private fun Connection.insertMessage(
        id: String,
        conversationId: String,
        role: String,
        text: String,
        createdAt: String,
        assistant: Boolean = false,
    ) {
        val content = if (assistant) {
            """{"type":"IntermediateMessage","structured":{"fullText":"$text"}}"""
        } else {
            """{"type":"Message","text":"$text"}"""
        }
        prepareStatement(
            "INSERT INTO messages(id, conversation_id, role, created_at, message_json) VALUES (?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, conversationId)
            statement.setString(3, role)
            statement.setTimestamp(4, Timestamp.from(Instant.parse(createdAt)))
            statement.setString(5, """{"content":[$content]}""")
            statement.executeUpdate()
        }
    }

    private fun Connection.link(threadId: String, messageId: String, position: Int) {
        prepareStatement(
            "INSERT INTO thread_messages(thread_id, message_id, position) VALUES (?, ?, ?)"
        ).use { statement ->
            statement.setString(1, threadId)
            statement.setString(2, messageId)
            statement.setInt(3, position)
            statement.executeUpdate()
        }
    }

    private fun applySearchMigration(dataSource: DataSource) {
        val migration = checkNotNull(
            javaClass.classLoader.getResource("db/migration/postgres/V44__conversation_message_search.sql")
        ).readText()
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                migration
                    .split(';')
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .forEach(statement::execute)
            }
        }
    }
}

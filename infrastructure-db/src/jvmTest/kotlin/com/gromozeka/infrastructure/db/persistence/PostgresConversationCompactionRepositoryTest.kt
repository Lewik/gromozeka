package com.gromozeka.infrastructure.db.persistence

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Conversation.Message.ContentItem.ContextCompactionResult
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.service.*
import com.gromozeka.infrastructure.db.runtime.PostgresConversationRuntimeCoordinator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.Assume.assumeTrue
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.*
import kotlin.time.Instant

class PostgresConversationCompactionRepositoryTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    private val now = Instant.fromEpochMilliseconds(123)

    private enum class AutomaticCompaction(val origin: ContextCompactionResult.Origin) {
        PREPARED(ContextCompactionResult.Origin.GROMOZEKA_POLICY),
        BLOCKING(ContextCompactionResult.Origin.GROMOZEKA_POLICY),
        PROVIDER(ContextCompactionResult.Origin.PROVIDER_AUTO),
    }

    @Test fun `COW copies commit-time appends retains the original archive and continues turn numbering`() = runBlocking {
        withDatabase { f ->
            val late = f.message("late")
            f.append(late)
            assertTrue(f.commit())
            assertEquals(f.derived.id, f.conversations.findById(f.conversation.id)?.currentThread)
            assertEquals(listOf("first", "second", "late"), f.ids(f.original.id))
            assertEquals(listOf("first", "summary", "second", "late"), f.ids(f.derived.id))
            val persisted = assertNotNull(f.threads.findById(f.derived.id))
            assertEquals(f.original.id, persisted.originalThread)
            assertEquals(17, persisted.lastTurnNumber)
            assertEquals(late, f.messages.findById(late.id))
            assertEquals(f.summary, f.messages.findById(f.summary.id))
        }
    }

    @Test fun `COW atomically persists ordered compaction continuation messages`() = runBlocking {
        withDatabase { f ->
            val instruction = Conversation.Message.Instruction.UserInstruction(
                id = "readonly",
                title = "Readonly",
                description = "Do not modify files",
            )
            val continuation = Conversation.Message(
                id = Conversation.Message.Id("continuation"),
                conversationId = f.conversation.id,
                role = Conversation.Message.Role.RUNTIME,
                author = Conversation.Message.Author.Runtime(),
                content = listOf(Conversation.Message.ContentItem.RuntimeJson(JsonPrimitive("sticky"))),
                instructions = listOf(instruction),
                createdAt = now,
            )

            assertTrue(f.repository.commitIfCurrent(
                f.original.id,
                listOf(f.summary, continuation),
                f.derived,
                f.first.id,
            ))

            assertEquals(listOf("first", "summary", "continuation", "second"), f.ids(f.derived.id))
            assertEquals(continuation, f.messages.findById(continuation.id))
            assertEquals(listOf("first", "second"), f.ids(f.original.id))
        }
    }

    @Test fun `missing insertion anchor rolls back the branch switch and every new row`() = runBlocking {
        withDatabase { f ->
            assertFailsWith<IllegalStateException> { f.commit(Conversation.Message.Id("missing")) }
            assertEquals(f.original.id, f.conversations.findById(f.conversation.id)?.currentThread)
            assertNull(f.threads.findById(f.derived.id))
            assertNull(f.messages.findById(f.summary.id))
            assertEquals(listOf("first", "second"), f.ids(f.original.id))
        }
    }

    @Test fun `a stale source version cannot create another derived thread`() = runBlocking {
        withDatabase { f ->
            assertTrue(f.commit())
            val another = f.derived.copy(id = Conversation.Thread.Id("another"))
            assertFalse(f.repository.commitIfCurrent(f.original.id,
                listOf(f.summary.copy(id = Conversation.Message.Id("another-summary"))), another, f.first.id))
            assertNull(f.threads.findById(another.id))
            assertNull(f.messages.findById(Conversation.Message.Id("another-summary")))
            assertEquals(f.derived.id, f.conversations.findById(f.conversation.id)?.currentThread)
        }
    }

    @Test fun `prepared commit and receipt are atomic and cancelled readiness cannot publish`() = runBlocking {
        for (cancelFirst in listOf(false, true)) withDatabase { f ->
            f.installPreparation()
            val coordinator = PostgresConversationRuntimeCoordinator(f.source, json)
            assertEquals(f.summary.id.value + ":apply", coordinator.listReadyWorkItems(10).single().taskId.value)
            if (cancelFirst) assertTrue(coordinator.requestStop(f.conversation.id))
            assertEquals(!cancelFirst, f.commit(preparedId = f.summary.id.value))
            val preparation = assertNotNull(coordinator.proactiveCompaction(f.conversation.id))
            assertEquals(if (cancelFirst) ProactiveCompaction.Status.CANCELLED else ProactiveCompaction.Status.APPLIED, preparation.status)
            assertNull(preparation.checkpoint)
            assertTrue(coordinator.listReadyWorkItems(10).isEmpty())
            assertTrue(coordinator.listPending(f.conversation.id).isEmpty())
            if (cancelFirst) {
                assertEquals(f.original.id, f.conversations.findById(f.conversation.id)?.currentThread)
                assertNull(f.messages.findById(f.summary.id))
            } else {
                assertEquals(f.derived.id, f.conversations.findById(f.conversation.id)?.currentThread)
                assertFalse(coordinator.requestStop(f.conversation.id), "A finished commit is not undone by a later idle Stop")
            }
        }
    }

    @Test fun `prepared COW keeps claimed and queued voice steering on the current thread`() =
        assertVoiceSteeringSurvives(AutomaticCompaction.PREPARED)

    @Test fun `blocking automatic COW keeps claimed and queued voice steering on the current thread`() =
        assertVoiceSteeringSurvives(AutomaticCompaction.BLOCKING)

    @Test fun `provider COW keeps claimed and queued voice steering on the current thread`() =
        assertVoiceSteeringSurvives(AutomaticCompaction.PROVIDER)

    private fun assertVoiceSteeringSurvives(compaction: AutomaticCompaction) = runBlocking {
        withDatabase { f ->
            val coordinator = PostgresConversationRuntimeCoordinator(f.source, json)
            val foreground = f.claimForeground(coordinator)
            val preparedId = if (compaction == AutomaticCompaction.PREPARED) {
                val ready = f.readyPreparation(foreground.id, foreground.turnId)
                val running = ready.copy(status = ProactiveCompaction.Status.RUNNING, checkpoint = null)
                assertTrue(coordinator.beginProactiveCompaction(running))
                assertTrue(coordinator.updateProactiveCompaction(running, ready))
                ready.id
            } else null

            val first = f.invocation("voice-1", f.original.id)
            val second = f.invocation("voice-2", f.original.id)
            assertTrue(coordinator.submitMessage(first, MessageDelivery.STEER))
            assertTrue(coordinator.submitMessage(second, MessageDelivery.STEER))
            suspend fun claimedSteering(owner: ConversationRuntimeTask = foreground) = coordinator.claimActiveInsertions(
                f.conversation.id, owner.id, f.executor, QueuedMessagePlacement.AFTER_TOOL_RESULT,
            ).single()
            assertEquals(first.id, claimedSteering().id)

            assertTrue(f.commit(preparedId = preparedId, origin = compaction.origin))
            assertEquals(f.derived.id, f.conversations.findById(f.conversation.id)?.currentThread)

            fun rebound(task: ConversationRuntimeTask) = task.copy(
                placement = QueuedMessagePlacement.AFTER_TOOL_RESULT,
                payload = assertIs<ConversationRuntimeTask.Payload.AgentInvocation>(task.payload).copy(expectedThreadId = f.derived.id),
            )
            val firstClaim = claimedSteering()
            assertEquals(rebound(first), firstClaim)
            assertEquals(listOf(rebound(second)), coordinator.listPending(f.conversation.id))
            assertTrue(coordinator.submit(first, acceptPreviouslySubmitted = true))
            assertEquals(listOf(rebound(second)), coordinator.listPending(f.conversation.id))

            val history = ExposedConversationMessageBatchRepository(json, f.messages)
            suspend fun appendSteering(task: ConversationRuntimeTask) {
                val invocation = assertIs<ConversationRuntimeTask.Payload.AgentInvocation>(task.payload)
                assertEquals(listOf(invocation.userMessage), history.append(
                    f.conversation.id, requireNotNull(invocation.expectedThreadId), listOf(invocation.userMessage), now,
                ))
            }
            appendSteering(firstClaim)
            val root = assertIs<ConversationRuntimeTask.Payload.AgentInvocation>(foreground.payload)
            val continuation = foreground.copy(
                id = ConversationRuntimeTask.Id("continuation"),
                parentTaskId = foreground.id,
                payload = ConversationRuntimeTask.Payload.LlmCall(root.userMessage.id, root.agentDefinitionId, iteration = 1),
                requirements = foreground.requirements.copy(
                    capabilities = foreground.requirements.capabilities + ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
                ),
                idempotencyKey = "continuation",
            )
            assertTrue(coordinator.completeActiveTask(
                f.conversation.id, foreground.id, f.executor, ConversationRuntimeTaskOutcome.Continue(continuation),
            ))
            assertNotNull(coordinator.claimDeliveredTask(
                f.conversation.id, continuation.id, f.executor, continuation.requirements.capabilities, emptySet(),
            ))
            assertTrue(coordinator.markActiveTaskStarted(f.conversation.id, continuation.id, f.executor, kotlin.time.Clock.System.now()))
            val secondClaim = claimedSteering(continuation)
            assertEquals(rebound(second), secondClaim)
            appendSteering(secondClaim)
            assertTrue(coordinator.completeActiveTask(
                f.conversation.id, continuation.id, f.executor, ConversationRuntimeTaskOutcome.CompleteTurn,
            ))
            assertTrue(coordinator.listPending(f.conversation.id).isEmpty())
            assertEquals(listOf("first", "summary", "second", "voice-1", "voice-2"), f.ids(f.derived.id))
            assertEquals(listOf("first", "second"), f.ids(f.original.id))
        }
    }

    @Test fun `voice admission waiting behind the prepared COW rejects the old thread`() =
        assertVoiceAdmissionWaitsForCow(AutomaticCompaction.PREPARED)

    @Test fun `voice admission waiting behind a blocking automatic COW rejects the old thread`() =
        assertVoiceAdmissionWaitsForCow(AutomaticCompaction.BLOCKING)

    @Test fun `voice admission waiting behind a provider COW rejects the old thread`() =
        assertVoiceAdmissionWaitsForCow(AutomaticCompaction.PROVIDER)

    private fun assertVoiceAdmissionWaitsForCow(compaction: AutomaticCompaction) = runBlocking {
        withDatabase { f ->
            val coordinator = PostgresConversationRuntimeCoordinator(f.source, json)
            val preparedId = if (compaction == AutomaticCompaction.PREPARED) {
                f.installPreparation().id
            } else {
                f.claimForeground(coordinator)
                null
            }
            val stale = f.invocation("voice-after-cow", f.original.id)
            f.source.connection.use { blocker ->
                blocker.autoCommit = false
                val blockerPid = blocker.prepareStatement("SELECT pg_backend_pid() FROM conversations WHERE id = ? FOR UPDATE").use { statement ->
                    statement.setString(1, f.conversation.id.value)
                    statement.executeQuery().use { rows -> assertTrue(rows.next()); rows.getInt(1) }
                }
                val committing = async(Dispatchers.IO) { f.commit(preparedId = preparedId, origin = compaction.origin) }
                try {
                    val committingPid = f.awaitBlockedBy(blockerPid)
                    val submitting = async { runCatching { coordinator.submitMessage(stale, MessageDelivery.STEER) } }
                    f.awaitBlockedBy(committingPid, submitting)
                    blocker.rollback()
                    assertTrue(committing.await())
                    assertIs<IllegalArgumentException>(submitting.await().exceptionOrNull())
                } finally {
                    blocker.rollback()
                }
            }
            assertFailsWith<IllegalArgumentException> { coordinator.submit(stale, acceptPreviouslySubmitted = true) }
            assertTrue(coordinator.listPending(f.conversation.id).isEmpty())
            assertTrue(coordinator.submitMessage(f.invocation("voice-from-new-thread", f.derived.id), MessageDelivery.STEER))
        }
    }

    @Test fun `manual COW does not move a voice task to another thread`() = runBlocking {
        withDatabase { f ->
            val coordinator = PostgresConversationRuntimeCoordinator(f.source, json)
            val voice = f.invocation("voice-before-manual-cow", f.original.id)
            assertTrue(coordinator.submitMessage(voice, MessageDelivery.STEER))
            assertTrue(f.commit())
            assertEquals(listOf(voice), coordinator.listPending(f.conversation.id))
        }
    }

    @Test fun `COW failure rolls back the preparation receipt too`() = runBlocking {
        withDatabase { f ->
            f.installPreparation()
            assertFailsWith<IllegalStateException> { f.commit(Conversation.Message.Id("missing"), f.summary.id.value) }
            val coordinator = PostgresConversationRuntimeCoordinator(f.source, json)
            assertEquals(ProactiveCompaction.Status.READY, coordinator.proactiveCompaction(f.conversation.id)?.status)
            assertEquals(f.original.id, f.conversations.findById(f.conversation.id)?.currentThread)
            assertNull(f.threads.findById(f.derived.id))
            assertNull(f.messages.findById(f.summary.id))
        }
    }

    @Test fun `prepared commit waits behind the Stop transaction and observes its cancellation`() = runBlocking {
        withDatabase { f ->
            val preparation = f.installPreparation()
            f.source.connection.use { blocker ->
                blocker.autoCommit = false
                val cancelled = ConversationRuntimeSchedulingState(f.conversation.id, proactiveCompaction = preparation.cancel(now))
                blocker.prepareStatement("UPDATE conversation_runtime_records SET scheduling = ?::jsonb WHERE conversation_id = ?").use {
                    it.setString(1, json.encodeToString(cancelled)); it.setString(2, f.conversation.id.value); it.executeUpdate()
                }
                val committing = async(Dispatchers.IO) { f.commit(preparedId = f.summary.id.value) }
                try {
                    withTimeout(10_000) {
                        while (true) {
                            val blocked = f.source.connection.use { c -> c.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE application_name = ? AND wait_event_type = 'Lock'").use { statement ->
                                statement.setString(1, f.source.applicationName)
                                statement.executeQuery().use { r -> r.next(); r.getInt(1) > 0 }
                            } }
                            if (blocked) break
                            delay(10)
                        }
                    }
                    assertFalse(committing.isCompleted)
                    blocker.commit()
                    assertFalse(committing.await())
                    assertEquals(f.original.id, f.conversations.findById(f.conversation.id)?.currentThread)
                    assertNull(f.messages.findById(f.summary.id))
                } finally { blocker.rollback(); committing.cancel() }
            }
        }
    }

    @Test fun `receipt update failure rolls back history publication and preserves indexed READY work`() = runBlocking {
        withDatabase { f ->
            f.installPreparation()
            f.source.connection.use { connection -> connection.createStatement().use { statement ->
                statement.execute("""
                    CREATE FUNCTION reject_compaction_receipt() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
                    BEGIN
                        IF NEW.scheduling -> 'proactiveCompaction' ->> 'status' = 'APPLIED' THEN
                            RAISE EXCEPTION 'synthetic receipt failure';
                        END IF;
                        RETURN NEW;
                    END
                    ${'$'}${'$'}
                """.trimIndent())
                statement.execute("CREATE TRIGGER reject_receipt BEFORE UPDATE ON conversation_runtime_records FOR EACH ROW EXECUTE FUNCTION reject_compaction_receipt()")
            } }
            assertFails { f.commit(preparedId = f.summary.id.value) }
            val restored = PostgresConversationRuntimeCoordinator(f.source, json)
            assertEquals(ProactiveCompaction.Status.READY, restored.proactiveCompaction(f.conversation.id)?.status)
            assertEquals(f.summary.id.value + ":apply", restored.listReadyWorkItems(10).single().taskId.value)
            assertEquals(f.original.id, f.conversations.findById(f.conversation.id)?.currentThread)
            assertNull(f.threads.findById(f.derived.id)); assertNull(f.messages.findById(f.summary.id))
        }
    }

    private inner class Fixture(val source: PGSimpleDataSource) {
        val conversations = ExposedConversationRepository()
        val threads = ExposedThreadRepository()
        val messages = ExposedMessageRepository(json)
        val links = ExposedThreadMessageRepository(json)
        val repository = ExposedConversationCompactionRepository(json)
        val conversation = Conversation(Conversation.Id("conversation"), Project.Id("project"),
            setOf(Conversation.Participant.User(User.Id("actor"))), currentThread = Conversation.Thread.Id("original"), createdAt = now, updatedAt = now)
        val original = Conversation.Thread(conversation.currentThread, conversation.id, lastTurnNumber = 17, createdAt = now, updatedAt = now)
        val derived = Conversation.Thread(Conversation.Thread.Id("derived"), conversation.id, originalThread = original.id, createdAt = now, updatedAt = now)
        val first = message("first")
        val second = message("second")
        val summary = checkpoint(ContextCompactionResult.Origin.USER_REQUESTED)
        private val preparedCheckpoint = checkpoint(ContextCompactionResult.Origin.GROMOZEKA_POLICY)
        val executor = ConversationRuntimeExecutorIdentity.Server(ConversationRuntimeServerSessionId("server"))
        private val agentId = AgentDefinition.Id("agent")
        private val actorId = User.Id("actor")

        private fun checkpoint(origin: ContextCompactionResult.Origin): Conversation.Message {
            val providerManaged = origin == ContextCompactionResult.Origin.PROVIDER_AUTO
            val fullCoverage = origin != ContextCompactionResult.Origin.USER_REQUESTED
            val result = ContextCompactionResult(
                payload = if (providerManaged) {
                    ContextCompactionResult.Payload.OpaqueProviderState(JsonObject(mapOf("state" to JsonPrimitive("test-checkpoint"))))
                } else ContextCompactionResult.Payload.ReadableSummary("A complete handoff"),
                origin = origin,
                strategy = if (providerManaged) ContextCompactionResult.Strategy.PROVIDER_MANAGED else ContextCompactionResult.Strategy.COMPACT,
                sourceMessageIds = if (fullCoverage) emptyList() else listOf(first.id),
                sourceBoundaryMessageId = first.id.takeIf { fullCoverage },
                coverage = if (fullCoverage) ContextCompactionResult.Coverage.ALL_PREVIOUS else ContextCompactionResult.Coverage.SELECTED_MESSAGES,
                providerScope = if (providerManaged) ContextCompactionResult.ProviderScope("OPENAI_SUBSCRIPTION") else null,
            )
            return Conversation.Message(
                Conversation.Message.Id("summary"), conversation.id, role = Conversation.Message.Role.ASSISTANT,
                createdAt = now, content = listOf(result),
            )
        }
        fun message(id: String) = Conversation.Message(Conversation.Message.Id(id), conversation.id,
            role = Conversation.Message.Role.USER, content = listOf(Conversation.Message.ContentItem.UserMessage(id)), createdAt = now)

        fun invocation(id: String, expectedThreadId: Conversation.Thread.Id? = null): ConversationRuntimeTask {
            val input = if (expectedThreadId == null) message(id) else message(id).copy(
                author = Conversation.Message.Author.User(User.Id("speaker"), "Speaker", UserIdentity.VoiceSpeaker("session", "1").key),
                providerMetadata = JsonObject(mapOf(
                    ThreadVoiceSession.METADATA_SESSION_ID to JsonPrimitive("session"),
                    ThreadVoiceSession.METADATA_SPEAKER_ID to JsonPrimitive("1"),
                )),
            )
            return ConversationRuntimeTask(
                id = ConversationRuntimeTask.Id(id), conversationId = conversation.id, actorUserId = actorId,
                payload = ConversationRuntimeTask.Payload.AgentInvocation(input, agentId, expectedThreadId),
                placement = QueuedMessagePlacement.END_OF_TURN, idempotencyKey = id,
                requirements = ConversationRuntimeTaskRequirements(
                    setOf(ConversationRuntimeCapability.CONVERSATION_TURN, ConversationRuntimeCapability.MEMORY_PIPELINE),
                    ConversationRuntimeTaskTarget.Server,
                ),
                createdAt = now,
            )
        }
        suspend fun initialize() {
            conversations.create(conversation)
            threads.save(original)
            append(first); append(second)
        }
        suspend fun append(message: Conversation.Message) {
            messages.save(message)
            links.add(original.id, message.id, (links.getMaxPosition(original.id) ?: -1) + 1)
        }
        suspend fun ids(thread: Conversation.Thread.Id) = links.readLinksForTest(thread).map { it.messageId.value }
        suspend fun commit(
            anchor: Conversation.Message.Id = first.id,
            preparedId: String? = null,
            origin: ContextCompactionResult.Origin = if (preparedId == null) ContextCompactionResult.Origin.USER_REQUESTED
                else ContextCompactionResult.Origin.GROMOZEKA_POLICY,
        ) = repository.commitIfCurrent(original.id, listOf(checkpoint(origin)), derived, anchor, preparedId)

        suspend fun claimForeground(coordinator: PostgresConversationRuntimeCoordinator): ConversationRuntimeTask {
            val foreground = invocation("foreground")
            assertTrue(coordinator.submit(foreground))
            assertNotNull(coordinator.claimDeliveredTask(
                conversation.id, foreground.id, executor, foreground.requirements.capabilities, emptySet(),
            ))
            assertTrue(coordinator.markActiveTaskStarted(conversation.id, foreground.id, executor, kotlin.time.Clock.System.now()))
            return foreground
        }

        fun readyPreparation(
            sourceTask: ConversationRuntimeTask.Id = ConversationRuntimeTask.Id("source"),
            sourceTurn: ConversationRuntimeTurnId = ConversationRuntimeTurnId("turn"),
        ) = ProactiveCompaction(
            preparedCheckpoint.id.value, conversation.id, sourceTask, sourceTurn, executor, agentId, actorId,
            original.id, 2, "a".repeat(64), "b".repeat(64), 100_000, 1, 1, now,
            status = ProactiveCompaction.Status.READY, checkpoint = preparedCheckpoint,
        )

        suspend fun awaitBlockedBy(backendPid: Int, waiting: Job? = null): Int = withTimeout(10_000) {
            var blockedPid: Int?
            do {
                blockedPid = source.connection.use { connection ->
                    connection.prepareStatement(
                        "SELECT pid FROM pg_stat_activity WHERE application_name = ? AND ? = ANY(pg_blocking_pids(pid)) LIMIT 1",
                    ).use { statement ->
                        statement.setString(1, source.applicationName)
                        statement.setInt(2, backendPid)
                        statement.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else null }
                    }
                }
                if (blockedPid == null) {
                    assertFalse(waiting?.isCompleted == true, "Voice admission returned before the COW finished")
                    delay(10)
                }
            } while (blockedPid == null)
            blockedPid
        }

        fun installPreparation(): ProactiveCompaction {
            val prepared = readyPreparation()
            val running = prepared.copy(status = ProactiveCompaction.Status.RUNNING, checkpoint = null)
            val state = ConversationRuntimeSchedulingState(conversation.id, proactiveCompaction = running)
                .updateProactiveCompaction(running, prepared).state
            val work = requireNotNull(state.readyWorkItem())
            source.connection.use { c -> c.prepareStatement("INSERT INTO conversation_runtime_records(conversation_id, scheduling, ready_task_id, ready_at) VALUES (?, ?::jsonb, ?, ?::timestamptz)").use { statement ->
                statement.setString(1, conversation.id.value)
                statement.setString(2, json.encodeToString(state))
                statement.setString(3, work.taskId.value)
                statement.setString(4, work.createdAt.toString())
                statement.executeUpdate()
            } }
            return prepared
        }
    }

    private suspend fun withDatabase(block: suspend (Fixture) -> Unit) {
        assumeTrue("Requires the isolated PostgreSQL test fixture", System.getenv("GROMOZEKA_POSTGRES_RUNTIME_TEST") == "true")
        val schema = "compaction_test_${UUID.randomUUID().toString().replace("-", "") }"
        val source = PGSimpleDataSource().apply {
            setURL(requireNotNull(System.getenv("GROMOZEKA_POSTGRES_URL")))
            user = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_USER"))
            password = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_PASSWORD"))
            currentSchema = "$schema,public"
            applicationName = "compaction-$schema"
        }
        try {
            Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration/postgres").load().migrate()
            source.connection.use { c -> c.createStatement().use {
                it.execute("INSERT INTO users(id,display_name,status,role,created_at,updated_at) VALUES ('actor','Actor','ACTIVE','MEMBER',now(),now())")
                it.execute("INSERT INTO projects(id,name,created_at,last_used_at) VALUES ('project','Project',now(),now())")
            } }
            Database.connect(source)
            block(Fixture(source).also { it.initialize() })
        } finally {
            source.connection.use { c -> c.createStatement().use { it.execute("DROP SCHEMA IF EXISTS $schema CASCADE") } }
        }
    }
}

package com.gromozeka.server

import com.gromozeka.application.service.ConversationRuntimeDispatcher
import com.gromozeka.application.service.InMemoryConversationRuntimeCoordinator
import com.gromozeka.application.service.InMemoryConversationRuntimeEventBus
import com.gromozeka.application.service.RuntimeCatalogTemplateApplicationService
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.Prompt
import com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.repository.AgentRepository
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.PromptRepository
import com.gromozeka.domain.service.AiConfigurationService
import com.gromozeka.domain.service.ArtifactReferenceValidator
import com.gromozeka.domain.service.ConversationRuntimeCoordinator
import com.gromozeka.domain.service.ConversationRuntimeExecutorIdentity
import com.gromozeka.domain.service.ConversationRuntimeServerSessionId
import com.gromozeka.domain.service.ConversationRuntimeStateSyncService
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.LiveVoiceConnection
import com.gromozeka.domain.service.LiveVoiceProvider
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.QueuedMessagePlacement
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.tool.AiToolResult
import com.gromozeka.domain.tool.TOOL_CONTEXT_AGENT_DEFINITION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_CONVERSATION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_USER_ID
import com.gromozeka.domain.tool.ToolExecutionContext
import com.gromozeka.remote.protocol.CaptureLiveScreenDirective
import com.gromozeka.remote.protocol.ClientInstanceId
import com.gromozeka.remote.protocol.ClientSessionId
import com.gromozeka.remote.protocol.LiveVoiceTextKind
import com.gromozeka.remote.protocol.RegisterClientSessionCommand
import com.gromozeka.remote.protocol.RemoteClientPlatform
import com.gromozeka.remote.protocol.RemoteProtocolEncoding
import com.gromozeka.remote.protocol.SubmitLiveScreenRequest
import com.gromozeka.remote.protocol.StartLiveVoiceRequest
import com.gromozeka.remote.protocol.SubmitLiveVoiceTextRequest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.mockito.Mockito

class LiveVoiceApplicationServiceTest {
    @Test
    fun `transcript does not wake Operator and one delegation uses the conversation and STEER`() = runBlocking<Unit> {
        val f = Fixture()
        val call = f.service.start("client", f.user, f.start)
        assertEquals("live-fixture", call.sessionId)

        assertTrue(f.submit(LiveVoiceTextKind.CALLER_TRANSCRIPT, "caller"))
        assertTrue(f.submit(LiveVoiceTextKind.LIVE_TRANSCRIPT, "voice"))
        assertTrue(f.submit(LiveVoiceTextKind.DELEGATION, "delegation"))
        assertTrue(f.submit(LiveVoiceTextKind.DELEGATION, "delegation"))

        val tasks = f.runtime.listPending(f.conversation.id)
        assertEquals(3, tasks.size)
        assertEquals(listOf(MessageDelivery.QUEUE, MessageDelivery.QUEUE, MessageDelivery.STEER), f.deliveries)
        val transcript = tasks.take(2).map { assertIs<ConversationRuntimeTask.Payload.PostMessage>(it.payload) }
        assertTrue(transcript.all { it.autoRespondAgentIds.isEmpty() })
        assertEquals(listOf(Conversation.Message.Role.USER, Conversation.Message.Role.ASSISTANT), transcript.map { it.userMessage.role })
        val delegation = assertIs<ConversationRuntimeTask.Payload.AgentInvocation>(tasks.last().payload)
        assertEquals(RuntimeCatalogTemplateDefaults.operatorAgentId, delegation.agentDefinitionId)
        assertNull(delegation.expectedThreadId)
        assertEquals(f.user.id, tasks.last().actorUserId)
    }

    @Test
    fun `only the complete delegation enters the active Operator turn`() = runBlocking<Unit> {
        val f = Fixture()
        f.service.start("client", f.user, f.start)
        val conversationId = f.conversation.id
        assertTrue(f.submit(LiveVoiceTextKind.DELEGATION, "running"))
        val running = f.runtime.listPending(conversationId).single()
        val executor = ConversationRuntimeExecutorIdentity.Server(ConversationRuntimeServerSessionId("server"))
        assertNotNull(f.runtime.claimDeliveredTask(conversationId, running.id, executor, running.requirements.capabilities, emptySet()))
        assertTrue(f.runtime.markActiveTaskStarted(conversationId, running.id, executor, Clock.System.now()))

        val instruction = "Не меняй файл, покажи только превью."
        assertTrue(f.submit(LiveVoiceTextKind.CALLER_TRANSCRIPT, "caller", "Не меняй файл,"))
        assertTrue(f.submit(LiveVoiceTextKind.LIVE_TRANSCRIPT, "backchannel", "Угу."))
        assertTrue(f.submit(LiveVoiceTextKind.DELEGATION, "delegate", instruction))
        assertTrue(f.submit(LiveVoiceTextKind.DELEGATION, "delegate", instruction))

        val steering = f.runtime.claimActiveInsertions(
            conversationId, running.id, executor, QueuedMessagePlacement.AFTER_TOOL_RESULT,
        ).single()
        val invocation = assertIs<ConversationRuntimeTask.Payload.AgentInvocation>(steering.payload)
        assertEquals(listOf(Conversation.Message.ContentItem.UserMessage(instruction)), invocation.userMessage.content)
        val pending = f.runtime.listPending(conversationId)
        assertEquals(listOf(QueuedMessagePlacement.END_OF_TURN, QueuedMessagePlacement.END_OF_TURN), pending.map { it.placement })
        assertTrue(pending.all { assertIs<ConversationRuntimeTask.Payload.PostMessage>(it.payload).autoRespondAgentIds.isEmpty() })
    }

    @Test
    fun `the same call accepts transcripts and delegations across changes to conversation history`() = runBlocking<Unit> {
        val f = Fixture()
        f.service.start("client", f.user, f.start)
        assertTrue(f.submit(LiveVoiceTextKind.DELEGATION, "before-compaction"))
        val originalTask = f.runtime.listPending(f.conversation.id).single()

        f.conversation = f.conversation.copy(currentThread = Conversation.Thread.Id("compacted-history"))
        assertTrue(f.submit(LiveVoiceTextKind.CALLER_TRANSCRIPT, "after-compaction"))
        f.conversation = f.conversation.copy(currentThread = Conversation.Thread.Id("edited-history"))
        assertTrue(f.submit(LiveVoiceTextKind.DELEGATION, "after-edit"))
        assertTrue(f.submit(LiveVoiceTextKind.DELEGATION, "before-compaction"))

        assertTrue(f.service.hasActiveCall(f.user.id, f.conversation.id))
        val tasks = f.runtime.listPending(f.conversation.id)
        assertEquals(3, tasks.size)
        assertEquals(originalTask, tasks.single { it.id == originalTask.id })
        assertEquals(listOf(MessageDelivery.STEER, MessageDelivery.QUEUE, MessageDelivery.STEER), f.deliveries)
    }

    @Test
    fun `closing the call prevents further delivery`() = runBlocking<Unit> {
        val f = Fixture()
        f.service.start("client", f.user, f.start)
        assertTrue(f.service.close("client", f.user, "live-fixture"))
        assertFalse(f.service.hasActiveCall(f.user.id, f.conversation.id))
        assertFailsWith<IllegalArgumentException> { f.submit(LiveVoiceTextKind.DELEGATION, "late") }
        assertTrue(f.runtime.listPending(f.conversation.id).isEmpty())
    }

    @Test
    fun `screen tool request reaches only its bound call and accepts a fresh reply once`() = runBlocking<Unit> {
        val f = Fixture()
        f.service.start("client", f.user, f.start)
        val bytes = f.service.captureScreen(f.user.id, f.conversation.id) { connection, request ->
            assertEquals("client", connection)
            val reply = SubmitLiveScreenRequest(request.sessionId, request.captureId, "/9j/2Q==")
            assertFalse(f.service.submitScreen("other-client", f.user, reply))
            assertTrue(f.service.submitScreen(connection, f.user, reply))
            assertFalse(f.service.submitScreen(connection, f.user, reply))
        }
        assertContentEquals(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte()), bytes)
        val otherConversation = Conversation.Id("other-operator-conversation")
        assertFalse(f.service.hasActiveCall(f.user.id, otherConversation))
        assertNull(f.service.captureScreen(f.user.id, otherConversation) { _, _ ->
            error("A different conversation cannot request that screen")
        })
        assertNull(f.service.captureScreen(User.Id("other-user"), f.conversation.id) { _, _ ->
            error("Another user cannot request that screen")
        })
    }

    @Test
    fun `closing the call drops outstanding and late screen frames`() = runBlocking<Unit> {
        val f = Fixture()
        f.service.start("client", f.user, f.start)
        val bytes = f.service.captureScreen(f.user.id, f.conversation.id) { connection, request ->
            assertTrue(f.service.close(connection, f.user, request.sessionId))
            assertFalse(f.service.submitScreen(connection, f.user, SubmitLiveScreenRequest(request.sessionId, request.captureId, "/9j/2Q==")))
        }
        assertNull(bytes)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `post-action tool asks the sharing client for a new frame after 500 ms`() = runTest {
        val f = Fixture()
        f.service.start("client", f.user, f.start)
        val requestsAt = mutableListOf<Long>()
        val registry = ClientPresentationRegistry()
        registry.register(f.user.id, "client", RegisterClientSessionCommand(
            ClientInstanceId("voice-browser"), ClientSessionId("voice-tab"), RemoteClientPlatform.WEB_DESKTOP,
        ), RemoteProtocolEncoding.CBOR) { payload, _ ->
            val request = assertIs<CaptureLiveScreenDirective>(payload)
            requestsAt += testScheduler.currentTime
            assertTrue(f.service.submitScreen("client", f.user, SubmitLiveScreenRequest(request.sessionId, request.captureId, "/9j/2Q==")))
        }
        val tool = LiveScreenTool(f.service, registry)
        val context = ToolExecutionContext(mapOf(
            TOOL_CONTEXT_USER_ID to f.user.id.value,
            TOOL_CONTEXT_AGENT_DEFINITION_ID to RuntimeCatalogTemplateDefaults.operatorAgentId.value,
            TOOL_CONTEXT_CONVERSATION_ID to f.conversation.id.value,
        ))
        assertIs<AiToolResult.Binary>(tool.callResult("{}", context).content.single())
        f.conversation = f.conversation.copy(currentThread = Conversation.Thread.Id("edited-history"))
        assertIs<AiToolResult.Binary>(tool.callResult("""{"after_action":true}""", context).content.single())
        assertEquals(listOf(0L, 500L), requestsAt)
    }

    private class Fixture {
        private val now = Instant.parse("2026-12-25T20:00:00Z")
        val user = User(User.Id("listener"), displayName = "Listener", status = User.Status.ACTIVE, createdAt = now, updatedAt = now)
        private val operator = RuntimeCatalogTemplateDefaults.operatorAgentId
        var conversation = Conversation(
            id = Conversation.Id("operator-talk"),
            projectId = Project.Id("project"),
            participants = setOf(Conversation.Participant.User(user.id), Conversation.Participant.Agent(operator)),
            currentThread = Conversation.Thread.Id("operator-thread"),
            createdAt = now,
            updatedAt = now,
        )
        val start = StartLiveVoiceRequest(conversation.id, "stone", "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n")
        val runtime = InMemoryConversationRuntimeCoordinator()
        val deliveries = mutableListOf<MessageDelivery>()
        private val coordinator = object : ConversationRuntimeCoordinator by runtime {
            override suspend fun submitMessage(task: ConversationRuntimeTask, delivery: MessageDelivery): Boolean {
                deliveries += delivery
                return runtime.submitMessage(task, delivery)
            }
        }
        private val seed = RuntimeCatalogTemplateApplicationService().createSeed()
        private val operatorAgent = seed.agents.single { it.id == operator }
        private fun resolve(selection: AiRuntimeSelection): ResolvedAiRuntime = seed.aiCatalog.resolveRuntime(
            selection, seed.aiCatalog.connections.map { it.id }.toSet(),
        )
        private val api = object : AiConfigurationService by Mockito.mock(AiConfigurationService::class.java) {
            override suspend fun refreshIfChanged() = Unit
            override fun resolveAiRuntimeIfAvailable(purpose: AiRuntimeAssignment.Purpose): ResolvedAiRuntime? =
                if (purpose == AiRuntimeAssignment.Purpose.LIVE_VOICE) {
                    resolve(AiRuntimeSelection(AiModelConfiguration.Id("openai-api-gpt-live-1.2")))
                } else null
            override fun resolveAiRuntimeIfAvailable(selection: AiRuntimeSelection): ResolvedAiRuntime = resolve(selection)
        }
        val service = LiveVoiceApplicationService(
            aiConfiguration = api,
            provider = object : LiveVoiceProvider {
                override suspend fun open(runtime: ResolvedAiRuntime, instructions: String, voice: String, offerSdp: String): LiveVoiceConnection {
                    assertEquals("gpt-live-1.2", runtime.modelConfiguration.providerModelId)
                    assertEquals("stone", voice)
                    assertTrue("always delegate to Оператор" in instructions)
                    return LiveVoiceConnection("live-fixture", "v=0\r\n")
                }
            },
            conversations = object : ConversationRepository by Mockito.mock(ConversationRepository::class.java) {
                override suspend fun findById(id: Conversation.Id): Conversation? = conversation.takeIf { it.id == id }
            },
            agents = object : AgentRepository by Mockito.mock(AgentRepository::class.java) {
                override suspend fun findById(id: com.gromozeka.domain.model.AgentDefinition.Id) = operatorAgent.takeIf { it.id == id }
            },
            prompts = object : PromptRepository by Mockito.mock(PromptRepository::class.java) {
                override suspend fun findById(id: Prompt.Id) = seed.prompts.find { it.id == id }
            },
            projectAccess = Mockito.mock(ProjectAccessService::class.java),
            dispatcher = ConversationRuntimeDispatcher(
                coordinator,
                InMemoryConversationRuntimeEventBus(),
                Mockito.mock(ConversationRuntimeStateSyncService::class.java),
                ArtifactReferenceValidator { _, _ -> },
            ),
        )

        suspend fun submit(kind: LiveVoiceTextKind, id: String, text: String = "Check the build") = service.submit(
            "client", user, SubmitLiveVoiceTextRequest("live-fixture", id, kind, text),
        )
    }
}

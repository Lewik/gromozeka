package com.gromozeka.server

import com.gromozeka.application.service.ConversationContextSnapshot
import com.gromozeka.application.service.ConversationContextSnapshotService
import com.gromozeka.application.service.RuntimeCatalogTemplateApplicationService
import com.gromozeka.domain.model.AgentContextRef
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectMembership
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AI_TEXT_TRANSLATION_PURPOSE
import com.gromozeka.domain.model.ai.AI_TEXT_TRANSLATION_REQUEST_CONTEXT_KEY
import com.gromozeka.domain.model.ai.AiAssistantMessage
import com.gromozeka.domain.model.ai.AiCatalogSnapshot
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.service.AiRuntime
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.AiRuntimeProvider
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.WorkerAccessService
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.AiToolExecutionScope
import com.gromozeka.domain.tool.AiToolMetadata
import com.gromozeka.domain.tool.ToolAccessPolicy
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class TextTranslationApplicationServiceTest {
    @Test
    fun `translation reuses the normal agent snapshot and appends only a final command`() = runBlocking {
        val fixture = Fixture(this)

        val response = fixture.service.translate(fixture.user, fixture.request)

        assertEquals("Перевод", response.text)
        assertEquals(fixture.target.id, response.messageId)
        val sent = fixture.runtime.requests.single()
        assertEquals(listOf("same-agent-system"), sent.systemPrompts)
        assertEquals(listOf(fixture.history.id, fixture.target.id), sent.messages.dropLast(1).map { it.id })
        val command = sent.messages.last()
        assertEquals(Conversation.Message.Role.USER, command.role)
        assertEquals(Conversation.Message.Author.Runtime("Gromozeka"), command.author)
        assertTrue((command.content.single() as Conversation.Message.ContentItem.UserMessage)
            .text.contains("Translate only the immediately preceding conversation message"))
        assertEquals(listOf<AiToolCallback>(fixture.ordinaryTool), sent.tools)
        assertEquals(fixture.snapshotRequest.options.responseFormat, sent.options.responseFormat)
        assertEquals(fixture.snapshotRequest.options.assistantResponseFormat, sent.options.assistantResponseFormat)
        assertEquals(AiToolChoice.None, sent.options.toolChoice)
        assertEquals(ToolAccessPolicy.AllowOnly(), sent.options.toolAccess)
        assertEquals(AI_TEXT_TRANSLATION_PURPOSE, sent.options.usagePurpose)
        assertTrue((sent.options.toolContext[AI_TEXT_TRANSLATION_REQUEST_CONTEXT_KEY] as String).isNotBlank())
        if (fixture.translationRuntime.connection.kind != AiConnection.Kind.OPENAI_SUBSCRIPTION) {
            assertNull(sent.options.toolContext["promptCacheKey"])
        }
        assertEquals(fixture.translationSelection, fixture.selections.single())
    }

    @Test
    fun `exact server context fingerprint caches results and changes with the agent snapshot`() = runBlocking {
        val fixture = Fixture(this)
        val first = fixture.service.translate(fixture.user, fixture.request)
        val cached = fixture.service.translate(fixture.user, fixture.request)

        assertEquals(first.text, cached.text)
        assertEquals(first.validator, cached.validator)
        assertNull(cached.usage)
        assertEquals(1, fixture.runtime.requests.size)

        val notModified = fixture.service.translate(
            fixture.user,
            fixture.request.copy(knownValidator = first.validator),
        )
        assertTrue(notModified.notModified)
        assertNull(notModified.text)
        assertEquals(first.validator, notModified.validator)
        assertEquals(1, fixture.runtime.requests.size)

        fixture.snapshotRequest = fixture.snapshotRequest.copy(systemPrompts = listOf("changed-agent-system"))
        val changed = fixture.service.translate(fixture.user, fixture.request)

        assertEquals("Перевод", changed.text)
        assertEquals(2, fixture.runtime.requests.size)

        fixture.configuration.advanceRevision()
        fixture.service.translate(fixture.user, fixture.request)
        assertEquals(3, fixture.runtime.requests.size)
    }

    @Test
    fun `model translations from different users share one slot while cache hits bypass it`() = runBlocking {
        val fixture = Fixture(this)
        val cachedRequest = fixture.request.copy(targetLanguage = "he")
        val seed = fixture.service.translate(fixture.user, cachedRequest)
        val modelStarted = CompletableDeferred<Unit>()
        val releaseModel = CompletableDeferred<Unit>()
        fixture.runtime.beforeResponse = {
            modelStarted.complete(Unit)
            releaseModel.await()
        }

        withTimeout(5_000) {
            val first = async { fixture.service.translate(fixture.user, fixture.request) }
            modelStarted.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.service.translate(fixture.otherUser, fixture.request)
            }
            yield()
            assertEquals(2, fixture.runtime.requests.size, "The second cache miss must wait for the server-wide slot")

            val cached = fixture.service.translate(fixture.user, cachedRequest)
            assertEquals(seed.validator, cached.validator)
            assertEquals(seed.text, cached.text)
            val unchanged = fixture.service.translate(fixture.user, cachedRequest.copy(knownValidator = seed.validator))
            assertTrue(unchanged.notModified)
            assertEquals(2, fixture.runtime.requests.size)

            releaseModel.complete(Unit)
            assertEquals("Перевод", first.await().text)
            assertEquals("Перевод", second.await().text)
            assertEquals(3, fixture.runtime.requests.size)
        }
    }

    @Test
    fun `waiting behind a slow translation does not reduce the next model deadline`() = runTest {
        supervisorScope {
            val fixture = Fixture(this)
            val modelStarts = mutableListOf<Long>()
            fixture.runtime.beforeResponse = {
                modelStarts += testScheduler.currentTime
                delay(100_000)
            }

            val first = async { fixture.service.translate(fixture.user, fixture.request) }
            runCurrent()
            val second = async { fixture.service.translate(fixture.otherUser, fixture.request) }
            runCurrent()
            assertEquals(listOf(0L), modelStarts)

            advanceTimeBy(100_000)
            runCurrent()
            assertEquals("Перевод", first.await().text)
            assertEquals(listOf(0L, 100_000L), modelStarts)
            assertFalse(second.isCompleted)

            advanceTimeBy(100_000)
            runCurrent()
            assertEquals("Перевод", second.await().text)
        }
    }

    @Test
    fun `a queue timeout skips the model and leaves the slot usable`() = runTest {
        supervisorScope {
            val fixture = Fixture(this)
            fixture.runtime.beforeResponse = { delay(100_000) }
            val first = async { fixture.service.translate(fixture.user, fixture.request) }
            runCurrent()
            val second = async { fixture.service.translate(fixture.otherUser, fixture.request) }
            runCurrent()
            val queuedRequest = fixture.request.copy(targetLanguage = "he")
            val expiring = async { fixture.service.translate(fixture.user, queuedRequest) }
            runCurrent()

            advanceTimeBy(180_000)
            runCurrent()
            assertEquals("Перевод", first.await().text)
            val failure = assertFailsWith<IllegalStateException> { expiring.await() }
            assertEquals("Timed out waiting for a translation slot", failure.message)
            assertEquals(2, fixture.runtime.requests.size)
            assertFalse(second.isCompleted)

            val later = async { fixture.service.translate(fixture.user, queuedRequest) }
            runCurrent()
            assertEquals(2, fixture.runtime.requests.size)
            advanceTimeBy(20_000)
            runCurrent()
            assertEquals("Перевод", second.await().text)
            assertEquals(3, fixture.runtime.requests.size)
            advanceTimeBy(100_000)
            runCurrent()
            assertEquals("Перевод", later.await().text)
        }
    }

    @Test
    fun `a model timeout releases the slot for a queued translation`() = runTest {
        supervisorScope {
            val fixture = Fixture(this)
            fixture.runtime.beforeResponse = {
                if (fixture.runtime.requests.size == 1) awaitCancellation()
            }
            val first = async { fixture.service.translate(fixture.user, fixture.request) }
            runCurrent()
            advanceTimeBy(1)
            val second = async { fixture.service.translate(fixture.otherUser, fixture.request) }
            runCurrent()
            assertEquals(1, fixture.runtime.requests.size)

            advanceTimeBy(179_999)
            runCurrent()
            val failure = assertFailsWith<IllegalStateException> { first.await() }
            assertEquals("Text translation timed out", failure.message)
            assertEquals("Перевод", second.await().text)
            assertEquals(2, fixture.runtime.requests.size)
        }
    }

    @Test
    fun `the remaining request receives the same translation after the first caller disconnects`() = runBlocking {
        val fixture = Fixture(this)
        val modelStarted = CompletableDeferred<Unit>()
        val releaseModel = CompletableDeferred<Unit>()
        fixture.runtime.beforeResponse = {
            modelStarted.complete(Unit)
            releaseModel.await()
        }

        withTimeout(5_000) {
            val first = async { fixture.service.translate(fixture.user, fixture.request) }
            modelStarted.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.service.translate(fixture.user, fixture.request)
            }
            first.cancelAndJoin()
            releaseModel.complete(Unit)

            val response = second.await()
            assertEquals("Перевод", response.text)
            val cached = fixture.service.translate(fixture.user, fixture.request)
            assertEquals(response.text, cached.text)
            assertEquals(1, fixture.runtime.requests.size)
        }
    }

    @Test
    fun `subscription translation isolates transport while retaining the conversation prompt cache key`() = runBlocking {
        val configuration = TextTranslationTestConfiguration().apply { targetSubscription() }
        val fixture = Fixture(this, configuration)

        fixture.service.translate(fixture.user, fixture.request)

        val sent = fixture.runtime.requests.single()
        assertEquals(fixture.conversation.id.value, sent.options.toolContext["promptCacheKey"])
        assertTrue((sent.options.toolContext[AI_TEXT_TRANSLATION_REQUEST_CONTEXT_KEY] as String).isNotBlank())
    }

    @Test
    fun `translation requires the current authorized conversation branch`() = runBlocking<Unit> {
        val fixture = Fixture(this)

        assertFailsWith<IllegalArgumentException> {
            fixture.service.translate(fixture.user, fixture.request.copy(threadId = Conversation.Thread.Id("other")))
        }
        assertFailsWith<IllegalArgumentException> {
            fixture.service.translate(
                fixture.user.copy(id = User.Id("outsider")),
                fixture.request,
            )
        }
    }

    private class Fixture(
        applicationScope: CoroutineScope,
        val configuration: TextTranslationTestConfiguration = TextTranslationTestConfiguration(),
    ) {
        val now = Instant.fromEpochSeconds(0)
        val user = textTranslationTestUser()
        val otherUser = user.copy(id = User.Id("other-participant"))
        val projectId = Project.Id("project")
        val agent = AgentDefinition(
            id = AgentDefinition.Id("agent"),
            name = "Agent",
            prompts = emptyList(),
            runtimeSelection = AiRuntimeSelection(AiModelConfiguration.Id("agent-model")),
            type = AgentDefinition.Type.Global,
            createdAt = now,
            updatedAt = now,
        )
        val conversation = Conversation(
            id = Conversation.Id("conversation"),
            projectId = projectId,
            participants = setOf(
                Conversation.Participant.User(user.id),
                Conversation.Participant.User(otherUser.id),
                Conversation.Participant.Agent(agent.id),
            ),
            currentThread = Conversation.Thread.Id("thread"),
            createdAt = now,
            updatedAt = now,
        )
        val history = message("history", "Earlier context.")
        val target = message("target", "She approved it.")
        val request = TranslateConversationMessageRequest(
            conversationId = conversation.id,
            threadId = conversation.currentThread,
            messageId = target.id,
            agentDefinitionId = agent.id,
            targetLanguage = "ru",
        )
        val translationSelection = configuration.runtimeSelectionFor(AiRuntimeAssignment.Purpose.TEXT_TRANSLATION)
        val translationRuntime = configuration.resolveAiRuntime(translationSelection)
        val runtime = FakeRuntime()
        val ordinaryTool = object : AiToolCallback {
            override val definition = AiToolDefinition(
                "inspect_state",
                "Inspect current state",
                "{\"type\":\"object\"}",
            )
            override val metadata = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER)
            override fun call(toolInput: String, context: com.gromozeka.domain.tool.ToolExecutionContext?): String =
                error("Translation must not call tools")
        }
        val conversations = Mockito.mock(ConversationRepository::class.java)
        val projectAccess = Mockito.mock(ProjectAccessService::class.java)
        val agents = Mockito.mock(AgentDomainService::class.java)
        val snapshots = Mockito.mock(ConversationContextSnapshotService::class.java)
        val workers = Mockito.mock(WorkerAccessService::class.java)
        val selections = mutableListOf<AiRuntimeSelection>()
        var snapshotRequest = AiRuntimeRequest(
            systemPrompts = listOf("same-agent-system"),
            messages = listOf(history, target),
            tools = listOf(ordinaryTool),
            options = AiRuntimeOptions(
                toolChoice = AiToolChoice.None,
                toolAccess = ToolAccessPolicy.AllowOnly(),
            ),
        )
        val service: TextTranslationApplicationService

        init {
            runBlocking {
                Mockito.`when`(conversations.findById(conversation.id)).thenReturn(conversation)
                Mockito.`when`(agents.findById(agent.id)).thenReturn(agent)
                for (actor in listOf(user, otherUser)) {
                    Mockito.`when`(projectAccess.requirePermission(actor.id, projectId, ProjectPermission.READ)).thenReturn(
                        ProjectMembership(projectId, actor.id, ProjectMembership.Role.OWNER, now, user.id),
                    )
                    Mockito.`when`(snapshots.captureTranslationThrough(
                        AgentContextRef(conversation.id, conversation.currentThread, agent.id),
                        conversation,
                        agent,
                        actor.id,
                        target.id,
                        translationRuntime,
                    )).thenAnswer { snapshot() }
                }
            }
            service = TextTranslationApplicationService(
                conversations,
                projectAccess,
                agents,
                snapshots,
                configuration,
                object : AiRuntimeProvider {
                    override fun getRuntime(selection: AiRuntimeSelection, workspaceRootPath: String?): AiRuntime {
                        assertEquals(null, workspaceRootPath)
                        selections += selection
                        return runtime
                    }
                },
                workers,
                applicationScope,
            )
        }

        private fun snapshot() = ConversationContextSnapshot(
            target = AgentContextRef(conversation.id, conversation.currentThread, agent.id),
            runtimeSelection = agent.runtimeSelection,
            resolvedRuntime = translationRuntime,
            request = snapshotRequest,
            lastIncludedMessageId = target.id,
            capturedAt = now,
            sourceMessageCount = 2,
            omittedTrailingMessageCount = 0,
        )

        private fun message(id: String, text: String) = Conversation.Message(
            id = Conversation.Message.Id(id),
            conversationId = conversation.id,
            role = Conversation.Message.Role.USER,
            author = Conversation.Message.Author.User(user.id, user.displayName),
            content = listOf(Conversation.Message.ContentItem.UserMessage(text)),
            createdAt = now,
        )
    }

    private class FakeRuntime : AiRuntime {
        val requests = mutableListOf<AiRuntimeRequest>()
        var beforeResponse: suspend () -> Unit = {}
        override suspend fun call(request: AiRuntimeRequest): AiRuntimeResponse {
            requests += request
            beforeResponse()
            return AiRuntimeResponse(
                messages = listOf(AiAssistantMessage(listOf(
                    Conversation.Message.ContentItem.AssistantMessage(
                        Conversation.Message.StructuredText("Перевод"),
                    ),
                ))),
                outcome = AiStepOutcome.COMPLETE,
            )
        }
        override fun stream(request: AiRuntimeRequest) = flow { emit(call(request)) }
    }
}

internal class TextTranslationTestConfiguration : AiConfigurationProvider {
    private val templates = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
    override val snapshotFlow = MutableStateFlow<AiCatalogSnapshot?>(AiCatalogSnapshot(
        templates, 1, runtimeEnabledConnectionIds = setOf(AiConnection.Id("openai-api")),
    ))
    override val snapshot: AiCatalogSnapshot get() = requireNotNull(snapshotFlow.value)
    override fun resolveAiRuntime(selection: AiRuntimeSelection): ResolvedAiRuntime =
        requireNotNull(snapshot.resolveRuntimeIfAvailable(selection)) { "Unavailable test runtime" }
    fun advanceRevision() { snapshotFlow.value = snapshot.copy(revision = snapshot.revision + 1) }
    fun targetSubscription() {
        val current = snapshot
        val modelId = AiModelConfiguration.Id("openai-subscription-gpt-5.5")
        snapshotFlow.value = current.copy(
            revision = current.revision + 1,
            runtimeEnabledConnectionIds = setOf(AiConnection.Id("openai-subscription")),
            catalog = current.catalog.copy(
                runtimeAssignments = current.catalog.runtimeAssignments.filterNot {
                    it.purpose == AiRuntimeAssignment.Purpose.TEXT_TRANSLATION
                } + AiRuntimeAssignment(
                    AiRuntimeAssignment.Purpose.TEXT_TRANSLATION,
                    AiRuntimeSelection(modelId),
                ),
            ),
        )
    }
    fun removeAssignment() { snapshotFlow.value = snapshot.copy(catalog = snapshot.catalog.copy(
        runtimeAssignments = snapshot.catalog.runtimeAssignments.filterNot {
            it.purpose == AiRuntimeAssignment.Purpose.TEXT_TRANSLATION
        },
    )) }
    fun targetAnthropicAtWorker(workerId: String) {
        val current = snapshot
        snapshotFlow.value = current.copy(catalog = current.catalog.copy(
            connections = current.catalog.connections.map { connection ->
                if (connection.id == AiConnection.Id("anthropic-direct")) {
                    (connection as AiConnection.AnthropicApi).copy(
                        enabled = true,
                        executionTarget = AiExecutionTarget.Worker(workerId),
                    )
                } else connection
            },
        ))
    }
}

internal fun textTranslationTestUser(id: String = "translation-test-user") = User(
    id = User.Id(id),
    displayName = "Text translation test",
    status = User.Status.ACTIVE,
    createdAt = Instant.fromEpochSeconds(0),
    updatedAt = Instant.fromEpochSeconds(0),
)

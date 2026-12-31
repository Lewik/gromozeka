package com.gromozeka.application.service

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.RuntimeEnvironmentContext
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.Workspace
import com.gromozeka.domain.model.WorkspaceExecutionContext
import com.gromozeka.domain.model.WorkspaceMount
import com.gromozeka.domain.model.ai.AiCatalog
import com.gromozeka.domain.model.ai.AiCatalogSecretMutation
import com.gromozeka.domain.model.ai.AiCatalogSnapshot
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.memory.MemoryRun
import com.gromozeka.domain.service.AiConfigurationService
import com.gromozeka.domain.service.ArtifactReferenceValidator
import com.gromozeka.domain.service.CommandMonitor
import com.gromozeka.domain.service.CommandTask
import com.gromozeka.domain.service.ConversationExecutionState
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.ConversationHistoryMutation
import com.gromozeka.domain.service.ConversationHistoryMutationKind
import com.gromozeka.domain.service.ConversationRuntimeControlAction
import com.gromozeka.domain.service.ConversationRuntimeCompletion
import com.gromozeka.domain.service.ConversationRuntimeCoordinator
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.domain.service.ConversationRuntimeExecutorDescriptor
import com.gromozeka.domain.service.ConversationRuntimeExecutorIdentity
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeTaskIncident
import com.gromozeka.domain.service.ConversationRuntimeTaskOutcome
import com.gromozeka.domain.service.ConversationRuntimeTaskRequirements
import com.gromozeka.domain.service.ConversationRuntimeTaskTarget
import com.gromozeka.domain.service.ConversationRuntimeCapability
import com.gromozeka.domain.service.ConversationRuntimeWorkerDescriptor
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity
import com.gromozeka.domain.service.ConversationRuntimeWorkerRegistry
import com.gromozeka.domain.service.ConversationRuntimeServerSessionId
import com.gromozeka.domain.service.ConversationRuntimeWorkerSessionId
import com.gromozeka.domain.service.QueuedMessagePlacement
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.WorkspaceDomainService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlinx.serialization.json.JsonObject
import org.springframework.beans.factory.ObjectProvider
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TEST_EVENT_TIMEOUT_MS = 10_000L
private val acceptingArtifactReferenceValidator = ArtifactReferenceValidator { _, _ -> }

class ConversationRuntimeDispatcherTest {
    private val conversationId = Conversation.Id("conversation-runtime-dispatcher-test")
    private val agentDefinitionId = AgentDefinition.Id("agent-1")

    @Test
    fun `a handled model error is journaled for the actual turn without an assistant reply`() = runBlocking<Unit> {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val message = userMessage("voice-request")
        val root = runtimeAgentInvocationTask(message)
        val llm = runtimeLlmTask(root, message.id, iteration = 1)
        val runner = object : ConversationRuntimeTaskRunner {
            override suspend fun runRuntimeTask(
                task: ConversationRuntimeTask,
                executor: ConversationRuntimeExecutorIdentity,
                emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit,
            ): ConversationRuntimeTaskOutcome = when (task.id) {
                root.id -> {
                    emit(ConversationRuntimeTaskRunner.Emission.Message(message))
                    ConversationRuntimeTaskOutcome.Continue(llm)
                }
                llm.id -> ConversationRuntimeTaskOutcome.Failed(ConversationRuntimeCompletion.Reason.MODEL_ERROR)
                else -> error("Unexpected task: $task")
            }
        }
        val executor = runtimeExecutor(coordinator, eventBus, runner, serverExecutorDescriptor("server-runtime", setOf(
            ConversationRuntimeCapability.CONVERSATION_TURN,
            ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
            ConversationRuntimeCapability.MEMORY_PIPELINE,
        )), scope)
        val subscription = eventBus.subscribe(conversationId)
        try {
            executor.start()
            assertTrue(coordinator.submitMessage(root, MessageDelivery.STEER))
            val failure = withTimeout(TEST_EVENT_TIMEOUT_MS) {
                subscription.events.first { it is ConversationRuntimeEvent.AgentTurnFailed }
            } as ConversationRuntimeEvent.AgentTurnFailed
            assertEquals(conversationId, failure.conversationId)
            assertEquals(root.turnId, failure.turnId)
            assertEquals(llm.id, failure.taskId)
            assertEquals(ConversationRuntimeCompletion.Reason.MODEL_ERROR, failure.reason)

            val journal = coordinator.listEventLogEntries(conversationId, afterSequence = null, limit = 20)
            val inserted = journal.map { it.event }.filterIsInstance<ConversationRuntimeEvent.MessageEmitted>().single()
            assertEquals(message.id, inserted.message.id)
            assertEquals(failure.turnId, inserted.turnId)
            assertIs<ConversationRuntimeEvent.AgentTurnFailed>(journal.single { it.sequence == failure.cursorSequence }.event)
        } finally {
            subscription.close()
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `silent agent completion settles the runtime without a reply or user notification`() = runBlocking<Unit> {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val message = userMessage("activation")
        val root = runtimeAgentInvocationTask(message)
        val llm = runtimeLlmTask(root, message.id, iteration = 1)
        val runner = object : ConversationRuntimeTaskRunner {
            override suspend fun runRuntimeTask(
                task: ConversationRuntimeTask,
                executor: ConversationRuntimeExecutorIdentity,
                emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit,
            ): ConversationRuntimeTaskOutcome = when (task.id) {
                root.id -> {
                    emit(ConversationRuntimeTaskRunner.Emission.Message(message))
                    ConversationRuntimeTaskOutcome.Continue(llm)
                }
                llm.id -> ConversationRuntimeTaskOutcome.CompleteWithoutNotification
                else -> error("Unexpected task: $task")
            }
        }
        val executor = runtimeExecutor(coordinator, eventBus, runner, serverExecutorDescriptor("server-runtime", setOf(
            ConversationRuntimeCapability.CONVERSATION_TURN,
            ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
            ConversationRuntimeCapability.MEMORY_PIPELINE,
        )), scope)
        val subscription = eventBus.subscribe(conversationId)
        try {
            executor.start()
            assertTrue(coordinator.submitMessage(root, MessageDelivery.STEER))
            val completion = assertIs<ConversationRuntimeEvent.ExecutionCompleted>(withTimeout(TEST_EVENT_TIMEOUT_MS) {
                subscription.events.first { it is ConversationRuntimeEvent.ExecutionCompleted }
            })
            assertFalse(completion.shouldNotifyUser)
            val journal = coordinator.listEventLogEntries(conversationId, afterSequence = null, limit = 20).map { it.event }
            assertEquals(message.id, journal.filterIsInstance<ConversationRuntimeEvent.MessageEmitted>().single().message.id)
            assertEquals(llm.id, journal.filterIsInstance<ConversationRuntimeEvent.AgentResponseCompleted>().single().taskId)
            val snapshot = coordinator.schedulingSnapshot(conversationId)
            assertNull(snapshot.activeTask)
            assertEquals(ConversationRuntimeCompletion.Status.COMPLETED, snapshot.lastCompletion?.status)
        } finally {
            subscription.close()
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `the durable response boundary precedes later input and failure in the same turn`() = runBlocking<Unit> {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val firstInput = userMessage("first-request")
        val secondInput = userMessage("second-request")
        val reply = firstInput.copy(
            id = Conversation.Message.Id("first-reply"),
            role = Conversation.Message.Role.ASSISTANT,
            content = listOf(Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText("Done"))),
        )
        val root = runtimeAgentInvocationTask(firstInput)
        val first = runtimeLlmTask(root, firstInput.id, iteration = 1)
        val second = runtimeLlmTask(first, firstInput.id, iteration = 2)
        val runner = object : ConversationRuntimeTaskRunner {
            override suspend fun runRuntimeTask(
                task: ConversationRuntimeTask,
                executor: ConversationRuntimeExecutorIdentity,
                emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit,
            ): ConversationRuntimeTaskOutcome = when (task.id) {
                root.id -> {
                    emit(ConversationRuntimeTaskRunner.Emission.Message(firstInput))
                    ConversationRuntimeTaskOutcome.Continue(first)
                }
                first.id -> {
                    emit(ConversationRuntimeTaskRunner.Emission.Message(reply))
                    emit(ConversationRuntimeTaskRunner.Emission.ResponseCompleted)
                    emit(ConversationRuntimeTaskRunner.Emission.Message(secondInput))
                    ConversationRuntimeTaskOutcome.Continue(second)
                }
                second.id -> ConversationRuntimeTaskOutcome.Failed(ConversationRuntimeCompletion.Reason.MODEL_ERROR)
                else -> error("Unexpected task: $task")
            }
        }
        val executor = runtimeExecutor(coordinator, eventBus, runner, serverExecutorDescriptor("server-runtime", setOf(
            ConversationRuntimeCapability.CONVERSATION_TURN,
            ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
            ConversationRuntimeCapability.MEMORY_PIPELINE,
        )), scope)
        val subscription = eventBus.subscribe(conversationId)
        try {
            executor.start()
            assertTrue(coordinator.submitMessage(root, MessageDelivery.STEER))
            val failure = assertIs<ConversationRuntimeEvent.AgentTurnFailed>(withTimeout(TEST_EVENT_TIMEOUT_MS) {
                subscription.events.first { it is ConversationRuntimeEvent.AgentTurnFailed }
            })
            val timeline = coordinator.listEventLogEntries(conversationId, afterSequence = null, limit = 20)
                .map { it.event }.filter {
                    it is ConversationRuntimeEvent.MessageEmitted || it is ConversationRuntimeEvent.AgentResponseCompleted ||
                        it is ConversationRuntimeEvent.AgentTurnFailed
                }
            assertEquals(5, timeline.size)
            assertEquals(firstInput.id, assertIs<ConversationRuntimeEvent.MessageEmitted>(timeline[0]).message.id)
            assertEquals(reply.id, assertIs<ConversationRuntimeEvent.MessageEmitted>(timeline[1]).message.id)
            val completed = assertIs<ConversationRuntimeEvent.AgentResponseCompleted>(timeline[2])
            assertEquals(first.id, completed.taskId)
            assertEquals(root.turnId, completed.turnId)
            val inserted = assertIs<ConversationRuntimeEvent.MessageEmitted>(timeline[3])
            assertEquals(secondInput.id, inserted.message.id)
            assertEquals(completed.turnId, inserted.turnId)
            assertEquals(second.id, failure.taskId)
            assertEquals(completed.turnId, failure.turnId)
            assertEquals(failure, assertIs<ConversationRuntimeEvent.AgentTurnFailed>(timeline[4]).copy(cursorSequence = failure.cursorSequence))
        } finally {
            subscription.close()
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `stop reconciles an ambiguous task start before recovering its incident`() = runBlocking {
        verifyAmbiguousStartRecovery(ConversationRuntimeControlAction.STOP)
    }

    @Test
    fun `interrupt reconciles an ambiguous task start before recovering its incident`() = runBlocking {
        verifyAmbiguousStartRecovery(ConversationRuntimeControlAction.INTERRUPT)
    }

    private suspend fun verifyAmbiguousStartRecovery(action: ConversationRuntimeControlAction) {
        for (committed in listOf(true, false)) {
            for (unavailableOperation in listOf("none", "write", "read")) {
                val stored = InMemoryConversationRuntimeCoordinator()
                val startWriteFinished = CompletableDeferred<Unit>()
                val releaseAcknowledgement = CompletableDeferred<Unit>()
                val startAcknowledgementLost = java.util.concurrent.atomic.AtomicBoolean()
                val incidentWriteFailed = CompletableDeferred<Unit>()
                val boundaryReadFailed = CompletableDeferred<Unit>()
                val writesUnavailable = java.util.concurrent.atomic.AtomicBoolean(unavailableOperation == "write")
                val readsUnavailable = java.util.concurrent.atomic.AtomicBoolean(unavailableOperation == "read")
                fun requireIncidentStorage() {
                    if (writesUnavailable.get()) {
                        incidentWriteFailed.complete(Unit)
                        error("Synthetic unavailable incident storage")
                    }
                }
                val coordinator = object : ConversationRuntimeCoordinator by stored {
                    override suspend fun markActiveTaskStarted(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                        executor: ConversationRuntimeExecutorIdentity, startedAt: kotlin.time.Instant): Boolean {
                        if (committed) check(stored.markActiveTaskStarted(conversationId, taskId, executor, startedAt))
                        startWriteFinished.complete(Unit)
                        releaseAcknowledgement.await()
                        startAcknowledgementLost.set(true)
                        error("Synthetic lost start acknowledgement")
                    }

                    override suspend fun find(conversationId: Conversation.Id): ConversationExecutionState? {
                        if (startAcknowledgementLost.get() && readsUnavailable.get()) {
                            boundaryReadFailed.complete(Unit)
                            error("Synthetic unavailable start boundary")
                        }
                        return stored.find(conversationId)
                    }

                    override suspend fun markActiveTaskInDoubt(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                        executor: ConversationRuntimeExecutorIdentity, message: String, errorType: String?): ConversationRuntimeTaskIncident? {
                        requireIncidentStorage()
                        return stored.markActiveTaskInDoubt(conversationId, taskId, executor, message, errorType)
                    }

                    override suspend fun recordClaimedTaskDeliveryFailure(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                        executor: ConversationRuntimeExecutorIdentity, message: String, errorType: String?): ConversationRuntimeTaskIncident? {
                        requireIncidentStorage()
                        return stored.recordClaimedTaskDeliveryFailure(conversationId, taskId, executor, message, errorType)
                    }
                }
                val executed = java.util.concurrent.CopyOnWriteArrayList<ConversationRuntimeTask.Id>()
                val runner = object : ConversationRuntimeTaskRunner {
                    override suspend fun runRuntimeTask(task: ConversationRuntimeTask, executor: ConversationRuntimeExecutorIdentity,
                        emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit): ConversationRuntimeTaskOutcome {
                        executed.add(task.id)
                        return ConversationRuntimeTaskOutcome.CompleteTurn
                    }
                }
                val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error -> failures.add(error) })
                val eventBus = InMemoryConversationRuntimeEventBus()
                val dispatcher = ConversationRuntimeDispatcher(coordinator, eventBus,
                    testConversationRuntimeStateSyncService(coordinator), acceptingArtifactReferenceValidator)
                val executor = runtimeExecutor(coordinator, eventBus, runner,
                    serverExecutorDescriptor("lost-start-acknowledgement", ConversationRuntimeCapability.entries.toSet()), scope)
                val task = runtimeAgentInvocationTask(userMessage("lost-start-ack-task"))
                val steering = runtimeAgentInvocationTask(userMessage("queued-steering"), QueuedMessagePlacement.AFTER_TOOL_RESULT)
                val later = runtimeAgentInvocationTask(userMessage("queued-later"))
                try {
                    executor.start()
                    assertTrue(stored.submit(task))
                    withTimeout(TEST_EVENT_TIMEOUT_MS) { startWriteFinished.await() }
                    assertTrue(stored.submit(steering))
                    assertTrue(stored.submit(later))
                    if (unavailableOperation == "none") {
                        assertTrue(dispatcher.controlExecution(conversationId, action))
                        releaseAcknowledgement.complete(Unit)
                    } else {
                        releaseAcknowledgement.complete(Unit)
                        withTimeout(TEST_EVENT_TIMEOUT_MS) {
                            if (unavailableOperation == "write") incidentWriteFailed.await() else boundaryReadFailed.await()
                        }
                        val unresolved = stored.schedulingSnapshot(conversationId)
                        assertEquals(task.id, unresolved.activeTask?.id)
                        assertTrue(unresolved.incidents.isEmpty())
                        writesUnavailable.set(false)
                        readsUnavailable.set(false)
                        assertTrue(dispatcher.controlExecution(conversationId, action))
                    }
                    waitUntil { stored.schedulingSnapshot(conversationId).activeTask == null }
                    val snapshot = stored.schedulingSnapshot(conversationId)
                    assertEquals(ConversationExecutionState.ControlState.PAUSED, snapshot.state?.controlState)
                    assertEquals(listOf(steering.copy(placement = QueuedMessagePlacement.END_OF_TURN), later), snapshot.pendingTasks)
                    assertTrue(stored.listReadyWorkItems(10).isEmpty())
                    assertTrue(executed.isEmpty(), "An ambiguous start must never execute or replay the task or its queued inputs")
                    val incident = snapshot.incidents.single()
                    assertEquals(if (committed) ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN else ConversationRuntimeTaskIncident.Kind.DELIVERY_FAILED, incident.kind)
                    assertEquals(committed, incident.executionStartedAt != null)
                    assertEquals(task.id, incident.task.id)
                    assertEquals(executor.identity, incident.executor)
                    assertEquals("Synthetic lost start acknowledgement", incident.message)
                    assertEquals("IllegalStateException", incident.errorType)
                } finally {
                    writesUnavailable.set(false)
                    readsUnavailable.set(false)
                    releaseAcknowledgement.complete(Unit)
                    executor.stop()
                    scope.cancel()
                }
                assertEquals(listOf("Synthetic lost start acknowledgement"), failures.map { it.message })
            }
        }
    }

    @Test
    fun `interrupt recovers failed incident persistence without consuming queued inputs`() = runBlocking {
        for (failureMode in listOf("exception", "cancellation", "timeout")) {
            for (action in listOf(ConversationRuntimeControlAction.STOP, ConversationRuntimeControlAction.INTERRUPT)) {
                verifyIncidentRecovery(failureMode, action)
            }
        }
    }

    private suspend fun verifyIncidentRecovery(failureMode: String, action: ConversationRuntimeControlAction) {
        val stored = InMemoryConversationRuntimeCoordinator()
        val persistenceFailed = CompletableDeferred<Unit>()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val unavailable = java.util.concurrent.atomic.AtomicBoolean(true)
        val originalFailure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val coordinator = object : ConversationRuntimeCoordinator by stored {
            override suspend fun markActiveTaskInDoubt(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                executor: ConversationRuntimeExecutorIdentity, message: String, errorType: String?): ConversationRuntimeTaskIncident? {
                attempts.incrementAndGet()
                if (unavailable.get()) {
                    persistenceFailed.complete(Unit)
                    error("Synthetic database failure")
                }
                return stored.markActiveTaskInDoubt(conversationId, taskId, executor, message, errorType)
            }
        }
        val started = CompletableDeferred<Unit>()
        val failTask = CompletableDeferred<Unit>()
        val executed = java.util.concurrent.CopyOnWriteArrayList<ConversationRuntimeTask.Id>()
        val runner = object : ConversationRuntimeTaskRunner {
            override suspend fun runRuntimeTask(task: ConversationRuntimeTask, executor: ConversationRuntimeExecutorIdentity,
                emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit): ConversationRuntimeTaskOutcome {
                executed.add(task.id)
                started.complete(Unit)
                failTask.await()
                try {
                    when (failureMode) {
                        "exception" -> throw IllegalArgumentException("Original task failure")
                        "cancellation" -> throw kotlinx.coroutines.CancellationException("Original task cancellation")
                        else -> withTimeout(1) { kotlinx.coroutines.awaitCancellation() }
                    }
                } catch (error: Throwable) {
                    originalFailure.set(error)
                    throw error
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> })
        val eventBus = InMemoryConversationRuntimeEventBus()
        val subscription = eventBus.subscribe(conversationId)
        val executor = runtimeExecutor(coordinator, eventBus, runner,
            serverExecutorDescriptor("incident-recovery", ConversationRuntimeCapability.entries.toSet()), scope)
        val task = runtimeAgentInvocationTask(userMessage("failed-task"))
        val reserved = runtimeAgentInvocationTask(userMessage("reserved"), QueuedMessagePlacement.AFTER_TOOL_RESULT)
        val queued = runtimeAgentInvocationTask(userMessage("queued"), QueuedMessagePlacement.AFTER_TOOL_RESULT)
        val later = runtimeAgentInvocationTask(userMessage("later"))
        try {
            executor.start()
            assertTrue(coordinator.submit(task))
            withTimeout(TEST_EVENT_TIMEOUT_MS) { started.await() }
            assertTrue(coordinator.submit(reserved))
            assertEquals(listOf(reserved), coordinator.claimActiveInsertions(conversationId, task.id,
                executor.identity, QueuedMessagePlacement.AFTER_TOOL_RESULT))
            assertTrue(coordinator.submit(queued))
            assertTrue(coordinator.submit(later))
            failTask.complete(Unit)
            withTimeout(TEST_EVENT_TIMEOUT_MS) { persistenceFailed.await() }
            val dispatcher = ConversationRuntimeDispatcher(coordinator, eventBus,
                testConversationRuntimeStateSyncService(coordinator), acceptingArtifactReferenceValidator)
            assertTrue(dispatcher.controlExecution(conversationId, action))
            waitUntil { attempts.get() >= 2 }
            assertEquals(task.id, stored.schedulingSnapshot(conversationId).activeTask?.id)
            unavailable.set(false)
            assertTrue(dispatcher.controlExecution(conversationId, action))
            waitUntil { stored.schedulingSnapshot(conversationId).activeTask == null }
            val snapshot = stored.schedulingSnapshot(conversationId)
            assertEquals(ConversationExecutionState.ControlState.PAUSED, snapshot.state?.controlState)
            assertEquals(
                listOf(reserved, queued, later).map { it.copy(placement = QueuedMessagePlacement.END_OF_TURN) },
                snapshot.pendingTasks,
            )
            assertTrue(snapshot.activeInsertions.isEmpty())
            assertTrue(stored.listReadyWorkItems(10).isEmpty())
            assertEquals(listOf(task.id), executed)
            assertEquals(originalFailure.get().message, snapshot.incidents.single().message)
            assertEquals(originalFailure.get()::class.simpleName, snapshot.incidents.single().errorType)
            val failure = withTimeout(TEST_EVENT_TIMEOUT_MS) {
                subscription.events.first { it is ConversationRuntimeEvent.ExecutionFailed }
            } as ConversationRuntimeEvent.ExecutionFailed
            assertTrue(failure.message.contains(requireNotNull(originalFailure.get().message)))
            assertEquals("INCIDENT_PERSISTENCE_FAILED", failure.failureType)
        } finally {
            failTask.complete(Unit)
            subscription.close()
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `incident recovery cannot settle a replacement task after its ownership check`() = runBlocking {
        val stored = InMemoryConversationRuntimeCoordinator()
        val persistenceFailed = CompletableDeferred<Unit>()
        val recoveryStarted = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()
        val recoveryReturned = CompletableDeferred<Unit>()
        val schedulingSuppressed = java.util.concurrent.atomic.AtomicBoolean()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val coordinator = object : ConversationRuntimeCoordinator by stored {
            override suspend fun listReadyWorkItems(limit: Int) =
                if (schedulingSuppressed.get()) emptyList() else stored.listReadyWorkItems(limit)
            override suspend fun markActiveTaskInDoubt(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                executor: ConversationRuntimeExecutorIdentity, message: String, errorType: String?): ConversationRuntimeTaskIncident? {
                if (attempts.incrementAndGet() == 1) {
                    persistenceFailed.complete(Unit)
                    error("Synthetic database failure")
                }
                recoveryStarted.complete(Unit)
                releaseRecovery.await()
                return stored.markActiveTaskInDoubt(conversationId, taskId, executor, message, errorType).also {
                    recoveryReturned.complete(Unit)
                }
            }
        }
        val failed = runtimeAgentInvocationTask(userMessage("old-failed-task"))
        val replacement = runtimeAgentInvocationTask(userMessage("replacement-task"))
        val runner = object : ConversationRuntimeTaskRunner {
            override suspend fun runRuntimeTask(task: ConversationRuntimeTask, executor: ConversationRuntimeExecutorIdentity,
                emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit): ConversationRuntimeTaskOutcome {
                check(task.id == failed.id)
                error("Original task failure")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = runtimeExecutor(coordinator, InMemoryConversationRuntimeEventBus(), runner,
            serverExecutorDescriptor("stale-incident-recovery", ConversationRuntimeCapability.entries.toSet()), scope)
        try {
            executor.start()
            assertTrue(stored.submit(failed))
            withTimeout(TEST_EVENT_TIMEOUT_MS) { persistenceFailed.await() }
            assertTrue(stored.requestInterrupt(conversationId))
            withTimeout(TEST_EVENT_TIMEOUT_MS) { recoveryStarted.await() }
            schedulingSuppressed.set(true)
            stored.abort(conversationId)
            assertTrue(stored.submit(replacement))
            val otherOwner = ConversationRuntimeExecutorIdentity.Server(ConversationRuntimeServerSessionId("replacement-owner"))
            val claimedReplacement = assertNotNull(stored.claimDeliveredTask(conversationId, replacement.id, otherOwner,
                replacement.requirements.capabilities, emptySet()))
            assertTrue(stored.markActiveTaskStarted(conversationId, replacement.id, otherOwner, Clock.System.now()))
            releaseRecovery.complete(Unit)
            withTimeout(TEST_EVENT_TIMEOUT_MS) { recoveryReturned.await() }
            val snapshot = stored.schedulingSnapshot(conversationId)
            assertEquals(claimedReplacement, snapshot.activeTask)
            assertEquals(otherOwner, snapshot.state?.activeExecutor)
            assertTrue(snapshot.incidents.isEmpty())
            assertEquals(2, attempts.get())
        } finally {
            releaseRecovery.complete(Unit)
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `interrupt recovers delivery incident persistence before the task starts`() = runBlocking {
        val stored = InMemoryConversationRuntimeCoordinator()
        val failedWrite = CompletableDeferred<Unit>()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val coordinator = object : ConversationRuntimeCoordinator by stored {
            override suspend fun recordClaimedTaskDeliveryFailure(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                executor: ConversationRuntimeExecutorIdentity, message: String, errorType: String?): ConversationRuntimeTaskIncident? {
                if (attempts.incrementAndGet() == 1) {
                    failedWrite.complete(Unit)
                    error("Synthetic database failure")
                }
                return stored.recordClaimedTaskDeliveryFailure(conversationId, taskId, executor, message, errorType)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runner = ControllableTaskRunner()
        val executor = runtimeExecutor(coordinator, InMemoryConversationRuntimeEventBus(), runner,
            serverExecutorDescriptor("failed-delivery", ConversationRuntimeCapability.entries.toSet()), scope,
            aiConfigurationService = TestAiConfigurationService(IllegalArgumentException("Original preparation failure")))
        val task = runtimeAgentInvocationTask(userMessage("unstarted-task"))
        val queued = runtimeAgentInvocationTask(userMessage("queued-after-preparation"), QueuedMessagePlacement.AFTER_TOOL_RESULT)
        try {
            executor.start()
            assertTrue(stored.submit(task))
            withTimeout(TEST_EVENT_TIMEOUT_MS) { failedWrite.await() }
            assertTrue(stored.submit(queued))
            assertTrue(stored.requestInterrupt(conversationId))
            waitUntil { stored.schedulingSnapshot(conversationId).activeTask == null }
            val snapshot = stored.schedulingSnapshot(conversationId)
            assertEquals(listOf(queued.copy(placement = QueuedMessagePlacement.END_OF_TURN)), snapshot.pendingTasks)
            assertEquals(ConversationExecutionState.ControlState.PAUSED, snapshot.state?.controlState)
            assertEquals(ConversationRuntimeTaskIncident.Kind.DELIVERY_FAILED, snapshot.incidents.single().kind)
            assertEquals("Original preparation failure", snapshot.incidents.single().message)
            assertNull(snapshot.incidents.single().executionStartedAt)
            assertNull(withTimeoutOrNull(100) { runner.awaitStarted() })
        } finally {
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `failed abort is recovered through a guarded incident transition`() = runBlocking {
        val stored = InMemoryConversationRuntimeCoordinator()
        val coordinator = object : ConversationRuntimeCoordinator by stored {
            override suspend fun abort(conversationId: Conversation.Id) = error("Synthetic abort persistence failure")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runner = ControllableTaskRunner()
        val executor = runtimeExecutor(coordinator, InMemoryConversationRuntimeEventBus(), runner,
            serverExecutorDescriptor("failed-abort", ConversationRuntimeCapability.entries.toSet()), scope)
        val task = runtimeAgentInvocationTask(userMessage("interrupted-task"))
        val queued = runtimeAgentInvocationTask(userMessage("queued-after-interrupt"), QueuedMessagePlacement.AFTER_TOOL_RESULT)
        try {
            executor.start()
            assertTrue(stored.submit(task))
            assertEquals(task.id, runner.awaitStarted().id)
            assertTrue(stored.submit(queued))
            assertTrue(stored.requestInterrupt(conversationId))
            waitUntil { stored.schedulingSnapshot(conversationId).activeTask == null }
            val snapshot = stored.schedulingSnapshot(conversationId)
            assertEquals(listOf(queued.copy(placement = QueuedMessagePlacement.END_OF_TURN)), snapshot.pendingTasks)
            assertEquals(ConversationExecutionState.ControlState.PAUSED, snapshot.state?.controlState)
            assertEquals(task.id, snapshot.incidents.single().task.id)
            assertEquals(ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN, snapshot.incidents.single().kind)
            assertNull(withTimeoutOrNull(100) { runner.awaitStarted() })
        } finally {
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `incident write acknowledgement failure leaves the newer live task untouched`() = runBlocking {
        val stored = InMemoryConversationRuntimeCoordinator()
        val successorStarted = CompletableDeferred<Unit>()
        val releaseSuccessor = CompletableDeferred<Unit>()
        val releaseAcknowledgement = CompletableDeferred<Unit>()
        val acknowledgementFailed = CompletableDeferred<Unit>()
        val ownershipChecked = CompletableDeferred<Unit>()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val coordinator = object : ConversationRuntimeCoordinator by stored {
            override suspend fun confirmActiveTaskOwner(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                executor: ConversationRuntimeExecutorIdentity): Boolean =
                stored.confirmActiveTaskOwner(conversationId, taskId, executor).also { ownershipChecked.complete(Unit) }
            override suspend fun markActiveTaskInDoubt(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                executor: ConversationRuntimeExecutorIdentity, message: String, errorType: String?): ConversationRuntimeTaskIncident? {
                attempts.incrementAndGet()
                stored.markActiveTaskInDoubt(conversationId, taskId, executor, message, errorType)
                releaseAcknowledgement.await()
                acknowledgementFailed.complete(Unit)
                error("Synthetic lost commit acknowledgement")
            }
        }
        val runner = object : ConversationRuntimeTaskRunner {
            override suspend fun runRuntimeTask(task: ConversationRuntimeTask, executor: ConversationRuntimeExecutorIdentity,
                emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit): ConversationRuntimeTaskOutcome {
                if (task.payload is ConversationRuntimeTask.Payload.ExecutionIncident) {
                    successorStarted.complete(Unit)
                    releaseSuccessor.await()
                    return ConversationRuntimeTaskOutcome.CompleteTurn
                }
                throw IllegalArgumentException("Original task failure")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val eventBus = InMemoryConversationRuntimeEventBus()
        val subscription = eventBus.subscribe(conversationId)
        val executor = runtimeExecutor(coordinator, eventBus, runner,
            serverExecutorDescriptor("lost-acknowledgement", ConversationRuntimeCapability.entries.toSet()), scope)
        val task = runtimeAgentInvocationTask(userMessage("failed-before-successor"))
        try {
            executor.start()
            assertTrue(coordinator.submit(task))
            withTimeout(TEST_EVENT_TIMEOUT_MS) { successorStarted.await() }
            val successor = assertNotNull(stored.schedulingSnapshot(conversationId).activeTask)
            assertTrue(successor.payload is ConversationRuntimeTask.Payload.ExecutionIncident)
            releaseAcknowledgement.complete(Unit)
            withTimeout(TEST_EVENT_TIMEOUT_MS) { acknowledgementFailed.await(); ownershipChecked.await() }
            assertTrue(coordinator.requestPause(conversationId))
            val state = assertNotNull(stored.find(conversationId))
            assertEquals(successor.id, state.activeTaskId)
            assertEquals(executor.identity, state.activeExecutor)
            assertNull(withTimeoutOrNull(100) {
                subscription.events.first { it is ConversationRuntimeEvent.ExecutionFailed && it.failureType == "INCIDENT_PERSISTENCE_FAILED" }
            })
            releaseSuccessor.complete(Unit)
            waitUntil { stored.schedulingSnapshot(conversationId).activeTask == null }
            assertEquals(1, attempts.get())
            assertEquals("Original task failure", stored.schedulingSnapshot(conversationId).incidents.single().message)
        } finally {
            releaseAcknowledgement.complete(Unit)
            releaseSuccessor.complete(Unit)
            subscription.close()
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `incident continuation can start before failed-task persistence returns`() = runBlocking {
        for (cancelled in listOf(false, true)) {
            val stored = InMemoryConversationRuntimeCoordinator()
            val transitionPersisted = CompletableDeferred<Unit>()
            val releaseTransition = CompletableDeferred<Unit>()
            val incidentStarted = CompletableDeferred<Unit>()
            val coordinator = object : ConversationRuntimeCoordinator by stored {
                override suspend fun markActiveTaskInDoubt(conversationId: Conversation.Id, taskId: ConversationRuntimeTask.Id,
                    executor: ConversationRuntimeExecutorIdentity, message: String, errorType: String?): ConversationRuntimeTaskIncident? {
                    val incident = stored.markActiveTaskInDoubt(conversationId, taskId, executor, message, errorType)
                    transitionPersisted.complete(Unit)
                    releaseTransition.await()
                    return incident
                }
            }
            val attempts = java.util.concurrent.atomic.AtomicInteger()
            val runner = object : ConversationRuntimeTaskRunner {
                override suspend fun runRuntimeTask(task: ConversationRuntimeTask, executor: ConversationRuntimeExecutorIdentity,
                    emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit): ConversationRuntimeTaskOutcome {
                    if (task.payload is ConversationRuntimeTask.Payload.ExecutionIncident) {
                        incidentStarted.complete(Unit)
                        return ConversationRuntimeTaskOutcome.CompleteTurn
                    }
                    attempts.incrementAndGet()
                    if (cancelled) throw kotlinx.coroutines.CancellationException("Synthetic task cancellation")
                    error("Synthetic task failure")
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val executor = runtimeExecutor(coordinator, InMemoryConversationRuntimeEventBus(), runner,
                serverExecutorDescriptor("incident-handoff-$cancelled", ConversationRuntimeCapability.entries.toSet()), scope)
            val task = runtimeAgentInvocationTask(userMessage("incident-handoff"))
            try {
                executor.start()
                assertTrue(coordinator.submit(task))
                withTimeout(TEST_EVENT_TIMEOUT_MS) {
                    transitionPersisted.await()
                    incidentStarted.await()
                }
                assertFalse(releaseTransition.isCompleted)
                assertEquals(1, attempts.get(), "A failed action must not be rerun")
                assertEquals(task.id, stored.schedulingSnapshot(conversationId).incidents.single().task.id)
                releaseTransition.complete(Unit)
                waitUntil { stored.find(conversationId) == null }
            } finally {
                releaseTransition.complete(Unit)
                executor.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun `background completion and failure drain existing overflow without another worker event`() = runBlocking {
        for (failFirst in listOf(false, true)) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val coordinator = InMemoryConversationRuntimeCoordinator()
            val eventBus = InMemoryConversationRuntimeEventBus()
            val dispatcher = ConversationRuntimeDispatcher(coordinator, eventBus,
                testConversationRuntimeStateSyncService(coordinator), acceptingArtifactReferenceValidator)
            val lifecycle = BackgroundActivityLifecycleApplicationService(
                object : com.gromozeka.domain.service.CommandTaskLifecycleEventStream {
                    override val events = kotlinx.coroutines.flow.emptyFlow<com.gromozeka.domain.service.CommandTaskLifecycleEvent>()
                },
                object : com.gromozeka.domain.service.CommandMonitorLifecycleEventStream {
                    override val events = kotlinx.coroutines.flow.emptyFlow<com.gromozeka.domain.service.CommandMonitorLifecycleEvent>()
                }, coordinator, dispatcher, scope, TestBackgroundActivityOrigins(),
            )
            val completions = BackgroundActivityCompletionApplicationService(coordinator,
                object : com.gromozeka.domain.repository.BackgroundActivityOriginRepository {
                    override suspend fun bindWhileRequestPending(origin: com.gromozeka.domain.repository.BackgroundActivityOrigin,
                        at: kotlin.time.Instant) = error("No command launches in this notification test")
                    override suspend fun find(conversationId: Conversation.Id,
                        keys: Set<com.gromozeka.domain.repository.BackgroundActivityOrigin.Key>) =
                        emptyMap<com.gromozeka.domain.repository.BackgroundActivityOrigin.Key, com.gromozeka.domain.repository.BackgroundActivityOrigin>()
                }, BackgroundActivityContinuationPolicy { _, _ -> false })
            val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
            repeat(20) { index ->
                val at = kotlin.time.Instant.fromEpochMilliseconds(index.toLong())
                coordinator.upsertCommandTask(CommandTask(
                    CommandTask.Id("command-$index"), conversationId, ConversationRuntimeWorkerId("worker"), WorkspaceMount.Id("mount"),
                    agentDefinitionId, command = "not executed", workingDirectory = "/tmp", status = CommandTask.Status.COMPLETED,
                    processId = 1, processStartedAt = at, outputFile = "/tmp/not-opened", outputBytes = 0, exitCode = 0,
                    createdAt = at, updatedAt = at, completedAt = at, completionNotificationRequestedAt = at,
                ))
            }
            val runner = object : ConversationRuntimeTaskRunner {
                override suspend fun runRuntimeTask(task: ConversationRuntimeTask, executor: ConversationRuntimeExecutorIdentity,
                    emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit): ConversationRuntimeTaskOutcome {
                    when (val payload = task.payload) {
                        is ConversationRuntimeTask.Payload.BackgroundActivityCompletion -> {
                            attempts += payload.sourceKey
                            if (failFirst && payload.sourceKey == "command-task:command-0") {
                                error("Synthetic notification failure")
                            }
                            val batch = completions.prepareBatch(conversationId, payload.sourceKey)
                            assertFalse(batch.isEmpty)
                            return ConversationRuntimeTaskOutcome.CompleteBackgroundDelivery(listOf(batch.receipt))
                        }
                        is ConversationRuntimeTask.Payload.ExecutionIncident -> Unit
                        else -> error("Unexpected runtime task: ${task.payload}")
                    }
                    return ConversationRuntimeTaskOutcome.CompleteTurn
                }
            }
            val executor = runtimeExecutor(coordinator, eventBus, runner,
                serverExecutorDescriptor("delivery-drain-$failFirst", setOf(ConversationRuntimeCapability.CONVERSATION_TURN)),
                scope, backgroundActivityLifecycle = lifecycle)
            try {
                lifecycle.start()
                executor.start()
                waitUntil {
                    coordinator.findCommandTasks(conversationId).count { it.completionNotificationDeliveredAt != null } ==
                        (if (failFirst) 19 else 20) && coordinator.find(conversationId) == null
                }
                assertEquals(if (failFirst) 3 else 2, attempts.size)
                assertEquals(1, attempts.count { it == "command-task:command-0" })
                assertEquals(if (failFirst) 1 else 0, coordinator.schedulingSnapshot(conversationId).incidents.size)
                if (failFirst) assertNull(coordinator.findCommandTask(conversationId, CommandTask.Id("command-0"))?.completionNotificationDeliveredAt)
                lifecycle.reconcileAll()
                delay(400)
                assertEquals(if (failFirst) 3 else 2, attempts.size)
            } finally {
                executor.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun `plain message post creates a non-AI runtime task`() = runBlocking {
        val stored = InMemoryConversationRuntimeCoordinator()
        val beforeCompletionRecorded = CompletableDeferred<Unit>()
        val allowCompletionRecorded = CompletableDeferred<Unit>()
        val coordinator = object : ConversationRuntimeCoordinator by stored {
            override suspend fun recordEvent(event: ConversationRuntimeEvent): com.gromozeka.domain.service.ConversationRuntimeEventLogEntry {
                if (event is ConversationRuntimeEvent.ExecutionCompleted) {
                    beforeCompletionRecorded.complete(Unit)
                    allowCompletionRecorded.await()
                }
                return stored.recordEvent(event)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val eventBus = InMemoryConversationRuntimeEventBus()
        val dispatcher = ConversationRuntimeDispatcher(coordinator, eventBus,
            testConversationRuntimeStateSyncService(coordinator), acceptingArtifactReferenceValidator)
        val runner = ControllableTaskRunner { task ->
            if (task.payload is ConversationRuntimeTask.Payload.PostMessage) {
                ConversationRuntimeTaskOutcome.CompleteWithoutNotification
            } else {
                ConversationRuntimeTaskOutcome.CompleteTurn
            }
        }
        val executor = runtimeExecutor(coordinator, eventBus, runner,
            serverExecutorDescriptor("plain-message-completion", setOf(ConversationRuntimeCapability.CONVERSATION_TURN)), scope)
        try {
            executor.start()
            assertTrue(
                dispatcher.submitMessage(
                    conversationId,
                    userMessage("plain-message"),
                    null,
                    MessageDelivery.QUEUE,
                )
            )
            val task = runner.awaitStarted()
            assertTrue(task.payload is ConversationRuntimeTask.Payload.PostMessage)
            assertEquals(setOf(ConversationRuntimeCapability.CONVERSATION_TURN), task.requirements.capabilities)
            runner.releaseCurrentTask()
            withTimeout(TEST_EVENT_TIMEOUT_MS) { beforeCompletionRecorded.await() }
            assertNull(stored.find(conversationId))
            assertTrue(stored.listEventLogEntries(conversationId, null, 100)
                .none { it.event is ConversationRuntimeEvent.ExecutionCompleted })
            allowCompletionRecorded.complete(Unit)
            waitUntil {
                stored.listEventLogEntries(conversationId, null, 100)
                    .any { it.event is ConversationRuntimeEvent.ExecutionCompleted }
            }
            val completed = stored.listEventLogEntries(conversationId, null, 100)
                .map { it.event }
                .filterIsInstance<ConversationRuntimeEvent.ExecutionCompleted>()
                .single()
            assertFalse(completed.shouldNotifyUser)
        } finally {
            allowCompletionRecorded.complete(Unit)
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `history mutation runs after active conversation task and publishes completion`() = runBlocking {
        val runner = ControllableTaskRunner { task ->
            if (task.payload is ConversationRuntimeTask.Payload.HistoryMutation) {
                ConversationRuntimeTaskOutcome.HistoryChanged(ConversationHistoryMutationKind.EDIT)
            } else {
                ConversationRuntimeTaskOutcome.CompleteTurn
            }
        }
        val harness = dispatcherHarness(runner = runner)
        try {
            val activeMessage = userMessage("active-message")
            assertTrue(harness.dispatcher.submitMessage(conversationId, activeMessage, agentDefinitionId, MessageDelivery.QUEUE))
            assertEquals(activeMessage.id.value, harness.runner.awaitStarted().id.value)

            val mutationTaskId = ConversationRuntimeTask.Id("history-edit-1")
            assertTrue(
                harness.dispatcher.submitHistoryMutation(
                    conversationId = conversationId,
                    taskId = mutationTaskId,
                    mutation = ConversationHistoryMutation.Edit(
                        messageId = activeMessage.id,
                        newContent = listOf(Conversation.Message.ContentItem.UserMessage("Edited")),
                    ),
                    actorUserId = User.Id("user-1"),
                    expectedThreadId = Conversation.Thread.Id("thread-1"),
                )
            )
            assertNull(withTimeoutOrNull(350) { harness.runner.awaitStarted() })

            harness.runner.releaseCurrentTask()
            assertEquals(mutationTaskId, harness.runner.awaitStarted().id)
            harness.runner.releaseCurrentTask()
            waitUntil { harness.coordinator.find(conversationId) == null }

            val events = harness.coordinator.listEventLogEntries(conversationId, null, 100).map { it.event }
            assertTrue(
                events.any {
                    it is ConversationRuntimeEvent.HistoryChanged &&
                        it.taskId == mutationTaskId &&
                        it.kind == ConversationHistoryMutationKind.EDIT
                }
            )
            assertEquals(false, events.filterIsInstance<ConversationRuntimeEvent.ExecutionCompleted>().last().shouldNotifyUser)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `history mutation application waits for durable actor result`() = runBlocking {
        val runner = ControllableTaskRunner {
            ConversationRuntimeTaskOutcome.HistoryChanged(ConversationHistoryMutationKind.DELETE)
        }
        val harness = dispatcherHarness(runner = runner)
        val historyService = ConversationHistoryRuntimeApplicationService(
            runtimeDispatcher = harness.dispatcher,
            runtimeCoordinator = harness.coordinator,
            conversations = conversationDomainService(),
        )
        try {
            val taskId = ConversationRuntimeTask.Id("history-delete-1")
            val result = async {
                historyService.deleteMessages(
                    actorUser = actorUser(),
                    taskId = taskId,
                    conversationId = conversationId,
                    messageIds = listOf(Conversation.Message.Id("message-1")),
                )
            }

            assertEquals(taskId, harness.runner.awaitStarted().id)
            assertFalse(result.isCompleted)
            harness.runner.releaseCurrentTask()
            result.await()
        } finally {
            harness.close()
        }
    }

    @Test
    fun `history mutation application waits for an already accepted task with the same id`() = runBlocking {
        val runner = ControllableTaskRunner {
            ConversationRuntimeTaskOutcome.HistoryChanged(ConversationHistoryMutationKind.DELETE)
        }
        val harness = dispatcherHarness(runner = runner)
        val historyService = ConversationHistoryRuntimeApplicationService(
            runtimeDispatcher = harness.dispatcher,
            runtimeCoordinator = harness.coordinator,
            conversations = conversationDomainService(),
        )
        try {
            val taskId = ConversationRuntimeTask.Id("history-delete-retry-1")
            assertTrue(
                harness.dispatcher.submitHistoryMutation(
                    conversationId = conversationId,
                    taskId = taskId,
                    mutation = ConversationHistoryMutation.Delete(
                        messageIds = listOf(Conversation.Message.Id("message-1")),
                    ),
                    actorUserId = User.Id("user-1"),
                    expectedThreadId = Conversation.Thread.Id("thread-1"),
                )
            )
            assertEquals(taskId, harness.runner.awaitStarted().id)

            val retriedResult = async {
                historyService.deleteMessages(
                    actorUser = actorUser(),
                    taskId = taskId,
                    conversationId = conversationId,
                    messageIds = listOf(Conversation.Message.Id("message-1")),
                )
            }
            assertFalse(retriedResult.isCompleted)

            harness.runner.releaseCurrentTask()
            withTimeout(TEST_EVENT_TIMEOUT_MS) { retriedResult.await() }
        } finally {
            harness.close()
        }
    }

    @Test
    fun `history retry does not miss completion published after its initial lookup`() = runBlocking {
        val delegate = InMemoryConversationRuntimeCoordinator()
        val taskId = ConversationRuntimeTask.Id("history-lookup-cursor-race")
        var publishAfterLookup = false
        val coordinator = object : ConversationRuntimeCoordinator by delegate {
            override suspend fun findHistoryChanged(
                conversationId: Conversation.Id,
                requestedTaskId: ConversationRuntimeTask.Id,
            ): ConversationRuntimeEvent.HistoryChanged? {
                val result = delegate.findHistoryChanged(conversationId, requestedTaskId)
                if (publishAfterLookup && requestedTaskId == taskId) {
                    publishAfterLookup = false
                    // The lookup returned no result, but completion is published before
                    // its caller can capture a new cursor. The waiter must not skip it.
                    delegate.recordEvent(ConversationRuntimeEvent.HistoryChanged(
                        conversationId, taskId, ConversationHistoryMutationKind.DELETE,
                    ))
                }
                return result
            }
        }
        val dispatcher = ConversationRuntimeDispatcher(
            coordinator, InMemoryConversationRuntimeEventBus(),
            testConversationRuntimeStateSyncService(delegate), acceptingArtifactReferenceValidator,
        )
        val ids = listOf(Conversation.Message.Id("message-1"))
        assertTrue(dispatcher.submitHistoryMutation(
            conversationId, taskId, ConversationHistoryMutation.Delete(ids), actorUser().id,
            Conversation.Thread.Id("thread-1"),
        ))
        val descriptor = serverExecutorDescriptor(
            "history-race-test", setOf(ConversationRuntimeCapability.CONVERSATION_TURN),
        )
        assertNotNull(delegate.claimDeliveredTask(
            conversationId, taskId, descriptor.identity, descriptor.capabilities, emptySet(),
        ))
        assertTrue(delegate.markActiveTaskStarted(conversationId, taskId, descriptor.identity, Clock.System.now()))
        assertTrue(delegate.completeActiveTask(
            conversationId, taskId, descriptor.identity,
            ConversationRuntimeTaskOutcome.HistoryChanged(ConversationHistoryMutationKind.DELETE),
        ))
        assertNull(delegate.findHistoryChanged(conversationId, taskId))
        publishAfterLookup = true

        val history = ConversationHistoryRuntimeApplicationService(dispatcher, coordinator, conversationDomainService())
        withTimeout(TEST_EVENT_TIMEOUT_MS) {
            history.deleteMessages(actorUser(), taskId, conversationId, ids)
        }
        assertFalse(publishAfterLookup)
        assertNotNull(delegate.findHistoryChanged(conversationId, taskId))
        assertTrue(delegate.listPending(conversationId).isEmpty())
    }

    @Test
    fun `history retry waits between task completion and durable result publication`() = runBlocking {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val dispatcher = ConversationRuntimeDispatcher(coordinator, InMemoryConversationRuntimeEventBus(),
            testConversationRuntimeStateSyncService(coordinator), acceptingArtifactReferenceValidator)
        val history = ConversationHistoryRuntimeApplicationService(dispatcher, coordinator, conversationDomainService())
        val taskId = ConversationRuntimeTask.Id("history-publication-window")
        val ids = listOf(Conversation.Message.Id("message-1"))
        assertTrue(dispatcher.submitHistoryMutation(conversationId, taskId, ConversationHistoryMutation.Delete(ids), actorUser().id,
            Conversation.Thread.Id("thread-1")))
        val descriptor = serverExecutorDescriptor("history-test", setOf(ConversationRuntimeCapability.CONVERSATION_TURN))
        assertNotNull(coordinator.claimDeliveredTask(conversationId, taskId, descriptor.identity, descriptor.capabilities, emptySet()))
        assertTrue(coordinator.markActiveTaskStarted(conversationId, taskId, descriptor.identity, Clock.System.now()))
        assertTrue(coordinator.completeActiveTask(conversationId, taskId, descriptor.identity,
            ConversationRuntimeTaskOutcome.HistoryChanged(ConversationHistoryMutationKind.DELETE)))
        assertFalse(coordinator.schedulingSnapshot(conversationId).containsTask(taskId))
        assertNull(coordinator.findHistoryChanged(conversationId, taskId))
        val retry = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            history.deleteMessages(actorUser(), taskId, conversationId, ids)
        }
        assertFalse(retry.isCompleted)
        coordinator.recordEvent(ConversationRuntimeEvent.HistoryChanged(conversationId, taskId, ConversationHistoryMutationKind.DELETE))
        withTimeout(TEST_EVENT_TIMEOUT_MS) { retry.await() }
        assertTrue(coordinator.listPending(conversationId).isEmpty())
    }

    @Test
    fun `dispatcher starts idle conversation for after tool result message`() = runBlocking {
        val harness = dispatcherHarness()
        try {
            val message = userMessage("message-1")
            val actorUserId = User.Id("user-1")

            assertTrue(
                harness.dispatcher.submitMessage(
                    conversationId = conversationId,
                    message = message,
                    agentDefinitionId = agentDefinitionId,
                    delivery = MessageDelivery.STEER,
                    actorUserId = actorUserId,
                )
            )

            val startedTask = harness.runner.awaitStarted()
            assertEquals(message.id.value, startedTask.id.value)
            assertEquals(QueuedMessagePlacement.END_OF_TURN, startedTask.placement)
            assertEquals(actorUserId, startedTask.actorUserId)

            harness.runner.releaseCurrentTask()
            waitUntil { harness.coordinator.find(conversationId) == null }
        } finally {
            harness.close()
        }
    }

    @Test
    fun `dispatcher validates artifact references before persisting runtime task`() = runBlocking {
        val harness = dispatcherHarness(
            artifactReferenceValidator = ArtifactReferenceValidator { _, _ ->
                throw IllegalArgumentException("Invalid artifact reference")
            }
        )
        try {
            assertFailsWith<IllegalArgumentException> {
                harness.dispatcher.submitMessage(
                    conversationId = conversationId,
                    message = userMessage("message-invalid-artifact"),
                    agentDefinitionId = agentDefinitionId,
                    delivery = MessageDelivery.QUEUE,
                )
            }
            assertTrue(harness.coordinator.listPending(conversationId).isEmpty())
        } finally {
            harness.close()
        }
    }

    @Test
    fun `dispatcher stop preserves queued turns in paused state after active task completes`() = runBlocking {
        val harness = dispatcherHarness()
        try {
            val firstMessage = userMessage("message-1")
            val secondMessage = userMessage("message-2")

            assertTrue(harness.dispatcher.submitMessage(conversationId, firstMessage, agentDefinitionId, MessageDelivery.QUEUE))
            assertEquals(firstMessage.id.value, harness.runner.awaitStarted().id.value)

            assertTrue(
                harness.dispatcher.submitMessage(
                    conversationId = conversationId,
                    message = secondMessage,
                    agentDefinitionId = agentDefinitionId,
                    delivery = MessageDelivery.QUEUE,
                )
            )
            assertEquals(listOf(secondMessage.id.value), harness.coordinator.listPending(conversationId).map { it.id.value })

            assertTrue(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.STOP))
            assertEquals(listOf(secondMessage.id.value), harness.coordinator.listPending(conversationId).map { it.id.value })

            harness.runner.releaseCurrentTask()
            waitUntil {
                harness.coordinator.find(conversationId)?.controlState ==
                    ConversationExecutionState.ControlState.PAUSED
            }

            assertEquals(
                listOf(secondMessage.id.value),
                harness.coordinator.listPending(conversationId).map { it.id.value },
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `dispatcher pause waits before claiming the next queued turn until resume`() = runBlocking {
        val harness = dispatcherHarness()
        try {
            val firstMessage = userMessage("message-1")
            val secondMessage = userMessage("message-2")

            assertTrue(harness.dispatcher.submitMessage(conversationId, firstMessage, agentDefinitionId, MessageDelivery.QUEUE))
            assertEquals(firstMessage.id.value, harness.runner.awaitStarted().id.value)
            assertTrue(
                harness.dispatcher.submitMessage(
                    conversationId = conversationId,
                    message = secondMessage,
                    agentDefinitionId = agentDefinitionId,
                    delivery = MessageDelivery.QUEUE,
                )
            )
            assertTrue(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.PAUSE))

            harness.runner.releaseCurrentTask()
            waitUntil { harness.coordinator.find(conversationId)?.controlState?.name == "PAUSED" }
            assertNull(withTimeoutOrNull(350) { harness.runner.awaitStarted() })

            assertTrue(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.RESUME))
            assertEquals(secondMessage.id.value, harness.runner.awaitStarted().id.value)

            harness.runner.releaseCurrentTask()
            waitUntil { harness.coordinator.find(conversationId) == null }
        } finally {
            harness.close()
        }
    }

    @Test
    fun `dispatcher guarded interrupt cancels active task without response and preserves queued turns`() = runBlocking {
        val harness = dispatcherHarness()
        try {
            val firstMessage = userMessage("message-1")
            val secondMessage = userMessage("message-2")

            assertTrue(harness.dispatcher.submitMessage(conversationId, firstMessage, agentDefinitionId, MessageDelivery.QUEUE))
            val activeTask = harness.runner.awaitStarted()
            assertEquals(firstMessage.id.value, activeTask.id.value)
            assertTrue(
                harness.dispatcher.submitMessage(
                    conversationId = conversationId,
                    message = secondMessage,
                    agentDefinitionId = agentDefinitionId,
                    delivery = MessageDelivery.QUEUE,
                )
            )

            assertFalse(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.INTERRUPT,
                expectedTurnId = com.gromozeka.domain.service.ConversationRuntimeTurnId("stale")))
            assertEquals(activeTask.id, harness.coordinator.find(conversationId)?.activeTaskId)
            assertTrue(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.INTERRUPT,
                expectedTurnId = activeTask.turnId))

            waitUntil {
                harness.coordinator.find(conversationId)?.controlState ==
                    ConversationExecutionState.ControlState.PAUSED
            }
            assertEquals(
                listOf(secondMessage.id.value),
                harness.coordinator.listPending(conversationId).map { it.id.value },
            )
            assertNull(withTimeoutOrNull(350) { harness.runner.awaitStarted() })
            assertTrue(harness.coordinator.listEventLogEntries(conversationId, null, 100)
                .none { it.event is ConversationRuntimeEvent.MessageEmitted })
            assertTrue(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.RESUME))
            assertEquals(secondMessage.id.value, harness.runner.awaitStarted().id.value)
            assertFalse(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.INTERRUPT,
                expectedTurnId = activeTask.turnId))
            harness.runner.releaseCurrentTask()
            waitUntil { harness.coordinator.find(conversationId) == null }
        } finally {
            harness.close()
        }
    }

    @Test
    fun `response interrupt cancels ordinary commands but leaves visual handlers running`() = runBlocking<Unit> {
        val harness = dispatcherHarness()
        try {
            val now = Clock.System.now()
            val ordinary = CommandTask(
                id = CommandTask.Id("ordinary-command"), conversationId = conversationId,
                workerId = ConversationRuntimeWorkerId("worker-1"), workspaceMountId = WorkspaceMount.Id("mount-1"),
                command = "tail -f log", workingDirectory = "/tmp", status = CommandTask.Status.WORKING,
                processId = 100, processStartedAt = now, outputFile = "/tmp/ordinary.log", outputBytes = 0,
                createdAt = now, updatedAt = now,
            )
            val visual = ordinary.copy(id = CommandTask.Id("visual-handler"), visualId = "visual-1", command = "visual handler")
            harness.coordinator.upsertCommandTask(ordinary)
            harness.coordinator.upsertCommandTask(visual)
            assertTrue(harness.dispatcher.submitMessage(conversationId, userMessage("response-to-interrupt"), agentDefinitionId, MessageDelivery.QUEUE))
            harness.runner.awaitStarted()

            assertTrue(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.INTERRUPT))
            assertNotNull(harness.coordinator.findCommandTask(conversationId, ordinary.id)?.cancellationRequestedAt)
            assertNull(harness.coordinator.findCommandTask(conversationId, visual.id)?.cancellationRequestedAt)
            assertEquals(CommandTask.Status.WORKING, harness.coordinator.findCommandTask(conversationId, visual.id)?.status)
            waitUntil { harness.coordinator.find(conversationId)?.activeTaskId == null }

            // The dedicated command cancellation remains an explicit way to stop a handler.
            assertTrue(harness.dispatcher.cancelCommandTask(conversationId, visual.id))
            assertNotNull(harness.coordinator.findCommandTask(conversationId, visual.id)?.cancellationRequestedAt)
        } finally { harness.close() }
    }

    @Test
    fun `interrupt without an active answer does not cancel a visual-only conversation`() = runBlocking<Unit> {
        val harness = dispatcherHarness()
        try {
            val now = Clock.System.now()
            val visual = CommandTask(
                id = CommandTask.Id("idle-visual-handler"), conversationId = conversationId,
                workerId = ConversationRuntimeWorkerId("worker-1"), workspaceMountId = WorkspaceMount.Id("mount-1"),
                visualId = "visual-1", command = "visual handler", workingDirectory = "/tmp", status = CommandTask.Status.WORKING,
                processId = 101, processStartedAt = now, outputFile = "/tmp/visual.log", outputBytes = 0,
                createdAt = now, updatedAt = now,
            )
            harness.coordinator.upsertCommandTask(visual)
            assertFalse(harness.dispatcher.controlExecution(conversationId, ConversationRuntimeControlAction.INTERRUPT))
            assertNull(harness.coordinator.findCommandTask(conversationId, visual.id)?.cancellationRequestedAt)
            assertEquals(CommandTask.Status.WORKING, harness.coordinator.findCommandTask(conversationId, visual.id)?.status)
        } finally { harness.close() }
    }

    @Test
    fun `dispatcher requests cancellation for an active command monitor`() = runBlocking {
        val harness = dispatcherHarness()
        try {
            val now = Clock.System.now()
            val monitor = CommandMonitor(
                id = CommandMonitor.Id("monitor-1"),
                conversationId = conversationId,
                commandTaskId = CommandTask.Id("command-1"),
                workerId = ConversationRuntimeWorkerId("worker-1"),
                workspaceMountId = WorkspaceMount.Id("mount-1"),
                filterCommand = "grep --line-buffered READY",
                mode = CommandMonitor.Mode.CONTINUOUS,
                startFrom = CommandMonitor.StartFrom.NOW,
                status = CommandMonitor.Status.WORKING,
                sourceOutputCursor = 0,
                processId = 101,
                processStartedAt = now,
                outputFile = "/tmp/monitor-1.log",
                errorFile = "/tmp/monitor-1.err",
                outputBytes = 0,
                eventOutputCursor = 0,
                createdAt = now,
                updatedAt = now,
            )
            harness.coordinator.synchronizeCommandMonitor(monitor)

            assertTrue(harness.dispatcher.cancelCommandMonitor(conversationId, monitor.id))

            val stored = assertNotNull(
                harness.coordinator.findCommandMonitor(conversationId, monitor.id)
            )
            assertNotNull(stored.cancellationRequestedAt)
            assertEquals("Cancellation requested", stored.statusMessage)
            assertTrue(harness.dispatcher.cancelCommandMonitor(conversationId, monitor.id))
            assertFalse(
                harness.dispatcher.cancelCommandMonitor(
                    conversationId,
                    CommandMonitor.Id("missing-monitor"),
                )
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `dispatcher observes interrupt requested by another runtime node`() = runBlocking {
        val harness = dispatcherHarness()
        try {
            val firstMessage = userMessage("message-1")
            val secondMessage = userMessage("message-2")

            assertTrue(harness.dispatcher.submitMessage(conversationId, firstMessage, agentDefinitionId, MessageDelivery.QUEUE))
            assertEquals(firstMessage.id.value, harness.runner.awaitStarted().id.value)
            assertTrue(
                harness.dispatcher.submitMessage(
                    conversationId = conversationId,
                    message = secondMessage,
                    agentDefinitionId = agentDefinitionId,
                    delivery = MessageDelivery.QUEUE,
                )
            )

            assertTrue(harness.coordinator.requestInterrupt(conversationId))

            waitUntil {
                harness.coordinator.find(conversationId)?.controlState ==
                    ConversationExecutionState.ControlState.PAUSED
            }
            assertEquals(
                listOf(secondMessage.id.value),
                harness.coordinator.listPending(conversationId).map { it.id.value },
            )
            assertNull(withTimeoutOrNull(350) { harness.runner.awaitStarted() })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `executor drains durable ready work at startup`() = runBlocking {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val runner = ControllableTaskRunner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val task = runtimeAgentInvocationTask(userMessage("startup-message"))
        val executor = runtimeExecutor(
            coordinator = coordinator,
            eventBus = eventBus,
            runner = runner,
            descriptor = serverExecutorDescriptor(
                sessionId = "startup-server",
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
            ),
            scope = scope,
        )

        try {
            assertTrue(coordinator.submit(task))
            executor.start()
            assertEquals(task.id, runner.awaitStarted().id)
            runner.releaseCurrentTask()
            waitUntil { coordinator.find(conversationId) == null }
        } finally {
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `executor startup records delivery failure for old unstarted Server assignment`() = runBlocking {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val runner = ControllableTaskRunner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val oldExecutor = ConversationRuntimeExecutorIdentity.Server(
            ConversationRuntimeServerSessionId("old-server")
        )
        val task = runtimeAgentInvocationTask(userMessage("unstarted-message"))
        assertTrue(coordinator.submit(task))
        assertEquals(
            task,
            coordinator.claimDeliveredTask(
                conversationId = conversationId,
                taskId = task.id,
                executor = oldExecutor,
                executorCapabilities = task.requirements.capabilities,
                workerWorkspaceMountIds = emptySet(),
            ),
        )
        val executor = runtimeExecutor(
            coordinator = coordinator,
            eventBus = eventBus,
            runner = runner,
            descriptor = serverExecutorDescriptor(
                sessionId = "new-server",
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
            ),
            scope = scope,
        )

        try {
            executor.start()
            waitUntil { coordinator.findTaskIncident(conversationId, task.id) != null }
            assertEquals(
                ConversationRuntimeTaskIncident.Kind.DELIVERY_FAILED,
                coordinator.findTaskIncident(conversationId, task.id)?.kind,
            )
        } finally {
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `executor startup records unknown outcome for old started Server assignment`() = runBlocking {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val runner = ControllableTaskRunner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val oldExecutor = ConversationRuntimeExecutorIdentity.Server(
            ConversationRuntimeServerSessionId("old-server")
        )
        val task = runtimeAgentInvocationTask(userMessage("started-message"))
        assertTrue(coordinator.submit(task))
        assertNotNull(
            coordinator.claimDeliveredTask(
                conversationId = conversationId,
                taskId = task.id,
                executor = oldExecutor,
                executorCapabilities = task.requirements.capabilities,
                workerWorkspaceMountIds = emptySet(),
            ),
        )
        assertTrue(
            coordinator.markActiveTaskStarted(
                conversationId = conversationId,
                taskId = task.id,
                executor = oldExecutor,
                startedAt = Clock.System.now(),
            )
        )
        val executor = runtimeExecutor(
            coordinator = coordinator,
            eventBus = eventBus,
            runner = runner,
            descriptor = serverExecutorDescriptor(
                sessionId = "new-server",
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
            ),
            scope = scope,
        )

        try {
            executor.start()
            waitUntil { coordinator.findTaskIncident(conversationId, task.id) != null }
            assertEquals(
                ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN,
                coordinator.findTaskIncident(conversationId, task.id)?.kind,
            )
        } finally {
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `executor records delivery failure without running task when AI configuration refresh fails`() = runBlocking {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val runner = ControllableTaskRunner()
        val aiConfigurationService = TestAiConfigurationService(
            refreshFailure = IllegalStateException("AI catalog unavailable")
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = runtimeExecutor(
            coordinator = coordinator,
            eventBus = eventBus,
            runner = runner,
            descriptor = serverExecutorDescriptor(
                sessionId = "configuration-refresh-server",
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
            ),
            scope = scope,
            aiConfigurationService = aiConfigurationService,
        )
        val task = runtimeAgentInvocationTask(userMessage("configuration-refresh-message"))

        try {
            executor.start()
            assertTrue(coordinator.submit(task))

            aiConfigurationService.awaitRefresh()
            waitUntil { coordinator.snapshot(conversationId).incidents.isNotEmpty() }

            assertNull(withTimeoutOrNull(250) { runner.awaitStarted() })
            val snapshot = coordinator.snapshot(conversationId)
            assertEquals(
                ConversationRuntimeTaskIncident.Kind.DELIVERY_FAILED,
                snapshot.incidents.single { it.task.id == task.id }.kind,
            )
            assertNull(snapshot.activeTask)
        } finally {
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `executor cancellation records unknown outcome without retrying claimed task`() = runBlocking {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val runner = ControllableTaskRunner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = runtimeExecutor(
            coordinator = coordinator,
            eventBus = eventBus,
            runner = runner,
            descriptor = serverExecutorDescriptor(
                sessionId = "cancelled-server",
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
            ),
            scope = scope,
        )
        val task = runtimeAgentInvocationTask(userMessage("cancelled-worker-message"))

        try {
            executor.start()
            assertTrue(coordinator.submit(task))
            assertEquals(task.id, runner.awaitStarted().id)

            executor.stop()

            val snapshot = coordinator.snapshot(conversationId)
            assertNull(snapshot.activeTask)
            assertEquals(ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN, snapshot.incidents.single().kind)
            assertEquals(task.id, snapshot.incidents.single().task.id)
            assertEquals(
                ConversationRuntimeTask.Payload.ExecutionIncident(task.id),
                snapshot.pendingTasks.single().payload,
            )
        } finally {
            executor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `dispatcher replays durable runtime events for reconnecting clients`() = runBlocking {
        val harness = dispatcherHarness()
        try {
            val message = userMessage("message-1")

            assertTrue(harness.dispatcher.submitMessage(conversationId, message, agentDefinitionId, MessageDelivery.QUEUE))
            assertEquals(message.id.value, harness.runner.awaitStarted().id.value)
            harness.runner.releaseCurrentTask()
            waitUntil {
                harness.coordinator.listEventLogEntries(conversationId, afterSequence = null, limit = 4)
                    .lastOrNull()?.event is ConversationRuntimeEvent.ExecutionCompleted
            }

            val replayedEvents = withTimeout(TEST_EVENT_TIMEOUT_MS) {
                harness.dispatcher.observeConversation(conversationId, afterEventSequence = null)
                    .take(4)
                    .toList()
            }

            val reply = assertIs<ConversationRuntimeEvent.MessageEmitted>(replayedEvents[0])
            val responseCompleted = assertIs<ConversationRuntimeEvent.AgentResponseCompleted>(replayedEvents[1])
            val executionCompleted = assertIs<ConversationRuntimeEvent.ExecutionCompleted>(replayedEvents[2])
            val replayCompleted = assertIs<ConversationRuntimeEvent.ReplayCompleted>(replayedEvents[3])
            assertEquals(message.id.value, reply.taskId?.value)
            assertEquals(message.id.value, reply.turnId?.value)
            assertEquals(reply.taskId, responseCompleted.taskId)
            assertEquals(reply.turnId, responseCompleted.turnId)
            assertEquals(requireNotNull(reply.cursorSequence) + 1, responseCompleted.cursorSequence)
            assertEquals(requireNotNull(responseCompleted.cursorSequence) + 1, executionCompleted.cursorSequence)
            assertEquals(executionCompleted.cursorSequence, replayCompleted.cursorSequence)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `reconnect beyond retained events requests a history reset instead of partial replay`() = runBlocking {
        val harness = dispatcherHarness()
        try {
            repeat(10_002) {
                harness.coordinator.recordEvent(ConversationRuntimeEvent.ExecutionCompleted(conversationId, shouldNotifyUser = false))
            }
            val event = withTimeout(TEST_EVENT_TIMEOUT_MS) {
                harness.dispatcher.observeConversation(conversationId, afterEventSequence = 1).take(1).toList().single()
            }
            assertTrue(event is ConversationRuntimeEvent.ReplayCompleted)
            assertTrue(event.historyReset)
            assertEquals(10_002L, event.cursorSequence)
            val caughtUp = withTimeout(TEST_EVENT_TIMEOUT_MS) {
                harness.dispatcher.observeConversation(conversationId, afterEventSequence = 10_002).take(1).toList().single()
            }
            assertTrue(caughtUp is ConversationRuntimeEvent.ReplayCompleted)
            assertFalse(caughtUp.historyReset)
            assertEquals(10_002L, caughtUp.cursorSequence)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `runtime stays Server-owned while preserving exact workspace execution target`() = runBlocking {
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val eventBus = InMemoryConversationRuntimeEventBus()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val workspaceId = Workspace.Id("workspace-1")
        val workspaceMountId = WorkspaceMount.Id("mount-1")
        val workspaceWorkerId = ConversationRuntimeWorkerId("workspace-worker")
        val toolTarget = ConversationRuntimeTaskTarget.Worker(
            workerId = workspaceWorkerId,
            workspaceMountId = workspaceMountId,
        )
        val firstMessage = userMessage("message-1")
        val rootTask = runtimeAgentInvocationTask(firstMessage)
        val llmTask1 = runtimeLlmTask(rootTask, firstMessage.id, iteration = 1)
        val toolTask = runtimeToolTask(llmTask1, firstMessage.id, iteration = 1, target = toolTarget)
        val toolResultProcessingTask = runtimeToolResultProcessingTask(toolTask, firstMessage.id, iteration = 1)
        val llmTask2 = runtimeLlmTask(toolResultProcessingTask, firstMessage.id, iteration = 2)
        val executionOrder = Channel<Pair<ConversationRuntimeTask, ConversationRuntimeExecutorIdentity>>(Channel.UNLIMITED)
        val serverRunner = ChainedTaskRunner(executionOrder) { task ->
            when (task.id) {
                ConversationRuntimeTask.Id(firstMessage.id.value) -> ConversationRuntimeTaskOutcome.Continue(llmTask1)
                llmTask1.id -> ConversationRuntimeTaskOutcome.Continue(toolTask)
                toolTask.id -> ConversationRuntimeTaskOutcome.Continue(toolResultProcessingTask)
                toolResultProcessingTask.id -> ConversationRuntimeTaskOutcome.Continue(llmTask2)
                else -> ConversationRuntimeTaskOutcome.CompleteTurn
            }
        }
        val dispatcher = ConversationRuntimeDispatcher(
            runtimeCoordinator = coordinator,
            runtimeEventBus = eventBus,
            runtimeStateSyncService = testConversationRuntimeStateSyncService(coordinator),
            artifactReferenceValidator = acceptingArtifactReferenceValidator,
        )
        val serverExecutor = runtimeExecutor(
            coordinator = coordinator,
            eventBus = eventBus,
            runner = serverRunner,
            descriptor = serverExecutorDescriptor(
                sessionId = "server-runtime",
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
                    ConversationRuntimeCapability.TOOL_EXECUTION,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
            ),
            scope = scope,
        )

        try {
            serverExecutor.start()
            assertTrue(dispatcher.submitMessage(conversationId, firstMessage, agentDefinitionId, MessageDelivery.QUEUE))

            val executions = withTimeout(TEST_EVENT_TIMEOUT_MS) {
                List(5) { executionOrder.receive() }
            }
            assertEquals(
                listOf(
                    firstMessage.id.value,
                    llmTask1.id.value,
                    toolTask.id.value,
                    toolResultProcessingTask.id.value,
                    llmTask2.id.value,
                ),
                executions.map { it.first.id.value },
            )
            assertEquals(
                listOf("server", "server", "server", "server", "server"),
                executions.map { (_, executor) ->
                    when (executor) {
                        is ConversationRuntimeExecutorIdentity.Server -> "server"
                        is ConversationRuntimeExecutorIdentity.Worker -> executor.identity.workerId.value
                    }
                },
            )
            assertEquals(
                mapOf("tool-call-1" to toolTarget),
                (executions[2].first.payload as ConversationRuntimeTask.Payload.ToolExecution)
                    .executionTargetsByCallId,
            )
            waitUntil { coordinator.find(conversationId) == null }
        } finally {
            serverExecutor.stop()
            scope.cancel()
        }
    }

    @Test
    fun `dispatcher runs internal continuation before queued agent invocation`() = runBlocking {
        val firstMessage = userMessage("message-1")
        val secondMessage = userMessage("message-2")
        val rootTask = runtimeAgentInvocationTask(firstMessage)
        val llmTask = runtimeLlmTask(rootTask, firstMessage.id, iteration = 1)
        val coordinator = InMemoryConversationRuntimeCoordinator()
        val runner = ControllableTaskRunner { startedTask ->
            if (startedTask.id == ConversationRuntimeTask.Id(firstMessage.id.value)) {
                ConversationRuntimeTaskOutcome.Continue(llmTask)
            } else {
                ConversationRuntimeTaskOutcome.CompleteTurn
            }
        }
        val harness = dispatcherHarness(
            coordinator = coordinator,
            runner = runner,
            executorCapabilities = setOf(
                ConversationRuntimeCapability.CONVERSATION_TURN,
                ConversationRuntimeCapability.MEMORY_PIPELINE,
                ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
            ),
        )
        try {
            assertTrue(harness.dispatcher.submitMessage(conversationId, firstMessage, agentDefinitionId, MessageDelivery.QUEUE))
            assertEquals(firstMessage.id.value, harness.runner.awaitStarted().id.value)
            assertTrue(
                harness.dispatcher.submitMessage(
                    conversationId = conversationId,
                    message = secondMessage,
                    agentDefinitionId = agentDefinitionId,
                    delivery = MessageDelivery.QUEUE,
                )
            )

            harness.runner.releaseCurrentTask()

            assertEquals(llmTask.id.value, harness.runner.awaitStarted().id.value)
            harness.runner.releaseCurrentTask()

            assertEquals(secondMessage.id.value, harness.runner.awaitStarted().id.value)
            harness.runner.releaseCurrentTask()
            waitUntil { harness.coordinator.find(conversationId) == null }
        } finally {
            harness.close()
        }
    }

    @Test
    fun `dispatcher cannot let asynchronous memory completion overtake active turn continuation`() = runBlocking {
        val message = userMessage("message-with-asynchronous-memory")
        val rootTask = runtimeAgentInvocationTask(message)
        val llmTask = runtimeLlmTask(rootTask, message.id, iteration = 1)
        val runner = ControllableTaskRunner { startedTask ->
            if (startedTask.id == rootTask.id) {
                ConversationRuntimeTaskOutcome.Continue(llmTask)
            } else {
                ConversationRuntimeTaskOutcome.CompleteTurn
            }
        }
        val harness = dispatcherHarness(
            runner = runner,
            executorCapabilities = setOf(
                ConversationRuntimeCapability.CONVERSATION_TURN,
                ConversationRuntimeCapability.MEMORY_PIPELINE,
                ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
            ),
        )
        try {
            assertTrue(harness.dispatcher.submitMessage(conversationId, message, agentDefinitionId, MessageDelivery.QUEUE))
            assertEquals(rootTask.id, harness.runner.awaitStarted().id)
            assertTrue(
                harness.dispatcher.submitMemoryRunCompletion(
                    conversationId = conversationId,
                    runId = MemoryRun.Id("memory-run-1"),
                    agentDefinitionId = agentDefinitionId,
                    statusToolName = "memory_run_status",
                )
            )

            harness.runner.releaseCurrentTask()

            assertEquals(llmTask.id, harness.runner.awaitStarted().id)
            harness.runner.releaseCurrentTask()

            assertEquals(
                ConversationRuntimeTask.Id("memory-run-1:conversation-delivery"),
                harness.runner.awaitStarted().id,
            )
            harness.runner.releaseCurrentTask()
            waitUntil { harness.coordinator.find(conversationId) == null }
        } finally {
            harness.close()
        }
    }

    private fun dispatcherHarness(
        coordinator: InMemoryConversationRuntimeCoordinator = InMemoryConversationRuntimeCoordinator(),
        eventBus: InMemoryConversationRuntimeEventBus = InMemoryConversationRuntimeEventBus(),
        runner: ControllableTaskRunner = ControllableTaskRunner(),
        executorCapabilities: Set<ConversationRuntimeCapability> = setOf(
            ConversationRuntimeCapability.CONVERSATION_TURN,
            ConversationRuntimeCapability.MEMORY_PIPELINE,
        ),
        aiConfigurationService: AiConfigurationService = TestAiConfigurationService(),
        artifactReferenceValidator: ArtifactReferenceValidator = acceptingArtifactReferenceValidator,
    ): DispatcherHarness {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dispatcher = ConversationRuntimeDispatcher(
            runtimeCoordinator = coordinator,
            runtimeEventBus = eventBus,
            runtimeStateSyncService = testConversationRuntimeStateSyncService(coordinator),
            artifactReferenceValidator = artifactReferenceValidator,
        )
        val executor = runtimeExecutor(
            coordinator = coordinator,
            eventBus = eventBus,
            runner = runner,
            aiConfigurationService = aiConfigurationService,
            descriptor = serverExecutorDescriptor(
                sessionId = "dispatcher-test-server",
                capabilities = executorCapabilities,
            ),
            scope = scope,
        )
        executor.start()
        return DispatcherHarness(coordinator, dispatcher, executor, runner, scope)
    }

    private fun userMessage(id: String): Conversation.Message =
        Conversation.Message(
            id = Conversation.Message.Id(id),
            conversationId = conversationId,
            role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage("Text $id")),
            createdAt = Clock.System.now(),
        )

    private fun actorUser(): User = User(
        id = User.Id("user-1"),
        identities = listOf(com.gromozeka.domain.model.UserIdentity.LocalLogin("user-1")),
        displayName = "User One",
        status = User.Status.ACTIVE,
        role = User.Role.MEMBER,
        createdAt = Clock.System.now(),
        updatedAt = Clock.System.now(),
    )

    private fun conversationDomainService(): ConversationDomainService =
        Mockito.mock(ConversationDomainService::class.java).also { service ->
            runBlocking {
                Mockito.`when`(service.findById(conversationId)).thenReturn(
                    Conversation(
                        id = conversationId,
                        projectId = Project.Id("project-1"),
                        participants = setOf(
                            Conversation.Participant.User(actorUser().id),
                            Conversation.Participant.Agent(agentDefinitionId),
                        ),
                        currentThread = Conversation.Thread.Id("thread-1"),
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now(),
                    )
                )
            }
        }

    private fun runtimeAgentInvocationTask(
        userMessage: Conversation.Message,
        placement: QueuedMessagePlacement = QueuedMessagePlacement.END_OF_TURN,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id(userMessage.id.value),
            conversationId = conversationId,
            payload = ConversationRuntimeTask.Payload.AgentInvocation(
                userMessage = userMessage,
                agentDefinitionId = agentDefinitionId,
            ),
            placement = placement,
            idempotencyKey = "conversation:${conversationId.value}:message:${userMessage.id.value}",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private fun runtimeLlmTask(
        parentTask: ConversationRuntimeTask,
        rootUserMessageId: Conversation.Message.Id,
        iteration: Int,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("${rootUserMessageId.value}:llm:$iteration"),
            conversationId = conversationId,
            turnId = parentTask.turnId,
            parentTaskId = parentTask.id,
            payload = ConversationRuntimeTask.Payload.LlmCall(
                rootUserMessageId = rootUserMessageId,
                agentDefinitionId = agentDefinitionId,
                iteration = iteration,
            ),
            placement = QueuedMessagePlacement.END_OF_TURN,
            idempotencyKey = "conversation:${conversationId.value}:runtime:${rootUserMessageId.value}:llm:$iteration",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(
                    ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private fun runtimeToolTask(
        parentTask: ConversationRuntimeTask,
        rootUserMessageId: Conversation.Message.Id,
        iteration: Int,
        target: ConversationRuntimeTaskTarget,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("${rootUserMessageId.value}:tools:$iteration"),
            conversationId = conversationId,
            turnId = parentTask.turnId,
            parentTaskId = parentTask.id,
            payload = ConversationRuntimeTask.Payload.ToolExecution(
                rootUserMessageId = rootUserMessageId,
                agentDefinitionId = agentDefinitionId,
                iteration = iteration,
                toolCalls = listOf(
                    Conversation.Message.ContentItem.ToolCall(
                        id = Conversation.Message.ContentItem.ToolCall.Id("tool-call-$iteration"),
                        call = Conversation.Message.ContentItem.ToolCall.Data(
                            name = "grz_read_file",
                            input = JsonObject(emptyMap()),
                        ),
                    )
                ),
                returnDirect = false,
                executionTargetsByCallId = mapOf("tool-call-$iteration" to target),
            ),
            placement = QueuedMessagePlacement.END_OF_TURN,
            idempotencyKey = "conversation:${conversationId.value}:runtime:${rootUserMessageId.value}:tools:$iteration",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(ConversationRuntimeCapability.TOOL_EXECUTION),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private fun runtimeToolResultProcessingTask(
        parentTask: ConversationRuntimeTask,
        rootUserMessageId: Conversation.Message.Id,
        iteration: Int,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("${rootUserMessageId.value}:tool-result-processing:$iteration"),
            conversationId = conversationId,
            turnId = parentTask.turnId,
            parentTaskId = parentTask.id,
            payload = ConversationRuntimeTask.Payload.ToolResultProcessing(
                rootUserMessageId = rootUserMessageId,
                toolResultMessageId = Conversation.Message.Id("tool-result-$iteration"),
                agentDefinitionId = agentDefinitionId,
                iteration = iteration,
                returnDirect = false,
            ),
            placement = QueuedMessagePlacement.END_OF_TURN,
            idempotencyKey =
                "conversation:${conversationId.value}:runtime:${rootUserMessageId.value}:tool-result-processing:$iteration",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private suspend fun waitUntil(predicate: suspend () -> Boolean) {
        withTimeout(TEST_EVENT_TIMEOUT_MS) {
            while (!predicate()) {
                delay(20)
            }
        }
    }

    private class DispatcherHarness(
        val coordinator: InMemoryConversationRuntimeCoordinator,
        val dispatcher: ConversationRuntimeDispatcher,
        private val executor: TestRuntimeExecutor,
        val runner: ControllableTaskRunner,
        private val scope: CoroutineScope,
    ) {
        fun close() {
            executor.stop()
            scope.cancel()
        }
    }

    private class ControllableTaskRunner(
        private val outcomeFor: suspend (ConversationRuntimeTask) -> ConversationRuntimeTaskOutcome = {
            ConversationRuntimeTaskOutcome.CompleteTurn
        },
    ) : ConversationRuntimeTaskRunner {
        private val startedTasks = Channel<ConversationRuntimeTask>(Channel.UNLIMITED)
        private val releases = Channel<Unit>(Channel.UNLIMITED)

        override suspend fun runRuntimeTask(
            task: ConversationRuntimeTask,
            executor: ConversationRuntimeExecutorIdentity,
            emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit,
        ): ConversationRuntimeTaskOutcome {
            startedTasks.send(task)
            releases.receive()
            emit(ConversationRuntimeTaskRunner.Emission.Message(Conversation.Message(
                id = Conversation.Message.Id("${task.id.value}:result"),
                conversationId = task.conversationId,
                role = Conversation.Message.Role.ASSISTANT,
                content = listOf(Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText("ok"))),
                createdAt = Clock.System.now(),
            )))
            return outcomeFor(task)
        }

        suspend fun awaitStarted(): ConversationRuntimeTask =
            withTimeout(TEST_EVENT_TIMEOUT_MS) { startedTasks.receive() }

        suspend fun releaseCurrentTask() {
            releases.send(Unit)
        }
    }

    private class ChainedTaskRunner(
        private val executionOrder: Channel<Pair<ConversationRuntimeTask, ConversationRuntimeExecutorIdentity>>,
        private val outcomeFor: suspend (ConversationRuntimeTask) -> ConversationRuntimeTaskOutcome,
    ) : ConversationRuntimeTaskRunner {
        override suspend fun runRuntimeTask(
            task: ConversationRuntimeTask,
            executor: ConversationRuntimeExecutorIdentity,
            emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit,
        ): ConversationRuntimeTaskOutcome {
            executionOrder.send(task to executor)
            return outcomeFor(task)
        }
    }

    private fun runtimeExecutor(
        coordinator: ConversationRuntimeCoordinator,
        eventBus: InMemoryConversationRuntimeEventBus,
        runner: ConversationRuntimeTaskRunner,
        descriptor: ConversationRuntimeExecutorDescriptor,
        scope: CoroutineScope,
        workspaceMounts: Map<WorkspaceMount.Id, Workspace.Id> = emptyMap(),
        aiConfigurationService: AiConfigurationService = TestAiConfigurationService(),
        backgroundActivityLifecycle: BackgroundActivityLifecycleApplicationService? = null,
    ): TestRuntimeExecutor {
        val workspaceWorkerId = when (val identity = descriptor.identity) {
            is ConversationRuntimeExecutorIdentity.Server -> "server"
            is ConversationRuntimeExecutorIdentity.Worker -> identity.identity.workerId.value
        }
        return TestRuntimeExecutor(
            delegate = ConversationRuntimeExecutor(
                runtimeCoordinator = coordinator,
                runtimeEventBus = eventBus,
                runtimeStateSyncService = testConversationRuntimeStateSyncService(coordinator),
                workspaceService = StaticWorkspaceDomainService(workspaceWorkerId, workspaceMounts),
                aiConfigurationService = aiConfigurationService,
                taskRunnerProvider = objectProvider(runner),
                descriptor = descriptor,
                parentScope = scope,
                backgroundActivityLifecycleProvider = backgroundActivityLifecycle?.let { objectProvider(it) },
            ),
            identity = descriptor.identity,
        )
    }

    private fun serverExecutorDescriptor(
        sessionId: String,
        capabilities: Set<ConversationRuntimeCapability>,
    ): ConversationRuntimeExecutorDescriptor =
        ConversationRuntimeExecutorDescriptor(
            identity = ConversationRuntimeExecutorIdentity.Server(
                ConversationRuntimeServerSessionId(sessionId)
            ),
            capabilities = capabilities,
        )

    private fun workerIdentity(workerId: ConversationRuntimeWorkerId): ConversationRuntimeWorkerIdentity =
        ConversationRuntimeWorkerIdentity(
            workerId = workerId,
            sessionId = ConversationRuntimeWorkerSessionId("${workerId.value}-session"),
        )

    private class TestRuntimeExecutor(
        private val delegate: ConversationRuntimeExecutor,
        val identity: ConversationRuntimeExecutorIdentity,
    ) {
        fun start() = delegate.start()

        fun stop() = delegate.stop()
    }

    private class TestAiConfigurationService(
        private val refreshFailure: Throwable? = null,
    ) : AiConfigurationService {
        private val refreshStarted = CompletableDeferred<Unit>()

        override val snapshotFlow: StateFlow<AiCatalogSnapshot?> = MutableStateFlow(null)
        override val snapshot: AiCatalogSnapshot
            get() = error("AI catalog snapshot is outside this test")

        override suspend fun replaceCatalog(
            catalog: AiCatalog,
            expectedRevision: Long,
            secretMutations: List<AiCatalogSecretMutation>,
        ): AiCatalogSnapshot = error("AI catalog replacement is outside this test")

        override suspend fun reload(): AiCatalogSnapshot =
            error("AI catalog reload is outside this test")

        override suspend fun refreshIfChanged() {
            refreshStarted.complete(Unit)
            refreshFailure?.let { throw it }
        }

        override fun resolveAiRuntime(selection: AiRuntimeSelection): ResolvedAiRuntime =
            error("AI runtime resolution is outside this test")

        suspend fun awaitRefresh() {
            withTimeout(TEST_EVENT_TIMEOUT_MS) {
                refreshStarted.await()
            }
        }
    }

    private class StaticWorkspaceDomainService(
        private val workerId: String,
        private val workspaceMounts: Map<WorkspaceMount.Id, Workspace.Id> = emptyMap(),
    ) : WorkspaceDomainService {
        private val now = Clock.System.now()

        override suspend fun createFilesystemWorkspace(
            projectId: Project.Id,
            name: String,
            id: Workspace.Id?,
        ): Workspace = error("Workspace creation is outside this test")

        override suspend fun createAndMountFilesystemWorkspace(
            projectId: Project.Id,
            name: String,
            workerId: String,
            rootPath: String,
            workspaceId: Workspace.Id?,
            mountId: WorkspaceMount.Id?,
        ): WorkspaceExecutionContext = error("Workspace creation is outside this test")

        override suspend fun attachFilesystem(
            workspaceId: Workspace.Id,
            workerId: String,
            rootPath: String,
            mountId: WorkspaceMount.Id?,
        ): WorkspaceExecutionContext = error("Workspace attachment is outside this test")

        override suspend fun findById(id: Workspace.Id): Workspace? = null

        override suspend fun findByProject(projectId: Project.Id): List<Workspace> = emptyList()

        override suspend fun findMount(id: WorkspaceMount.Id): WorkspaceMount? =
            mountsFor(workerId).singleOrNull { it.id == id }

        override suspend fun findMount(
            workspaceId: Workspace.Id,
            workerId: String,
        ): WorkspaceMount? =
            mountsFor(workerId).singleOrNull { it.workspaceId == workspaceId }

        override suspend fun findMounts(workspaceId: Workspace.Id): List<WorkspaceMount> =
            mountsFor(workerId).filter { it.workspaceId == workspaceId }

        override suspend fun findMountsByWorker(workerId: String): List<WorkspaceMount> =
            mountsFor(workerId)

        override suspend fun findByWorkerPath(
            projectId: Project.Id,
            workerId: String,
            rootPath: String,
        ): WorkspaceExecutionContext? = null

        override suspend fun resolveExecution(
            mountId: WorkspaceMount.Id,
        ): WorkspaceExecutionContext = error("Workspace resolution is outside this test")

        override suspend fun resolveRuntime(
            workspaceId: Workspace.Id,
            workerId: String,
        ): RuntimeEnvironmentContext.WorkspaceBound =
            error("Workspace runtime resolution is outside this test")

        private fun mountsFor(requestedWorkerId: String): List<WorkspaceMount> =
            if (requestedWorkerId == workerId) {
                workspaceMounts.map { (mountId, workspaceId) ->
                    WorkspaceMount(
                        id = mountId,
                        workspaceId = workspaceId,
                        workerId = workerId,
                        rootPath = "/workspace/${workspaceId.value}",
                        createdAt = now,
                        updatedAt = now,
                    )
                }
            } else {
                emptyList()
            }
    }

    private fun <T : Any> objectProvider(value: T): ObjectProvider<T> =
        object : ObjectProvider<T> {
            override fun getObject(): T = value
        }

}

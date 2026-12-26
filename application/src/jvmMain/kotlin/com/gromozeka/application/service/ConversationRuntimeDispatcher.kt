package com.gromozeka.application.service

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.memory.MemoryRun
import com.gromozeka.domain.service.CommandMonitor
import com.gromozeka.domain.service.CommandTask
import com.gromozeka.domain.service.ArtifactReferenceValidator
import com.gromozeka.domain.service.ConversationExecutionState
import com.gromozeka.domain.service.ConversationHistoryMutation
import com.gromozeka.domain.service.ConversationRuntimeControlAction
import com.gromozeka.domain.service.ConversationRuntimeCoordinator
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.domain.service.ConversationRuntimeEventBus
import com.gromozeka.domain.service.ConversationRuntimeStateSyncService
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeTurnId
import com.gromozeka.domain.service.ConversationRuntimeTaskRequirements
import com.gromozeka.domain.service.ConversationRuntimeTaskTarget
import com.gromozeka.domain.service.ConversationRuntimeCapability
import com.gromozeka.domain.service.QueuedMessagePlacement
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.time.Clock
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.security.MessageDigest

@Service
@ConditionalOnProperty(
    name = ["gromozeka.runtime.server.enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class ConversationRuntimeDispatcher(
    private val runtimeCoordinator: ConversationRuntimeCoordinator,
    private val runtimeEventBus: ConversationRuntimeEventBus,
    private val runtimeStateSyncService: ConversationRuntimeStateSyncService,
    private val artifactReferenceValidator: ArtifactReferenceValidator,
    private val proactiveCompactionJobs: ProactiveCompactionJobs? = null,
    private val asyncTools: com.gromozeka.domain.repository.AsyncToolOperationRepository? = null,
) {
    private val log = KLoggers.logger(this)

    suspend fun submitMessage(
        conversationId: Conversation.Id,
        message: Conversation.Message,
        agentDefinitionId: AgentDefinition.Id?,
        delivery: MessageDelivery,
        actorUserId: User.Id? = null,
        autoRespondAgentIds: Set<AgentDefinition.Id> = emptySet(),
        expectedThreadId: Conversation.Thread.Id? = null,
        acceptPreviouslySubmitted: Boolean = false,
    ): Boolean {
        require(expectedThreadId == null || agentDefinitionId != null) {
            "Expected thread binding requires an addressed agent invocation"
        }
        artifactReferenceValidator.validateReferences(conversationId, message.content)
        val task = messageSubmissionTask(
            conversationId = conversationId,
            userMessage = message,
            agentDefinitionId = agentDefinitionId,
            placement = QueuedMessagePlacement.END_OF_TURN,
            actorUserId = actorUserId,
            autoRespondAgentIds = autoRespondAgentIds,
            expectedThreadId = expectedThreadId,
        )
        val pendingTasks = runtimeCoordinator.listPending(conversationId)
        val updatesExistingTask = pendingTasks.any { it.userMessageIdOrNull() == message.id }
        val newlyAccepted = when {
            updatesExistingTask && acceptPreviouslySubmitted -> false
            updatesExistingTask -> runtimeCoordinator.updatePendingMessageSubmission(task, delivery)
            else -> runtimeCoordinator.submitMessage(task, delivery)
        }
        val accepted = newlyAccepted ||
            (acceptPreviouslySubmitted && runtimeCoordinator.submit(task, acceptPreviouslySubmitted = true))
        if (accepted) {
            publishRuntimeSnapshot(conversationId)
            log.info {
                "Runtime message submitted: conversation=${conversationId.value} message=${message.id.value} " +
                    "delivery=$delivery"
            }
        }
        return accepted
    }

    suspend fun cancelQueuedMessage(
        conversationId: Conversation.Id,
        messageId: Conversation.Message.Id,
    ): Boolean {
        val removed = runtimeCoordinator.cancelByMessageId(conversationId, messageId)
        if (removed) {
            publishRuntimeSnapshot(conversationId)
            log.info { "Cancelled runtime queued message: conversation=${conversationId.value} message=${messageId.value}" }
        }
        return removed
    }

    suspend fun controlExecution(
        conversationId: Conversation.Id,
        action: ConversationRuntimeControlAction,
        expectedTurnId: ConversationRuntimeTurnId? = null,
    ): Boolean {
        require(expectedTurnId == null || action == ConversationRuntimeControlAction.INTERRUPT)
        val cancelledCommands = if (action == ConversationRuntimeControlAction.INTERRUPT && expectedTurnId == null) {
            // Visual handlers are excluded: interrupting an answer is not closing its panels.
            runtimeCoordinator.requestCommandTaskCancellations(conversationId, Clock.System.now())
        } else {
            0
        }
        val cancelledAsync = if (action == ConversationRuntimeControlAction.INTERRUPT && expectedTurnId == null)
            asyncTools?.requestConversationCancellation(conversationId, Clock.System.now()) ?: 0 else 0
        val runtimeControlAccepted = when (action) {
            ConversationRuntimeControlAction.PAUSE -> runtimeCoordinator.requestPause(conversationId)
            ConversationRuntimeControlAction.RESUME -> runtimeCoordinator.requestResume(conversationId)
            ConversationRuntimeControlAction.STOP -> runtimeCoordinator.requestStop(conversationId)
            ConversationRuntimeControlAction.INTERRUPT -> runtimeCoordinator.requestInterrupt(conversationId, expectedTurnId)
        }
        if (action == ConversationRuntimeControlAction.STOP || action == ConversationRuntimeControlAction.INTERRUPT) {
            val preparation = runtimeCoordinator.proactiveCompaction(conversationId)
            if (preparation?.status == com.gromozeka.domain.service.ProactiveCompaction.Status.CANCELLED) {
                proactiveCompactionJobs?.cancel(conversationId, preparation.id)
            }
        }
        val accepted = runtimeControlAccepted || cancelledCommands > 0 || cancelledAsync > 0
        if (accepted) {
            publishRuntimeSnapshot(conversationId)
            log.info { "Runtime execution control accepted: conversation=${conversationId.value} action=$action" }
        } else {
            log.info { "Runtime execution control ignored without active turn: conversation=${conversationId.value} action=$action" }
        }
        return accepted
    }

    suspend fun cancelCommandTask(
        conversationId: Conversation.Id,
        taskId: CommandTask.Id,
    ): Boolean {
        val accepted = runtimeCoordinator.requestCommandTaskCancellation(
            conversationId = conversationId,
            taskId = taskId,
            requestedAt = Clock.System.now(),
        )
        if (accepted) {
            publishRuntimeSnapshot(conversationId)
        }
        return accepted
    }

    suspend fun cancelCommandMonitor(
        conversationId: Conversation.Id,
        monitorId: CommandMonitor.Id,
    ): Boolean {
        val accepted = runtimeCoordinator.requestCommandMonitorCancellation(
            conversationId = conversationId,
            monitorId = monitorId,
            requestedAt = Clock.System.now(),
        )
        if (accepted) {
            publishRuntimeSnapshot(conversationId)
        }
        return accepted
    }

    internal suspend fun importChannelMessage(channel: com.gromozeka.domain.model.ExternalConversationChannel,
        message: Conversation.Message, replaceOriginalId: Conversation.Message.Id?): Boolean {
        artifactReferenceValidator.validateReferences(message.conversationId, message.content)
        return submitChannelTask(ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("import:${message.id.value}"), conversationId = message.conversationId,
            externalChannel = channel, payload = ConversationRuntimeTask.Payload.PostMessage(message, replaceExternalOriginalId = replaceOriginalId),
            placement = QueuedMessagePlacement.END_OF_TURN, idempotencyKey = "channel:import:${message.id.value}",
            requirements = ConversationRuntimeTaskRequirements(setOf(ConversationRuntimeCapability.CONVERSATION_TURN), ConversationRuntimeTaskTarget.Server),
            createdAt = message.createdAt,
        ))
    }

    internal suspend fun invokeChannelAgent(channel: com.gromozeka.domain.model.ExternalConversationChannel,
        conversationId: Conversation.Id, rootMessageId: Conversation.Message.Id, agentId: AgentDefinition.Id,
        actorUserId: User.Id, invocationId: String): Boolean = submitChannelTask(ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id(invocationId), conversationId = conversationId, actorUserId = actorUserId,
            externalChannel = channel, payload = ConversationRuntimeTask.Payload.AgentResponse(rootMessageId, agentId),
            placement = QueuedMessagePlacement.END_OF_TURN, idempotencyKey = "channel:invoke:$invocationId",
            requirements = ConversationRuntimeTaskRequirements(setOf(ConversationRuntimeCapability.CONVERSATION_TURN,
                ConversationRuntimeCapability.MEMORY_PIPELINE), ConversationRuntimeTaskTarget.Server), createdAt = Clock.System.now(),
        ))

    internal suspend fun submitHistoryMutation(
        conversationId: Conversation.Id,
        taskId: ConversationRuntimeTask.Id,
        mutation: ConversationHistoryMutation,
        actorUserId: User.Id,
        expectedThreadId: Conversation.Thread.Id,
    ): Boolean {
        val capabilities = when (mutation) {
            is ConversationHistoryMutation.Edit,
            is ConversationHistoryMutation.Delete,
            -> setOf(ConversationRuntimeCapability.CONVERSATION_TURN)

            is ConversationHistoryMutation.Compact ->
                if (mutation.strategy == com.gromozeka.domain.model.SquashType.CONCATENATE) {
                    setOf(ConversationRuntimeCapability.CONVERSATION_TURN)
                } else {
                    setOf(
                        ConversationRuntimeCapability.CONVERSATION_TURN,
                        ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
                    )
                }
        }
        return submitRuntimeTask(
            ConversationRuntimeTask(
                id = taskId,
                conversationId = conversationId,
                actorUserId = actorUserId,
                payload = ConversationRuntimeTask.Payload.HistoryMutation(mutation, expectedThreadId),
                placement = QueuedMessagePlacement.END_OF_TURN,
                idempotencyKey = "conversation:${conversationId.value}:history:${taskId.value}",
                requirements = ConversationRuntimeTaskRequirements(
                    capabilities = capabilities,
                    target = ConversationRuntimeTaskTarget.Server,
                ),
                createdAt = Clock.System.now(),
            ),
            // A completed task can briefly precede its durable HistoryChanged event.
            // A retry must keep waiting for that result, not be rejected in this window.
            acceptPreviouslySubmitted = true,
        )
    }

    suspend fun submitMemoryRunCompletion(
        conversationId: Conversation.Id,
        runId: MemoryRun.Id,
        agentDefinitionId: AgentDefinition.Id,
        statusToolName: String,
        actorUserId: User.Id? = null,
    ): Boolean =
        submitRuntimeTask(
            ConversationRuntimeTask(
                id = ConversationRuntimeTask.Id("${runId.value}:conversation-delivery"),
                conversationId = conversationId,
                actorUserId = actorUserId,
                payload = ConversationRuntimeTask.Payload.MemoryRunCompletion(
                    runId = runId,
                    agentDefinitionId = agentDefinitionId,
                    statusToolName = statusToolName,
                ),
                placement = QueuedMessagePlacement.END_OF_TURN,
                idempotencyKey = "conversation:${conversationId.value}:memory-run:${runId.value}:delivery",
                requirements = ConversationRuntimeTaskRequirements(
                    capabilities = setOf(
                        ConversationRuntimeCapability.CONVERSATION_TURN,
                        ConversationRuntimeCapability.MEMORY_PIPELINE,
                    ),
                    target = ConversationRuntimeTaskTarget.Server,
                ),
                createdAt = Clock.System.now(),
            )
        )

    suspend fun submitBackgroundActivityCompletion(
        conversationId: Conversation.Id,
        sourceKey: String,
        agentDefinitionId: AgentDefinition.Id,
        actorUserId: com.gromozeka.domain.model.User.Id?,
        externalChannel: com.gromozeka.domain.model.ExternalConversationChannel? = null,
    ): Boolean =
        submitRuntimeTask(
            ConversationRuntimeTask(
                id = ConversationRuntimeTask.Id("background-activity:${stableIdentifier(sourceKey)}"),
                conversationId = conversationId,
                actorUserId = actorUserId,
                externalChannel = externalChannel,
                payload = ConversationRuntimeTask.Payload.BackgroundActivityCompletion(
                    sourceKey = sourceKey,
                ),
                placement = QueuedMessagePlacement.END_OF_TURN,
                idempotencyKey =
                    "conversation:${conversationId.value}:background-activity:$sourceKey",
                requirements = ConversationRuntimeTaskRequirements(
                    capabilities = setOf(ConversationRuntimeCapability.CONVERSATION_TURN),
                    target = ConversationRuntimeTaskTarget.Server,
                ),
                createdAt = Clock.System.now(),
            ),
            backgroundActivityAgentId = agentDefinitionId,
        )

    private fun stableIdentifier(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }

    suspend fun publishSnapshot(conversationId: Conversation.Id) {
        publishRuntimeSnapshot(conversationId)
    }

    fun observeConversation(
        conversationId: Conversation.Id,
        afterEventSequence: Long? = null,
    ): Flow<ConversationRuntimeEvent> = flow {
        val subscription = runtimeEventBus.subscribe(conversationId)
        try {
            var emittedEventSequence = afterEventSequence ?: 0L
            val firstMissing = afterEventSequence?.let {
                runtimeCoordinator.listEventLogEntries(conversationId, it, 1).firstOrNull()?.sequence
            }
            val historyReset = firstMissing != null && firstMissing > emittedEventSequence + 1
            if (historyReset) emittedEventSequence = runtimeCoordinator.lastEventSequence(conversationId)
            replayRuntimeEvents(conversationId, if (historyReset) emittedEventSequence else afterEventSequence) { event ->
                event.cursorSequence?.let { emittedEventSequence = maxOf(emittedEventSequence, it) }
                emit(event)
            }
            emit(ConversationRuntimeEvent.ReplayCompleted(conversationId, emittedEventSequence, historyReset))
            subscription.events.collect { event ->
                val cursorSequence = event.cursorSequence
                if (cursorSequence != null &&
                    cursorSequence <= emittedEventSequence
                ) {
                    return@collect
                }
                cursorSequence?.let { emittedEventSequence = maxOf(emittedEventSequence, it) }
                emit(event)
            }
        } finally {
            subscription.close()
        }
    }

    private suspend fun submitRuntimeTask(
        task: ConversationRuntimeTask,
        acceptPreviouslySubmitted: Boolean = false,
        backgroundActivityAgentId: AgentDefinition.Id? = null,
    ): Boolean {
        val accepted = when {
            backgroundActivityAgentId != null -> runtimeCoordinator.submitBackgroundActivity(task, backgroundActivityAgentId)
            else -> runtimeCoordinator.submit(task, acceptPreviouslySubmitted)
        }
        if (accepted) {
            publishRuntimeSnapshot(task.conversationId)
        }
        return accepted
    }

    private suspend fun submitChannelTask(task: ConversationRuntimeTask): Boolean {
        if (!runtimeCoordinator.submit(task, acceptPreviouslySubmitted = true)) {
            throw com.gromozeka.domain.service.ExternalConversationIngressDeferred()
        }
        publishRuntimeSnapshot(task.conversationId)
        return true
    }

    private suspend fun publishRuntimeSnapshot(conversationId: Conversation.Id) {
        runtimeStateSyncService.invalidate(conversationId)
    }

    private suspend fun publishRuntimeEvent(event: ConversationRuntimeEvent) {
        val logEntry = runtimeCoordinator.recordEvent(event)
        publishLiveRuntimeEvent(event.withCursorSequence(logEntry.sequence))
    }

    private suspend fun publishLiveRuntimeEvent(event: ConversationRuntimeEvent): Boolean =
        try {
            runtimeEventBus.publish(event)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.warn(error) {
                "Failed to publish live runtime event; durable cursor replay will recover it: " +
                    "conversation=${event.conversationId.value} event=${event::class.simpleName} error=${error.message}"
            }
            false
        }

    private suspend fun replayRuntimeEvents(
        conversationId: Conversation.Id,
        afterEventSequence: Long?,
        emitEvent: suspend (ConversationRuntimeEvent) -> Unit,
    ) {
        var cursor = afterEventSequence
        while (true) {
            val entries = runtimeCoordinator.listEventLogEntries(
                conversationId = conversationId,
                afterSequence = cursor,
                limit = EVENT_REPLAY_BATCH_SIZE,
            )
            if (entries.isEmpty()) {
                return
            }
            entries.forEach { entry ->
                emitEvent(entry.event.withCursorSequence(entry.sequence))
            }
            cursor = entries.last().sequence
            if (entries.size < EVENT_REPLAY_BATCH_SIZE) {
                return
            }
        }
    }

    private fun ConversationRuntimeEvent.withCursorSequence(sequence: Long): ConversationRuntimeEvent =
        when (this) {
            is ConversationRuntimeEvent.SnapshotUpdated -> copy(cursorSequence = sequence)
            is ConversationRuntimeEvent.ReplayCompleted -> copy(cursorSequence = sequence)
            is ConversationRuntimeEvent.MessageEmitted -> copy(cursorSequence = sequence)
            is ConversationRuntimeEvent.HistoryChanged -> copy(cursorSequence = sequence)
            is ConversationRuntimeEvent.CompactionWaitChanged -> copy(cursorSequence = sequence)
            is ConversationRuntimeEvent.AgentResponseCompleted -> copy(cursorSequence = sequence)
            is ConversationRuntimeEvent.AgentTurnFailed -> copy(cursorSequence = sequence)
            is ConversationRuntimeEvent.ExecutionCompleted -> copy(cursorSequence = sequence)
            is ConversationRuntimeEvent.ExecutionFailed -> copy(cursorSequence = sequence)
        }

    private fun messageSubmissionTask(
        conversationId: Conversation.Id,
        userMessage: Conversation.Message,
        agentDefinitionId: AgentDefinition.Id?,
        placement: QueuedMessagePlacement,
        actorUserId: User.Id?,
        autoRespondAgentIds: Set<AgentDefinition.Id> = emptySet(),
        expectedThreadId: Conversation.Thread.Id? = null,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id(userMessage.id.value),
            conversationId = conversationId,
            actorUserId = actorUserId,
            payload = agentDefinitionId?.let {
                ConversationRuntimeTask.Payload.AgentInvocation(
                    userMessage = userMessage,
                    agentDefinitionId = it,
                    expectedThreadId = expectedThreadId,
                )
            } ?: ConversationRuntimeTask.Payload.PostMessage(userMessage, autoRespondAgentIds),
            placement = placement,
            idempotencyKey = "conversation:${conversationId.value}:message:${userMessage.id.value}",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = if (agentDefinitionId == null && autoRespondAgentIds.isEmpty()) {
                    setOf(ConversationRuntimeCapability.CONVERSATION_TURN)
                } else {
                    setOf(
                        ConversationRuntimeCapability.CONVERSATION_TURN,
                        ConversationRuntimeCapability.MEMORY_PIPELINE,
                    )
                },
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private companion object {
        const val EVENT_REPLAY_BATCH_SIZE = 1_000
    }
}

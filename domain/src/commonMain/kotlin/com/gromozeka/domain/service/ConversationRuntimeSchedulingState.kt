package com.gromozeka.domain.service

import com.gromozeka.domain.model.syntheticKind

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.WorkspaceMount
import kotlin.time.Instant
import kotlinx.serialization.Serializable

@Serializable
data class ConversationRuntimeSchedulingState(
    val conversationId: Conversation.Id,
    val executionState: ConversationExecutionState? = null,
    val activeTask: ConversationRuntimeTask? = null,
    val activeInsertions: List<ConversationRuntimeTask> = emptyList(),
    val continuationTask: ConversationRuntimeTask? = null,
    val pendingTasks: List<ConversationRuntimeTask> = emptyList(),
    val pendingTurnTerminationInstructions: List<Conversation.Message.Instruction.PreviousTurnTerminated> = emptyList(),
    val incidents: List<ConversationRuntimeTaskIncident> = emptyList(),
    val completedIdempotencyKeys: Set<String> = emptySet(),
    val lastTurn: ConversationRuntimeTurnSummary? = null,
    val retainedTurnProblems: ConversationRuntimeTurnSummary? = null,
    val proactiveCompaction: ProactiveCompaction? = null,
    val lastCompletion: ConversationRuntimeCompletion? = null,
) {
    init {
        require(executionState == null || executionState.conversationId == conversationId) {
            "Conversation runtime execution state belongs to another conversation"
        }
        require((activeTask == null) == (executionState?.activeTaskId == null)) {
            "Conversation runtime active task and execution state must agree"
        }
        require(activeTask == null || executionState?.activeTaskId == activeTask.id) {
            "Conversation runtime active task id does not match execution state"
        }
        require(activeInsertions.isEmpty() || activeTask != null) {
            "Conversation runtime insertions require an active task"
        }
        require(continuationTask == null || activeTask == null) {
            "Conversation runtime cannot hold an active task and a continuation"
        }
        require(continuationTask == null || continuationTask.isContinuation()) {
            "Conversation runtime continuation slot accepts continuation tasks only"
        }
        require(pendingTasks.all(ConversationRuntimeTask::isRootInput)) {
            "Conversation runtime pending queue accepts root inputs only"
        }
        require(activeInsertions.all(ConversationRuntimeTask::isRootInput)) {
            "Conversation runtime insertion reservation accepts root inputs only"
        }
        require(
            pendingTurnTerminationInstructions.map { it.turnId }.distinct().size ==
                pendingTurnTerminationInstructions.size
        ) {
            "Conversation runtime can keep only one pending termination instruction per turn"
        }

        val scheduledTasks = listOfNotNull(activeTask, continuationTask) + activeInsertions + pendingTasks
        require(scheduledTasks.all { it.conversationId == conversationId }) {
            "Conversation runtime tasks belong to another conversation"
        }
        require(scheduledTasks.map { it.id }.distinct().size == scheduledTasks.size) {
            "Conversation runtime task ids must be unique within a conversation"
        }
        require(scheduledTasks.map { it.idempotencyKey }.distinct().size == scheduledTasks.size) {
            "Conversation runtime idempotency keys must be unique within a conversation"
        }
        require(
            activeTask != null ||
                continuationTask != null ||
                pendingTasks.none { it.placement == QueuedMessagePlacement.AFTER_TOOL_RESULT }
        ) {
            "Conversation runtime safe-point input cannot remain without an active turn"
        }
    }

    fun beginProactiveCompaction(preparation: ProactiveCompaction): ConversationRuntimeStateTransition<Boolean> {
        require(preparation.conversationId == conversationId && preparation.status == ProactiveCompaction.Status.RUNNING)
        if (proactiveCompaction?.cancellable == true || proactiveCompaction?.id == preparation.id) return unchanged(false)
        if (executionState?.controlState != ConversationExecutionState.ControlState.RUNNING ||
            !confirmActiveTaskOwner(preparation.sourceTaskId, preparation.executor)) return unchanged(false)
        if (hasHistoryMutationWork(excludingActiveTaskId = preparation.sourceTaskId)) {
            return changed(
                withUpdatedProactiveCompaction(preparation.cancelForHistoryMutation(preparation.createdAt)),
                false,
            )
        }
        return changed(copy(proactiveCompaction = preparation), true)
    }

    fun updateProactiveCompaction(expected: ProactiveCompaction, updated: ProactiveCompaction): ConversationRuntimeStateTransition<Boolean> {
        require(expected.conversationId == conversationId && updated.conversationId == conversationId && expected.id == updated.id)
        require(updated.copy(status = expected.status, checkpoint = expected.checkpoint, updatedAt = expected.updatedAt,
            failureCode = expected.failureCode, outcomeUnknown = expected.outcomeUnknown,
            reprepareAfterHistoryMutation = expected.reprepareAfterHistoryMutation) == expected) {
            "Compaction completion cannot change the captured input or owner"
        }
        if (proactiveCompaction != expected) return unchanged(false)
        if (updated.status == ProactiveCompaction.Status.READY &&
            hasHistoryMutationWork(excludingActiveTaskId = expected.sourceTaskId)) {
            val cancelled = expected.cancelForHistoryMutation(updated.updatedAt)
            return changed(withUpdatedProactiveCompaction(cancelled), false)
        }
        if (!expected.pending &&
            !(expected.status == ProactiveCompaction.Status.FAILED &&
                updated.status in setOf(ProactiveCompaction.Status.DISCARDED, ProactiveCompaction.Status.CANCELLED))) {
            return unchanged(expected == updated)
        }
        require(updated.status != ProactiveCompaction.Status.RUNNING || updated == expected)
        return changed(withUpdatedProactiveCompaction(updated), true)
    }

    fun commitPreparedCompaction(
        expected: ProactiveCompaction,
        targetThread: Conversation.Thread,
    ): ConversationRuntimeSchedulingState {
        check(expected.status == ProactiveCompaction.Status.READY) { "Only a ready preparation may be committed" }
        val completion = updateProactiveCompaction(expected, expected.copy(
            status = ProactiveCompaction.Status.APPLIED,
            checkpoint = null,
            updatedAt = targetThread.createdAt,
        ))
        check(completion.result) { "Prepared compaction is no longer current" }
        return completion.state.rebindVoiceInputsAfterAutomaticCompaction(expected.threadId, targetThread)
    }

    fun rebindVoiceInputsAfterAutomaticCompaction(
        sourceThreadId: Conversation.Thread.Id,
        targetThread: Conversation.Thread,
    ): ConversationRuntimeSchedulingState {
        check(targetThread.conversationId == conversationId && targetThread.originalThread == sourceThreadId &&
            targetThread.id != sourceThreadId) {
            "Automatic compaction must replace its source thread"
        }

        fun rebindVoiceInput(task: ConversationRuntimeTask): ConversationRuntimeTask {
            val invocation = task.payload as? ConversationRuntimeTask.Payload.AgentInvocation ?: return task
            if (invocation.expectedThreadId != sourceThreadId || !task.isThreadVoiceMessage()) return task
            return task.copy(payload = invocation.copy(expectedThreadId = targetThread.id))
        }

        return copy(
            pendingTasks = pendingTasks.map(::rebindVoiceInput),
            activeInsertions = activeInsertions.map(::rebindVoiceInput),
        )
    }

    fun cancelProactiveCompactionForHistoryMutation(now: Instant): ConversationRuntimeStateTransition<ProactiveCompaction?> {
        if (!hasHistoryMutationWork()) return unchanged(null)
        val expected = proactiveCompaction?.takeIf { it.cancellable } ?: return unchanged(null)
        val cancelled = expected.cancelForHistoryMutation(now)
        return changed(withUpdatedProactiveCompaction(cancelled), cancelled)
    }

    fun finishHistoryMutationReprepare(
        expected: ProactiveCompaction,
        activeMutationTaskId: ConversationRuntimeTask.Id,
        now: Instant,
    ): ConversationRuntimeStateTransition<Boolean> {
        require(expected.conversationId == conversationId && expected.status == ProactiveCompaction.Status.CANCELLED &&
            expected.reprepareAfterHistoryMutation) { "Invalid history-mutation reprepare receipt" }
        if (proactiveCompaction != expected) return unchanged(false)
        if (activeTask?.id != activeMutationTaskId || activeTask.payload !is ConversationRuntimeTask.Payload.HistoryMutation) {
            return unchanged(false)
        }
        if (hasHistoryMutationWork(excludingActiveTaskId = activeMutationTaskId)) return unchanged(false)
        return changed(withUpdatedProactiveCompaction(expected.finishHistoryMutationReprepare(now)), true)
    }

    fun hasHistoryMutationWork(excludingActiveTaskId: ConversationRuntimeTask.Id? = null): Boolean =
        activeTask?.takeUnless { it.id == excludingActiveTaskId }?.payload is ConversationRuntimeTask.Payload.HistoryMutation ||
            pendingTasks.any { it.payload is ConversationRuntimeTask.Payload.HistoryMutation }

    private fun withUpdatedProactiveCompaction(updated: ProactiveCompaction): ConversationRuntimeSchedulingState {
        val application = updated.applicationTask()
        val pending = pendingTasks.filterNot { it.id == application.id }
        return copy(
            proactiveCompaction = updated,
            executionState = if (updated.status == ProactiveCompaction.Status.READY) {
                executionState ?: idleRunningState(updated.updatedAt)
            } else executionState,
            pendingTasks = if (updated.status == ProactiveCompaction.Status.READY) listOf(application) + pending else pending,
        )
    }

    fun submit(
        task: ConversationRuntimeTask,
        now: Instant,
        acceptPreviouslySubmitted: Boolean = false,
        messageDelivery: MessageDelivery? = null,
        backgroundActivityAgentId: AgentDefinition.Id? = null,
    ): ConversationRuntimeStateTransition<Boolean> {
        require(task.conversationId == conversationId) {
            "Conversation runtime task belongs to another conversation"
        }
        require(task.isRootInput()) {
            "Conversation runtime continuations must be installed by completing their parent task"
        }
        if (acceptPreviouslySubmitted && (task.idempotencyKey in completedIdempotencyKeys ||
                (listOfNotNull(activeTask, continuationTask) + activeInsertions + pendingTasks).any { it.idempotencyKey == task.idempotencyKey })) {
            return unchanged(true)
        }
        if (executionState?.controlState == ConversationExecutionState.ControlState.STOPPING ||
            executionState?.controlState == ConversationExecutionState.ControlState.INTERRUPTING
        ) {
            return unchanged(false)
        }
        // Resolve requested delivery once, atomically with admission. Runtime-owned inputs keep
        // their explicit placement, and later preference changes never revisit queued tasks.
        require(messageDelivery == null || backgroundActivityAgentId == null)
        val submissions = when {
            messageDelivery != null -> prepareMessage(task, messageDelivery)
            backgroundActivityAgentId != null -> {
                val background = task.payload as? ConversationRuntimeTask.Payload.BackgroundActivityCompletion
                    ?: error("Background admission requires a completion input")
                require(background.agentDefinitionId == null || background.agentDefinitionId == backgroundActivityAgentId) {
                    "Background input cannot change its bound recipient"
                }
                val foreground = activeTask ?: continuationTask
                val sameRecipient = foreground != null && task.actorUserId != null &&
                    task.actorUserId == foreground.actorUserId && activeAgentId() == backgroundActivityAgentId
                listOf(task.copy(payload = background.copy(agentDefinitionId = backgroundActivityAgentId),
                    placement = if (sameRecipient) QueuedMessagePlacement.AFTER_TOOL_RESULT else QueuedMessagePlacement.END_OF_TURN))
            }
            else -> listOf(task)
        }
        val submitted = submissions.first()
        if (submitted.placement == QueuedMessagePlacement.AFTER_TOOL_RESULT && activeTask == null &&
            !((messageDelivery != null || backgroundActivityAgentId != null) && continuationTask != null)) {
            return unchanged(false)
        }

        val scheduledTasks = listOfNotNull(activeTask, continuationTask) + activeInsertions + pendingTasks
        val userMessageId = task.userMessageIdOrNull()
        if (task.idempotencyKey in completedIdempotencyKeys ||
            scheduledTasks.any {
                it.idempotencyKey == task.idempotencyKey ||
                    (userMessageId != null && it.userMessageIdOrNull() == userMessageId)
            }
        ) {
            return unchanged(false)
        }

        return changed(
            copy(
                executionState = executionState ?: idleRunningState(now),
                pendingTasks = pendingTasks + submissions,
            ),
            true,
        )
    }

    private fun activeAgentId(): AgentDefinition.Id? =
        (activeTask ?: continuationTask)?.primaryAgentDefinitionIdOrNull()

    private fun prepareMessage(task: ConversationRuntimeTask, delivery: MessageDelivery): List<ConversationRuntimeTask> {
        require(task.externalChannel == null && task.userMessageOrNull() != null) {
            "Message delivery applies only to local conversation input"
        }
        val activeAgent = activeAgentId()
        val targetsActiveAgent = activeAgent != null && when (val payload = task.payload) {
            is ConversationRuntimeTask.Payload.AgentInvocation -> payload.agentDefinitionId == activeAgent
            is ConversationRuntimeTask.Payload.PostMessage -> activeAgent in payload.autoRespondAgentIds
            else -> false
        }
        if (delivery != MessageDelivery.STEER || !targetsActiveAgent) {
            return listOf(task.copy(placement = QueuedMessagePlacement.END_OF_TURN))
        }
        val post = task.payload as? ConversationRuntimeTask.Payload.PostMessage
        val steering = task.copy(
            placement = QueuedMessagePlacement.AFTER_TOOL_RESULT,
            payload = post?.copy(autoRespondAgentIds = setOf(requireNotNull(activeAgent))) ?: task.payload,
        )
        // Preserve other auto-responders without injecting an invocation for a different agent
        // into the active turn. Admit these follow-ups in the same transaction and FIFO position.
        val otherResponses = post?.autoRespondAgentIds.orEmpty().filter { it != activeAgent }.sortedBy { it.value }.map { agentId ->
            ConversationRuntimeTask(
                id = ConversationRuntimeTask.Id("${task.id.value}:agent:${agentId.value}"),
                conversationId = task.conversationId, actorUserId = task.actorUserId,
                payload = ConversationRuntimeTask.Payload.AgentResponse(requireNotNull(post).userMessage.id, agentId),
                placement = QueuedMessagePlacement.END_OF_TURN,
                idempotencyKey = "${task.idempotencyKey}:agent:${agentId.value}",
                requirements = task.requirements, createdAt = task.createdAt,
            )
        }
        return listOf(steering) + otherResponses
    }

    fun updatePendingMessageSubmission(
        task: ConversationRuntimeTask,
        delivery: MessageDelivery,
    ): ConversationRuntimeStateTransition<Boolean> {
        require(task.conversationId == conversationId) {
            "Conversation runtime task belongs to another conversation"
        }
        require(task.userMessageOrNull() != null && task.isRootInput()) {
            "Only a pending root message submission can be updated"
        }
        if (executionState?.controlState == ConversationExecutionState.ControlState.STOPPING ||
            executionState?.controlState == ConversationExecutionState.ControlState.INTERRUPTING
        ) {
            return unchanged(false)
        }
        val index = pendingTasks.indexOfFirst { it.userMessageIdOrNull() == task.userMessageIdOrNull() }
        if (index < 0) return unchanged(false)

        val submissions = prepareMessage(task, delivery)
        val submitted = submissions.first()
        if (delivery == MessageDelivery.STEER &&
            submitted.placement != QueuedMessagePlacement.AFTER_TOOL_RESULT
        ) {
            return unchanged(false)
        }
        if (submitted.placement == QueuedMessagePlacement.AFTER_TOOL_RESULT &&
            activeTask == null && continuationTask == null
        ) {
            return unchanged(false)
        }

        val existing = pendingTasks[index]
        require(existing.id == submitted.id &&
            existing.idempotencyKey == submitted.idempotencyKey &&
            existing.turnId == submitted.turnId
        ) {
            "Updating a queued message submission cannot change its runtime identity"
        }
        val replacement = listOf(
            submitted.withTurnTerminationInstructions(existing.turnTerminationInstructions())
        ) + submissions.drop(1)
        val before = pendingTasks.take(index).filterNot { pending ->
            (pending.payload as? ConversationRuntimeTask.Payload.AgentResponse)?.rootUserMessageId == task.userMessageIdOrNull()
        }
        val after = pendingTasks.drop(index + 1).filterNot { pending ->
            (pending.payload as? ConversationRuntimeTask.Payload.AgentResponse)?.rootUserMessageId == task.userMessageIdOrNull()
        }
        return changed(
            copy(pendingTasks = before + replacement + after),
            true,
        )
    }

    fun claim(
        taskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        executorCapabilities: Set<ConversationRuntimeCapability>,
        workerWorkspaceMountIds: Set<WorkspaceMount.Id>,
        now: Instant,
    ): ConversationRuntimeStateTransition<ConversationRuntimeTask?> {
        val currentState = executionState
        if (currentState?.activeTaskId == taskId) {
            val currentTask = activeTask ?: return unchanged(null)
            if (currentState.activeExecutor != executor ||
                currentState.activeTaskStartedAt != null ||
                currentState.controlState == ConversationExecutionState.ControlState.STOPPING ||
                currentState.controlState == ConversationExecutionState.ControlState.INTERRUPTING ||
                !currentTask.requirements.isSatisfiedBy(
                    executor,
                    executorCapabilities,
                    workerWorkspaceMountIds,
                )
            ) {
                return unchanged(null)
            }
            return unchanged(currentTask)
        }
        if (currentState != null &&
            (currentState.controlState != ConversationExecutionState.ControlState.RUNNING ||
                currentState.activeTaskId != null)
        ) {
            return unchanged(null)
        }

        val pendingIndex = pendingTasks.indexOfFirst {
            it.placement == QueuedMessagePlacement.END_OF_TURN
        }
        val task = when {
            continuationTask?.id == taskId -> continuationTask
            continuationTask == null && pendingIndex >= 0 && pendingTasks[pendingIndex].id == taskId -> pendingTasks[pendingIndex]
            else -> return unchanged(null)
        }
        if (!task.requirements.isSatisfiedBy(executor, executorCapabilities, workerWorkspaceMountIds)) {
            return unchanged(null)
        }
        val claimedTask = task.withTurnTerminationInstructions(pendingTurnTerminationInstructions)
        val consumesTurnTerminationInstructions =
            claimedTask.payload is ConversationRuntimeTask.Payload.AgentInvocation ||
                (claimedTask.payload as? ConversationRuntimeTask.Payload.PostMessage)?.autoRespondAgentIds?.isNotEmpty() == true
        // Freeze the turn-start batch in the SAME transition as its root claim. Input admitted
        // after this point belongs to the next turn, even while this root is still preparing.
        val batch = pendingMessageBatch(QueuedMessagePlacement.END_OF_TURN, claimedTask)
        val claimedIds = batch.mapTo(mutableSetOf()) { it.id }.apply { add(claimedTask.id) }

        return changed(
            copy(
                executionState = (currentState ?: idleRunningState(now)).copy(
                    controlState = ConversationExecutionState.ControlState.RUNNING,
                    activeTaskId = claimedTask.id,
                    activeExecutor = executor,
                    activeTaskStartedAt = null,
                    updatedAt = now,
                ),
                activeTask = claimedTask,
                activeInsertions = batch,
                // A queued message or safe-point insertion is not a new agent turn.
                retainedTurnProblems = if (claimedTask.isAgentWork() && lastTurn?.turnId != claimedTask.turnId &&
                    lastTurn?.problems?.isNotEmpty() == true) lastTurn else retainedTurnProblems,
                lastTurn = if (claimedTask.isAgentWork() && lastTurn?.turnId != claimedTask.turnId) {
                    ConversationRuntimeTurnSummary(claimedTask.turnId, now)
                } else if (claimedTask.isAgentWork()) lastTurn?.copy(completedAt = null) else lastTurn,
                continuationTask = continuationTask?.takeUnless { it.id == claimedTask.id },
                pendingTasks = pendingTasks.filterNot { it.id in claimedIds },
                pendingTurnTerminationInstructions = if (consumesTurnTerminationInstructions) {
                    emptyList()
                } else {
                    pendingTurnTerminationInstructions
                },
            ),
            claimedTask,
        )
    }

    fun markActiveTaskStarted(
        taskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        startedAt: Instant,
    ): ConversationRuntimeStateTransition<Boolean> {
        val currentState = executionState ?: return unchanged(false)
        if (currentState.activeTaskId != taskId || currentState.activeExecutor != executor) {
            return unchanged(false)
        }
        if (currentState.activeTaskStartedAt != null) {
            return unchanged(true)
        }
        return changed(
            copy(
                executionState = currentState.copy(
                    activeTaskStartedAt = startedAt,
                    updatedAt = startedAt,
                ),
                lastTurn = if (activeTask?.turnId == lastTurn?.turnId &&
                    (activeTask?.payload is ConversationRuntimeTask.Payload.LlmCall ||
                        activeTask?.payload is ConversationRuntimeTask.Payload.ResponseReview)) {
                    lastTurn?.copy(modelRequest = ConversationRuntimeTurnSummary.ModelRequestTiming(taskId, startedAt))
                } else lastTurn,
            ),
            true,
        )
    }

    fun confirmActiveTaskOwner(
        taskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
    ): Boolean =
        executionState?.activeTaskId == taskId && executionState.activeExecutor == executor

    fun completeActiveTask(
        taskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        outcome: ConversationRuntimeTaskOutcome,
        now: Instant,
    ): ConversationRuntimeStateTransition<Boolean> {
        val currentState = executionState ?: return unchanged(false)
        val currentTask = activeTask ?: return unchanged(false)
        if (currentState.activeTaskId != taskId ||
            currentState.activeExecutor != executor ||
            currentState.activeTaskStartedAt == null
        ) {
            return unchanged(false)
        }

        val continuationOutcome = outcome as? ConversationRuntimeTaskOutcome.Continue
        val continuation = continuationOutcome?.nextTask
        val queuedAgentResponses = continuationOutcome?.queuedAgentResponses.orEmpty()
        if (queuedAgentResponses.isNotEmpty()) {
            val submission = currentTask.payload as? ConversationRuntimeTask.Payload.PostMessage
                ?: error("Agent responses must originate from a user message submission")
            require(queuedAgentResponses.all { response ->
                val payload = response.payload as ConversationRuntimeTask.Payload.AgentResponse
                response.conversationId == conversationId &&
                    response.actorUserId == currentTask.actorUserId &&
                    response.placement == QueuedMessagePlacement.END_OF_TURN &&
                    payload.rootUserMessageId == submission.userMessage.id &&
                    payload.agentDefinitionId in submission.autoRespondAgentIds
            }) { "Queued agent responses do not match their message submission" }
            require(queuedAgentResponses.map { (it.payload as ConversationRuntimeTask.Payload.AgentResponse).agentDefinitionId }
                .distinct().size == queuedAgentResponses.size) { "Agent responses must be unique" }
            require(queuedAgentResponses.none { it.idempotencyKey in completedIdempotencyKeys }) {
                "Agent response has already completed"
            }
        }
        continuation?.let { nextTask ->
            require(nextTask.conversationId == conversationId) {
                "Conversation runtime continuation belongs to another conversation"
            }
            require(nextTask.turnId == currentTask.turnId && nextTask.parentTaskId == currentTask.id) {
                "Conversation runtime continuation does not descend from active task ${currentTask.id.value}"
            }
            check(continuationTask == null) {
                "Conversation runtime already has a continuation for ${conversationId.value}"
            }
        }

        val completedControlState = when (currentState.controlState) {
            ConversationExecutionState.ControlState.PAUSE_REQUESTED ->
                ConversationExecutionState.ControlState.PAUSED
            else -> currentState.controlState
        }
        val terminal = completedControlState == ConversationExecutionState.ControlState.STOPPING ||
            completedControlState == ConversationExecutionState.ControlState.INTERRUPTING
        val interruptedBackgroundInputs = if (terminal) {
            (listOf(currentTask) + activeInsertions).filter { it.payload is ConversationRuntimeTask.Payload.BackgroundActivityCompletion }
                .map { it.copy(placement = QueuedMessagePlacement.END_OF_TURN) }
        } else emptyList()
        val interruptedInputIds = interruptedBackgroundInputs.mapTo(mutableSetOf()) { it.id }
        val promotedPendingTasks = interruptedBackgroundInputs + if (outcome !is ConversationRuntimeTaskOutcome.Continue || terminal) {
            pendingTasks
                .filter { it.placement == QueuedMessagePlacement.AFTER_TOOL_RESULT }
                .map { it.copy(placement = QueuedMessagePlacement.END_OF_TURN) } +
                pendingTasks.filterNot { it.placement == QueuedMessagePlacement.AFTER_TOOL_RESULT }
        } else {
            pendingTasks
        }
        val settledControlState = if (terminal && promotedPendingTasks.isNotEmpty()) {
            ConversationExecutionState.ControlState.PAUSED
        } else {
            completedControlState
        }

        return changed(
            copy(
                executionState = currentState.copy(
                    controlState = settledControlState,
                    activeTaskId = null,
                    activeExecutor = null,
                    activeTaskStartedAt = null,
                    updatedAt = now,
                ),
                activeTask = null,
                activeInsertions = emptyList(),
                continuationTask = continuation?.takeUnless { terminal },
                pendingTasks = queuedAgentResponses.takeUnless { terminal }.orEmpty() + promotedPendingTasks,
                completedIdempotencyKeys = completedIdempotencyKeys +
                    listOfNotNull(currentTask.idempotencyKey.takeUnless { currentTask.id in interruptedInputIds }) +
                    activeInsertions.filterNot { it.id in interruptedInputIds }.map { it.idempotencyKey },
                lastTurn = if (lastTurn?.turnId == currentTask.turnId) {
                    lastTurn.finishTask(taskId, now, terminal || outcome !is ConversationRuntimeTaskOutcome.Continue)
                } else lastTurn,
                lastCompletion = when {
                    terminal -> completedAgentWork(currentTask, now, checkNotNull(terminalStatus(completedControlState)))
                    outcome is ConversationRuntimeTaskOutcome.Failed -> completedAgentWork(currentTask, now,
                        ConversationRuntimeCompletion.Status.FAILED, outcome.reason, outcome.errorType)
                    outcome == ConversationRuntimeTaskOutcome.Cancelled -> completedAgentWork(currentTask, now,
                        ConversationRuntimeCompletion.Status.CANCELLED, ConversationRuntimeCompletion.Reason.COLLABORATION_CANCELLED)
                    outcome !is ConversationRuntimeTaskOutcome.Continue -> completedAgentWork(currentTask, now,
                        ConversationRuntimeCompletion.Status.COMPLETED)
                    else -> lastCompletion
                },
                retainedTurnProblems = if (!terminal && outcome == ConversationRuntimeTaskOutcome.CompleteTurn &&
                    currentTask.isAgentWork() && lastTurn?.turnId == currentTask.turnId && lastTurn.problems.isEmpty())
                    null else retainedTurnProblems,
            ),
            true,
        )
    }

    fun recordBackgroundInsertionFailure(
        ownerTaskId: ConversationRuntimeTask.Id,
        insertionTaskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        deliveryStartedAt: Instant?,
        message: String,
        errorType: String?,
        occurredAt: Instant,
    ): ConversationRuntimeStateTransition<ConversationRuntimeTaskIncident?> {
        if (!confirmActiveTaskOwner(ownerTaskId, executor)) return unchanged(null)
        val insertion = activeInsertions.singleOrNull { it.id == insertionTaskId } ?: return unchanged(null)
        require(insertion.payload is ConversationRuntimeTask.Payload.BackgroundActivityCompletion)
        val incident = ConversationRuntimeTaskIncident(insertion,
            if (deliveryStartedAt == null) ConversationRuntimeTaskIncident.Kind.DELIVERY_FAILED else ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN,
            message, errorType, executor, deliveryStartedAt, occurredAt)
        return changed(copy(activeInsertions = activeInsertions.filterNot { it.id == insertionTaskId },
            incidents = incidents + incident, completedIdempotencyKeys = completedIdempotencyKeys + insertion.idempotencyKey), incident)
    }

    fun recordActiveTaskIncident(
        taskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        kind: ConversationRuntimeTaskIncident.Kind,
        message: String,
        errorType: String?,
        occurredAt: Instant,
    ): ConversationRuntimeStateTransition<ConversationRuntimeTaskIncident?> {
        val currentState = executionState ?: return unchanged(null)
        val currentTask = activeTask ?: return unchanged(null)
        if (currentState.activeTaskId != taskId || currentState.activeExecutor != executor) {
            return unchanged(null)
        }
        check(
            (kind == ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN) ==
                (currentState.activeTaskStartedAt != null)
        ) {
            "Runtime incident kind does not match execution start boundary: task=${currentTask.id.value} kind=$kind"
        }

        val terminal = currentState.controlState == ConversationExecutionState.ControlState.STOPPING ||
            currentState.controlState == ConversationExecutionState.ControlState.INTERRUPTING
        val incident = ConversationRuntimeTaskIncident(
            task = currentTask,
            kind = kind,
            message = message,
            errorType = errorType,
            executor = currentState.activeExecutor,
            executionStartedAt = currentState.activeTaskStartedAt,
            occurredAt = occurredAt,
        )
        val completion = completedAgentWork(currentTask, occurredAt,
            terminalStatus(currentState.controlState) ?: ConversationRuntimeCompletion.Status.FAILED,
            if (kind == ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN) ConversationRuntimeCompletion.Reason.EXECUTION_OUTCOME_UNKNOWN
            else ConversationRuntimeCompletion.Reason.DELIVERY_FAILED,
            errorType, kind == ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN)
        if (terminal) {
            val preservedPendingTasks = (
                activeInsertions.map { it.copy(placement = QueuedMessagePlacement.END_OF_TURN) } +
                    pendingTasks.map { it.copy(placement = QueuedMessagePlacement.END_OF_TURN) }
                ).distinctBy { it.id }
            val pausedExecutionState = if (preservedPendingTasks.isEmpty()) {
                null
            } else {
                currentState.copy(
                    controlState = ConversationExecutionState.ControlState.PAUSED,
                    activeTaskId = null,
                    activeExecutor = null,
                    activeTaskStartedAt = null,
                    updatedAt = occurredAt,
                )
            }
            return changed(
                copy(
                    executionState = pausedExecutionState,
                    activeTask = null,
                    activeInsertions = emptyList(),
                    continuationTask = null,
                    pendingTasks = preservedPendingTasks,
                    incidents = incidents + incident,
                    lastTurn = if (lastTurn?.turnId == currentTask.turnId) lastTurn.finishTask(taskId, occurredAt, true) else lastTurn,
                    lastCompletion = completion,
                    completedIdempotencyKeys = completedIdempotencyKeys + currentTask.idempotencyKey,
                ),
                incident,
            )
        }

        val requeuedInsertions = activeInsertions.map {
            it.copy(placement = QueuedMessagePlacement.END_OF_TURN)
        }
        val incidentTask = incidentTaskOrNull(incident)
        val nextPendingTasks = listOfNotNull(incidentTask) + requeuedInsertions + pendingTasks.map {
            it.copy(placement = QueuedMessagePlacement.END_OF_TURN)
        }
        return changed(
            copy(
                executionState = if (nextPendingTasks.isEmpty()) {
                    null
                } else {
                    currentState.copy(
                        controlState = when (currentState.controlState) {
                            ConversationExecutionState.ControlState.PAUSE_REQUESTED ->
                                ConversationExecutionState.ControlState.PAUSED
                            else -> currentState.controlState
                        },
                        activeTaskId = null,
                        activeExecutor = null,
                        activeTaskStartedAt = null,
                        updatedAt = occurredAt,
                    )
                },
                activeTask = null,
                activeInsertions = emptyList(),
                continuationTask = null,
                pendingTasks = nextPendingTasks,
                incidents = incidents + incident,
                lastTurn = if (lastTurn?.turnId == currentTask.turnId) lastTurn.finishTask(taskId, occurredAt, true) else lastTurn,
                lastCompletion = completion,
                completedIdempotencyKeys = completedIdempotencyKeys + currentTask.idempotencyKey,
            ),
            incident,
        )
    }

    fun recordPendingTaskDeliveryFailure(
        taskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        message: String,
        errorType: String?,
        occurredAt: Instant,
    ): ConversationRuntimeStateTransition<ConversationRuntimeTaskIncident?> {
        val task = when {
            continuationTask?.id == taskId -> continuationTask
            else -> pendingTasks.firstOrNull { it.id == taskId }
        } ?: return unchanged(null)
        val incident = ConversationRuntimeTaskIncident(
            task = task,
            kind = ConversationRuntimeTaskIncident.Kind.DELIVERY_FAILED,
            message = message,
            errorType = errorType,
            executor = executor,
            executionStartedAt = null,
            occurredAt = occurredAt,
        )
        val remainingTasks = pendingTasks.filterNot { it.id == task.id }
        val incidentTask = incidentTaskOrNull(incident)
        val nextPendingTasks = listOfNotNull(incidentTask) + remainingTasks
        return changed(
            copy(
                executionState = if (nextPendingTasks.isEmpty()) {
                    null
                } else {
                    executionState ?: idleRunningState(occurredAt)
                },
                continuationTask = continuationTask?.takeUnless { it.id == task.id },
                pendingTasks = nextPendingTasks,
                incidents = incidents + incident,
                lastTurn = if (lastTurn?.turnId == task.turnId) lastTurn.finishTask(taskId, occurredAt, true) else lastTurn,
                lastCompletion = completedAgentWork(task, occurredAt, ConversationRuntimeCompletion.Status.FAILED,
                    ConversationRuntimeCompletion.Reason.DELIVERY_FAILED, errorType),
                completedIdempotencyKeys = completedIdempotencyKeys + task.idempotencyKey,
            ),
            incident,
        )
    }

    fun finishIfIdle(): ConversationRuntimeStateTransition<Boolean> {
        val currentState = executionState ?: return unchanged(false)
        if (activeTask != null) return unchanged(false)
        if (currentState.controlState == ConversationExecutionState.ControlState.STOPPING ||
            currentState.controlState == ConversationExecutionState.ControlState.INTERRUPTING
        ) {
            return changed(clearOperationalState(), true)
        }
        if (continuationTask != null || pendingTasks.isNotEmpty()) {
            return unchanged(false)
        }
        return changed(copy(executionState = null), true)
    }

    fun requestPause(now: Instant): ConversationRuntimeStateTransition<Boolean> {
        val currentState = executionState ?: return unchanged(false)
        return when (currentState.controlState) {
            ConversationExecutionState.ControlState.RUNNING -> {
                val nextControlState = if (activeTask == null) {
                    ConversationExecutionState.ControlState.PAUSED
                } else {
                    ConversationExecutionState.ControlState.PAUSE_REQUESTED
                }
                changed(
                    copy(
                        executionState = currentState.copy(
                            controlState = nextControlState,
                            updatedAt = now,
                        )
                    ),
                    true,
                )
            }
            ConversationExecutionState.ControlState.PAUSE_REQUESTED,
            ConversationExecutionState.ControlState.PAUSED -> unchanged(true)
            ConversationExecutionState.ControlState.STOPPING,
            ConversationExecutionState.ControlState.INTERRUPTING -> unchanged(false)
        }
    }

    fun markPaused(now: Instant): ConversationRuntimeStateTransition<Boolean> {
        val currentState = executionState ?: return unchanged(false)
        if (currentState.controlState != ConversationExecutionState.ControlState.PAUSE_REQUESTED ||
            activeTask != null
        ) {
            return unchanged(false)
        }
        return changed(
            copy(
                executionState = currentState.copy(
                    controlState = ConversationExecutionState.ControlState.PAUSED,
                    updatedAt = now,
                )
            ),
            true,
        )
    }

    fun requestResume(now: Instant): ConversationRuntimeStateTransition<Boolean> {
        val currentState = executionState ?: return unchanged(false)
        if (currentState.controlState != ConversationExecutionState.ControlState.PAUSED &&
            currentState.controlState != ConversationExecutionState.ControlState.PAUSE_REQUESTED
        ) {
            return unchanged(false)
        }
        return changed(
            copy(
                executionState = currentState.copy(
                    controlState = ConversationExecutionState.ControlState.RUNNING,
                    updatedAt = now,
                )
            ),
            true,
        )
    }

    fun requestTerminalState(
        controlState: ConversationExecutionState.ControlState,
        now: Instant,
        expectedTurnId: ConversationRuntimeTurnId? = null,
    ): ConversationRuntimeStateTransition<Boolean> {
        require(controlState == ConversationExecutionState.ControlState.STOPPING ||
            controlState == ConversationExecutionState.ControlState.INTERRUPTING
        ) {
            "Conversation runtime terminal request must stop or interrupt"
        }
        val prepared = proactiveCompaction
        if (prepared?.cancellable == true && (expectedTurnId == null || prepared.sourceTurnId == expectedTurnId)) {
            val cancelled = updateProactiveCompaction(prepared, prepared.cancel(now)).state
            val transition = cancelled.requestTerminalState(controlState, now, expectedTurnId)
            return changed(transition.state, true)
        }
        if (expectedTurnId != null && (activeTask ?: continuationTask)?.turnId != expectedTurnId) {
            val removed = pendingTasks.filter { it.turnId == expectedTurnId }
            if (removed.isEmpty()) return unchanged(false)
            return changed(copy(
                pendingTasks = pendingTasks.filterNot { it.turnId == expectedTurnId },
                completedIdempotencyKeys = completedIdempotencyKeys + removed.map { it.idempotencyKey },
            ), true)
        }
        val currentState = executionState
        if (currentState == null && activeTask == null && continuationTask == null && pendingTasks.isEmpty()) {
            return unchanged(false)
        }
        val effectiveControlState = if (
            controlState == ConversationExecutionState.ControlState.INTERRUPTING ||
            currentState?.controlState == ConversationExecutionState.ControlState.INTERRUPTING
        ) {
            ConversationExecutionState.ControlState.INTERRUPTING
        } else {
            ConversationExecutionState.ControlState.STOPPING
        }
        val currentTurnInstruction = (activeTask ?: continuationTask)?.takeUnless { it.payload is ConversationRuntimeTask.Payload.ApplyPreparedCompaction }?.let { currentTask ->
            Conversation.Message.Instruction.PreviousTurnTerminated(
                turnId = currentTask.turnId.value,
                reason = when (effectiveControlState) {
                    ConversationExecutionState.ControlState.INTERRUPTING ->
                        Conversation.TurnTerminationReason.INTERRUPTED
                    else -> Conversation.TurnTerminationReason.STOPPED
                },
                occurredAt = now,
            )
        }
        val nextPendingTurnTerminationInstructions = mergeTurnTerminationInstructions(
            pendingTurnTerminationInstructions +
                activeInsertions.flatMap { it.turnTerminationInstructions() } +
                pendingTasks.flatMap { it.turnTerminationInstructions() } +
                listOfNotNull(currentTurnInstruction)
        )
        if (activeTask == null) {
            val preservedPendingTasks = pendingTasks.map {
                it.copy(placement = QueuedMessagePlacement.END_OF_TURN)
            }
            val pausedExecutionState = if (preservedPendingTasks.isEmpty()) {
                null
            } else {
                (currentState ?: idleRunningState(now)).copy(
                    controlState = ConversationExecutionState.ControlState.PAUSED,
                    activeTaskId = null,
                    activeExecutor = null,
                    activeTaskStartedAt = null,
                    updatedAt = now,
                )
            }
            return changed(
                copy(
                    executionState = pausedExecutionState,
                    activeTask = null,
                    activeInsertions = emptyList(),
                    continuationTask = null,
                    pendingTasks = preservedPendingTasks,
                    pendingTurnTerminationInstructions = nextPendingTurnTerminationInstructions,
                    lastTurn = if (lastTurn?.turnId == continuationTask?.turnId) lastTurn?.copy(completedAt = now) else lastTurn,
                    lastCompletion = continuationTask?.let { completedAgentWork(it, now, checkNotNull(terminalStatus(effectiveControlState))) }
                        ?: lastCompletion,
                ),
                true,
            )
        }
        return changed(
            copy(
                executionState = checkNotNull(currentState).copy(
                    controlState = effectiveControlState,
                    updatedAt = now,
                ),
                continuationTask = null,
                pendingTurnTerminationInstructions = nextPendingTurnTerminationInstructions,
            ),
            true,
        )
    }

    fun abort(now: Instant): ConversationRuntimeStateTransition<Unit> {
        val interruptedTask = activeTask
        val preservedPendingTasks = (
            activeInsertions.map { it.copy(placement = QueuedMessagePlacement.END_OF_TURN) } +
                pendingTasks.map { it.copy(placement = QueuedMessagePlacement.END_OF_TURN) }
            ).distinctBy { it.id }
        val pausedExecutionState = if (preservedPendingTasks.isEmpty()) {
            null
        } else {
            executionState?.copy(
                controlState = ConversationExecutionState.ControlState.PAUSED,
                activeTaskId = null,
                activeExecutor = null,
                activeTaskStartedAt = null,
                updatedAt = now,
            ) ?: ConversationExecutionState(
                conversationId = conversationId,
                controlState = ConversationExecutionState.ControlState.PAUSED,
                activeTaskId = null,
                updatedAt = now,
            )
        }
        return changed(
            copy(
                executionState = pausedExecutionState,
                activeTask = null,
                activeInsertions = emptyList(),
                continuationTask = null,
                pendingTasks = preservedPendingTasks,
                lastTurn = if (lastTurn?.turnId == (interruptedTask ?: continuationTask)?.turnId) {
                    lastTurn?.finishTask(checkNotNull(interruptedTask ?: continuationTask).id, now, true)
                } else lastTurn,
                lastCompletion = (interruptedTask ?: continuationTask)?.let {
                    val status = terminalStatus(executionState?.controlState)
                    completedAgentWork(it, now, status ?: ConversationRuntimeCompletion.Status.UNKNOWN,
                        if (status == null) ConversationRuntimeCompletion.Reason.ABORTED else null,
                        outcomeUnknown = executionState?.activeTaskStartedAt != null)
                } ?: lastCompletion,
                completedIdempotencyKeys = interruptedTask?.let {
                    completedIdempotencyKeys + it.idempotencyKey
                } ?: completedIdempotencyKeys,
            ),
            Unit,
        )
    }

    fun cancelByMessageId(messageId: Conversation.Message.Id): ConversationRuntimeStateTransition<Boolean> {
        val removedTask = pendingTasks.firstOrNull { it.userMessageIdOrNull() == messageId }
            ?: return unchanged(false)
        return changed(
            copy(
                pendingTasks = pendingTasks.filterNot {
                    it.userMessageIdOrNull() == messageId ||
                        (it.payload as? ConversationRuntimeTask.Payload.AgentResponse)?.rootUserMessageId == messageId
                },
                pendingTurnTerminationInstructions = mergeTurnTerminationInstructions(
                    pendingTurnTerminationInstructions + removedTask.turnTerminationInstructions()
                ),
            ),
            true,
        )
    }

    fun claimActiveInsertions(
        taskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        placement: QueuedMessagePlacement,
    ): ConversationRuntimeStateTransition<List<ConversationRuntimeTask>> {
        if (!confirmActiveTaskOwner(taskId, executor)) return unchanged(emptyList())
        if (activeInsertions.isNotEmpty()) {
            check(activeInsertions.all { it.placement == placement }) {
                "Conversation runtime insertions were already claimed for another safe point"
            }
            return unchanged(activeInsertions)
        }
        // END_OF_TURN was already frozen by claim(), including an empty batch. Never
        // pull later arrivals into a turn that has started. Steer is claimed at a safe point.
        if (placement == QueuedMessagePlacement.END_OF_TURN) return unchanged(emptyList())
        val ready = pendingMessageBatch(placement, requireNotNull(activeTask))
        if (ready.isEmpty()) return unchanged(emptyList())
        val readyIds = ready.mapTo(mutableSetOf()) { it.id }
        return changed(
            copy(
                activeInsertions = ready,
                pendingTasks = pendingTasks.filterNot { it.id in readyIds },
            ),
            ready,
        )
    }

    /** Shared selection policy; callers reserve the result under the coordinator lock. */
    private fun pendingMessageBatch(
        placement: QueuedMessagePlacement,
        anchor: ConversationRuntimeTask,
    ): List<ConversationRuntimeTask> {
        val candidates = pendingTasks.filter { it.placement == placement && it.id != anchor.id }
        if (placement == QueuedMessagePlacement.AFTER_TOOL_RESULT) {
            val first = candidates.firstOrNull() ?: return emptyList()
            return if (first.isThreadVoiceMessage()) listOf(first)
            else candidates.takeWhile { !it.isThreadVoiceMessage() }
        }
        val recipients = anchor.humanBatchRecipients() ?: return emptyList()
        // Do not jump across another actor, recipient set, history operation, or runtime
        // notification. Those tasks retain their own response and execution authority.
        return candidates.takeWhile {
            it.actorUserId == anchor.actorUserId && it.requirements == anchor.requirements &&
                it.humanBatchRecipients() == recipients
        }
    }

    private fun ConversationRuntimeTask.isThreadVoiceMessage(): Boolean =
        userMessageOrNull()?.providerMetadata?.containsKey(ThreadVoiceSession.METADATA_SESSION_ID) == true

    private fun ConversationRuntimeTask.humanBatchRecipients(): Set<AgentDefinition.Id>? {
        val message = userMessageOrNull() ?: return null
        if (actorUserId == null || externalChannel != null ||
            message.role != Conversation.Message.Role.USER ||
            (message.author as? Conversation.Message.Author.User)?.userId != actorUserId ||
            message.instructions.any { it is Conversation.Message.Instruction.Source.Agent } ||
            message.syntheticKind != null || isThreadVoiceMessage()
        ) return null
        return when (val input = payload) {
            is ConversationRuntimeTask.Payload.AgentInvocation -> setOf(input.agentDefinitionId)
            is ConversationRuntimeTask.Payload.PostMessage -> input.autoRespondAgentIds.takeIf {
                it.isNotEmpty() && input.replaceExternalOriginalId == null
            }
            else -> null
        }
    }

    fun readyWorkItem(): ConversationRuntimeWorkItem? {
        val currentState = executionState
        if (currentState?.activeTaskId != null) return null
        if (currentState != null && currentState.controlState != ConversationExecutionState.ControlState.RUNNING) {
            return null
        }
        val task = continuationTask ?: pendingTasks.firstOrNull {
            it.placement == QueuedMessagePlacement.END_OF_TURN
        } ?: return null
        return ConversationRuntimeWorkItem(
            conversationId = conversationId,
            reason = ConversationRuntimeWorkItem.Reason.TASK_SUBMITTED,
            taskId = task.id,
            requirements = task.requirements,
            createdAt = task.createdAt,
        )
    }

    fun listPending(): List<ConversationRuntimeTask> =
        listOfNotNull(continuationTask) + pendingTasks

    fun findIncident(taskId: ConversationRuntimeTask.Id): ConversationRuntimeTaskIncident? =
        incidents.lastOrNull { it.task.id == taskId }

    private fun terminalStatus(control: ConversationExecutionState.ControlState?): ConversationRuntimeCompletion.Status? = when (control) {
        ConversationExecutionState.ControlState.STOPPING -> ConversationRuntimeCompletion.Status.STOPPED
        ConversationExecutionState.ControlState.INTERRUPTING -> ConversationRuntimeCompletion.Status.INTERRUPTED
        else -> null
    }

    private fun completedAgentWork(
        task: ConversationRuntimeTask,
        at: Instant,
        status: ConversationRuntimeCompletion.Status,
        reason: ConversationRuntimeCompletion.Reason? = null,
        errorType: String? = null,
        outcomeUnknown: Boolean = false,
    ): ConversationRuntimeCompletion? {
        if (!task.isAgentWork()) return lastCompletion
        val problems = lastTurn?.takeIf { it.turnId == task.turnId }?.problems.orEmpty()
        return ConversationRuntimeCompletion(task.turnId, task.id, at, status, reason, errorType,
            outcomeUnknown || problems.any { it.outcomeUnknown }, problems.size)
    }

    private fun idleRunningState(now: Instant): ConversationExecutionState =
        ConversationExecutionState(
            conversationId = conversationId,
            controlState = ConversationExecutionState.ControlState.RUNNING,
            activeTaskId = null,
            updatedAt = now,
        )

    private fun incidentTaskOrNull(incident: ConversationRuntimeTaskIncident): ConversationRuntimeTask? {
        if (incident.task.payload is ConversationRuntimeTask.Payload.ExecutionIncident) return null
        return ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("${incident.task.id.value}:incident"),
            conversationId = conversationId,
            actorUserId = incident.task.actorUserId,
            externalChannel = incident.task.externalChannel,
            payload = ConversationRuntimeTask.Payload.ExecutionIncident(incident.task.id),
            placement = QueuedMessagePlacement.END_OF_TURN,
            idempotencyKey = "${incident.task.idempotencyKey}:incident",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(ConversationRuntimeCapability.CONVERSATION_TURN),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = incident.occurredAt,
        )
    }

    private fun clearOperationalState(): ConversationRuntimeSchedulingState =
        copy(
            executionState = null,
            activeTask = null,
            activeInsertions = emptyList(),
            continuationTask = null,
            pendingTasks = emptyList(),
        )

    private fun ConversationRuntimeTask.withTurnTerminationInstructions(
        instructions: List<Conversation.Message.Instruction.PreviousTurnTerminated>,
    ): ConversationRuntimeTask {
        if (instructions.isEmpty()) return this
        val userMessage = when (val input = payload) {
            is ConversationRuntimeTask.Payload.AgentInvocation -> input.userMessage
            is ConversationRuntimeTask.Payload.PostMessage ->
                input.userMessage.takeIf { input.autoRespondAgentIds.isNotEmpty() }
            else -> null
        } ?: return this
        val mergedInstructions = mergeTurnTerminationInstructions(
            userMessage.instructions.filterIsInstance<Conversation.Message.Instruction.PreviousTurnTerminated>() +
                instructions
        )
        val otherInstructions = userMessage.instructions.filterNot {
            it is Conversation.Message.Instruction.PreviousTurnTerminated
        }
        return copy(
            payload = when (val input = payload) {
                is ConversationRuntimeTask.Payload.AgentInvocation -> input.copy(
                    userMessage = userMessage.copy(instructions = mergedInstructions + otherInstructions),
                )
                is ConversationRuntimeTask.Payload.PostMessage -> input.copy(
                    userMessage = userMessage.copy(instructions = mergedInstructions + otherInstructions),
                )
                else -> error("Expected a user message submission")
            },
        )
    }

    private fun ConversationRuntimeTask.turnTerminationInstructions():
        List<Conversation.Message.Instruction.PreviousTurnTerminated> =
        userMessageOrNull()
            ?.instructions
            ?.filterIsInstance<Conversation.Message.Instruction.PreviousTurnTerminated>()
            .orEmpty()

    private fun mergeTurnTerminationInstructions(
        instructions: List<Conversation.Message.Instruction.PreviousTurnTerminated>,
    ): List<Conversation.Message.Instruction.PreviousTurnTerminated> =
        instructions.fold(emptyList()) { merged, instruction ->
            val existingIndex = merged.indexOfFirst { it.turnId == instruction.turnId }
            if (existingIndex < 0) {
                merged + instruction
            } else {
                val existing = merged[existingIndex]
                val preferred = if (
                    instruction.reason == Conversation.TurnTerminationReason.INTERRUPTED &&
                    existing.reason != Conversation.TurnTerminationReason.INTERRUPTED
                ) {
                    instruction
                } else {
                    existing
                }
                merged.toMutableList().apply { this[existingIndex] = preferred }
            }
        }

    private fun <T> unchanged(result: T): ConversationRuntimeStateTransition<T> =
        ConversationRuntimeStateTransition(this, result, changed = false)

    private fun <T> changed(
        state: ConversationRuntimeSchedulingState,
        result: T,
    ): ConversationRuntimeStateTransition<T> =
        ConversationRuntimeStateTransition(state, result, changed = true)
}

data class ConversationRuntimeStateTransition<out T>(
    val state: ConversationRuntimeSchedulingState,
    val result: T,
    val changed: Boolean,
)

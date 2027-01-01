package com.gromozeka.application.service

import com.gromozeka.domain.model.SyntheticMessageKind
import com.gromozeka.domain.model.putSyntheticMessageMetadata
import com.gromozeka.domain.model.syntheticKind

import com.gromozeka.domain.model.AgentAddress
import com.gromozeka.domain.model.AgentDelivery
import com.gromozeka.domain.model.COLLABORATION_MESSAGE_KIND
import com.gromozeka.domain.model.AgentResponseDecision
import com.gromozeka.domain.model.AgentResponseDraft
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.allowsSilentCompletion

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Conversation.Message.BlockState
import com.gromozeka.domain.model.Conversation.Message.ContentItem
import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.RuntimeEnvironmentContext
import com.gromozeka.domain.model.RuntimeEnvironmentExecutor
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.application.service.memory.MEMORY_ENRICH_CONTEXT_TOOL_NAME
import com.gromozeka.application.service.memory.MEMORY_REMEMBER_TOOL_NAME
import com.gromozeka.application.service.memory.MemoryMessageRoutingApplicationService
import com.gromozeka.application.service.memory.MemoryToolResultRenderer
import com.gromozeka.application.service.memory.forMemoryPipeline
import com.gromozeka.domain.model.memory.DirectStructuredMemoryWriteResult
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.nativeCompactionProvider
import com.gromozeka.domain.repository.ThreadMessageRepository
import com.gromozeka.domain.repository.ThreadContextMessages
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.model.ai.requireSupportsInputs
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.AgentPromptAssemblyService
import com.gromozeka.domain.service.ActiveGenerationPublisher
import com.gromozeka.domain.service.ActiveGenerationSnapshot
import com.gromozeka.domain.service.AI_ADMISSION_CONVERSATION_CONTEXT_KEY
import com.gromozeka.domain.service.AI_ADMISSION_TASK_CONTEXT_KEY
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.AiRuntime
import com.gromozeka.domain.service.AiRuntimeProvider
import com.gromozeka.domain.service.AiToolProvider
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.ConversationRequestEnricher
import com.gromozeka.domain.service.ConversationHistoryMutation
import com.gromozeka.domain.service.ConversationHistoryMutationKind
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeCoordinator
import com.gromozeka.domain.service.ConversationRuntimeTaskOutcome
import com.gromozeka.domain.service.ProactiveCompaction
import com.gromozeka.domain.service.ConversationRuntimeCompletion
import com.gromozeka.domain.service.ConversationRuntimeTaskIncident
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.domain.service.ConversationRuntimeStateSyncService
import com.gromozeka.domain.service.QueuedMessagePlacement
import com.gromozeka.domain.service.ConversationRuntimeTaskRequirements
import com.gromozeka.domain.service.ConversationRuntimeCapability
import com.gromozeka.domain.service.ConversationRuntimeExecutorIdentity
import com.gromozeka.domain.service.ConversationRuntimeTaskTarget
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.TOOL_CONTEXT_AGENT_DEFINITION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_CONVERSATION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_PROJECT_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_TARGET_MESSAGE_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_THREAD_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_USER_ID
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import com.gromozeka.shared.uuid.uuid7
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * LLM-agnostic service for managing conversation with AI using User-Controlled Tool Execution.
 *
 * Uses blocking call() instead of streaming for better provider compatibility.
 * Tool execution loop:
 * 1. Call ChatModel with internalToolExecutionEnabled=false
 * 2. Check if the response contains tool calls
 * 3. Execute tool calls in parallel
 * 4. Send tool results back to the model
 * 5. Repeat until no more tool calls
 * 6. Auto-remember thread to typed memory if enabled (after final response)
 */
@Service
@ConditionalOnProperty(
    name = ["gromozeka.runtime.server.enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class ConversationEngineService(
    private val aiRuntimeProvider: AiRuntimeProvider,
    private val aiToolProvider: AiToolProvider,
    private val agentDomainService: AgentDomainService,
    private val agentPromptAssemblyService: AgentPromptAssemblyService,
    private val toolApprovalService: ToolApprovalService,
    private val toolExecutionTaskService: ConversationToolExecutionTaskService,
    private val conversationService: ConversationDomainService,
    private val conversationHistory: ConversationHistoryReadService,
    private val contextHistory: ThreadMessageRepository,
    private val conversationMessageAppender: ConversationRuntimeMessageAppender,
    private val historyMutationExecutor: ConversationRuntimeHistoryMutationExecutor,
    private val compactions: ConversationCompactionService,
    private val memoryApplicationService: MemoryApplicationService,
    private val memoryToolApplicationService: MemoryToolApplicationService,
    private val backgroundActivityCompletionApplicationService: BackgroundActivityCompletionApplicationService,
    private val memoryMessageRoutingApplicationService: MemoryMessageRoutingApplicationService,
    private val toolCallSequenceFixerService: ToolCallSequenceFixerService,
    private val settingsProvider: com.gromozeka.domain.service.SettingsProvider,
    private val aiConfigurationProvider: AiConfigurationProvider,
    private val runtimeCoordinator: ConversationRuntimeCoordinator,
    private val runtimeStateSyncService: ConversationRuntimeStateSyncService,
    private val distributedToolCatalog: DistributedAiToolCatalog,
    private val agentSkillRuntimeCatalogService: AgentSkillRuntimeCatalogService,
    private val aiToolRuntimeCatalogService: AiToolRuntimeCatalogService,
    private val aiToolCapabilityCatalogService: AiToolCapabilityCatalogService,
    private val toolRoutingService: ConversationRuntimeToolRoutingService,
    private val artifactService: ConversationArtifactApplicationService,
    private val activeGenerationPublisher: ActiveGenerationPublisher,
    private val messageTemporalContextService: MessageTemporalContextService,
    private val stickyMessageInstructionService: StickyMessageInstructionService,
    private val suggestedRepliesGenerationService: SuggestedRepliesGenerationService,
    private val conversationPins: ConversationPinnedPrompt,
    private val requestEnrichers: List<ConversationRequestEnricher> = emptyList(),
    private val collaboration: AgentCollaborationService? = null,
    private val responseReview: AgentResponseReviewService? = null,
    private val asyncAdmission: AsyncToolAdmissionService? = null,
) : ConversationRuntimeTaskRunner {
    private val log = KLoggers.logger(this)

    override suspend fun runRuntimeTask(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        emit: suspend (ConversationRuntimeTaskRunner.Emission) -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val emitMessage: suspend (Conversation.Message) -> Unit = { emit(ConversationRuntimeTaskRunner.Emission.Message(it)) }
        val completeResponse: suspend () -> Unit = { emit(ConversationRuntimeTaskRunner.Emission.ResponseCompleted) }
        compactions.reconcileHistoryMutations(task.conversationId)
        return when (val payload = task.payload) {
            is ConversationRuntimeTask.Payload.PostMessage -> runPostMessageStep(task, executor, payload, emitMessage)
            is ConversationRuntimeTask.Payload.AgentInvocation ->
                runAgentInvocationStep(task, executor, payload, emitMessage)
            is ConversationRuntimeTask.Payload.AgentResponse -> {
                val userMessage = conversationHistory.findMessage(task.conversationId, payload.rootUserMessageId)
                    ?: error("Agent response source message is no longer in the conversation")
                runAgentInvocationStep(
                    task, executor,
                    ConversationRuntimeTask.Payload.AgentInvocation(userMessage, payload.agentDefinitionId),
                    emitMessage,
                )
            }
            is ConversationRuntimeTask.Payload.HistoryMutation ->
                runHistoryMutationStep(task, executor, payload)
            is ConversationRuntimeTask.Payload.ApplyPreparedCompaction -> runPreparedCompactionStep(task, executor, payload)
            is ConversationRuntimeTask.Payload.LlmCall -> runLlmCallStep(task, executor, payload, emitMessage, completeResponse)
            is ConversationRuntimeTask.Payload.ResponseReview -> runResponseReviewStep(task, executor, payload, emitMessage)
            is ConversationRuntimeTask.Payload.ToolExecution ->
                toolExecutionTaskService.run(task, executor, payload, emitMessage)
            is ConversationRuntimeTask.Payload.ToolResultProcessing ->
                runToolResultProcessingStep(task, executor, payload, emitMessage, completeResponse)
            is ConversationRuntimeTask.Payload.MemoryRecall -> runMemoryRecallStep(task, executor, payload, emitMessage)
            is ConversationRuntimeTask.Payload.MemoryRunCompletion ->
                runMemoryRunCompletionStep(task, executor, payload, emitMessage)
            is ConversationRuntimeTask.Payload.BackgroundActivityCompletion ->
                runBackgroundActivityCompletionStep(task, executor, payload, emitMessage)
            is ConversationRuntimeTask.Payload.ExecutionIncident ->
                runExecutionIncidentStep(task, executor, payload, emitMessage)
        }
    }

    private suspend fun runPreparedCompactionStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.ApplyPreparedCompaction,
    ): ConversationRuntimeTaskOutcome {
        ensureRuntimeTaskOwner(task.conversationId, task.id, executor)
        val prepared = runtimeCoordinator.proactiveCompaction(task.conversationId)
            ?.takeIf { it.id == payload.preparationId && it.status == ProactiveCompaction.Status.READY }
            ?: return ConversationRuntimeTaskOutcome.CompleteWithoutNotification
        check(task.actorUserId == prepared.actorUserId) { "Compaction application actor changed" }
        val conversation = requireNotNull(conversationService.findById(task.conversationId))
        requireActorConnected(task, conversation)
        try {
            val context = buildConversationRuntimeContext(prepared.agentId, conversation, executor, readOnlySnapshot = true)
            val assembled = assembleRuntimeRequest(
                task = task,
                conversation = conversation,
                context = context,
                rootUserMessageId = null,
                diagnosticId = "${prepared.id}:apply",
                readOnlySnapshot = true,
            )
            compactions.applyPreparedIfReady(task, conversation, context.agent, context.runtimeSystemPrompts, assembled.request) {
                ensureRuntimeTaskOwner(task.conversationId, task.id, executor)
            }
        } catch (_: ContextSnapshotUnavailableException) {
            if (compactions.discardPreparedIfCurrent(prepared)) {
                log.debug { "COMPACTION phase=discarded id=${prepared.id} reason=application_snapshot_unavailable" }
            }
        }
        return ConversationRuntimeTaskOutcome.CompleteWithoutNotification
    }

    private suspend fun afterCommittedModelResponse(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        conversation: Conversation,
        context: ConversationRuntimeStepContext,
        request: AiRuntimeRequest,
    ): Conversation {
        suspend fun apply() = compactions.applyPreparedIfReady(
            task, conversation, context.agent, context.runtimeSystemPrompts, request,
        ) {
            ensureRuntimeTaskOwner(conversation.id, task.id, executor)
        }
        apply()?.let { return it }
        val captured = request.copy(options = request.options.copy(toolContext = request.options.toolContext + buildMap {
            put(TOOL_CONTEXT_CONVERSATION_ID, conversation.id.value)
            put(TOOL_CONTEXT_THREAD_ID, conversation.currentThread.value)
            put(TOOL_CONTEXT_PROJECT_ID, conversation.projectId.value)
            put(TOOL_CONTEXT_AGENT_DEFINITION_ID, context.agent.id.value)
            task.actorUserId?.let { put(TOOL_CONTEXT_USER_ID, it.value) }
            put(AI_ADMISSION_CONVERSATION_CONTEXT_KEY, conversation.id.value)
            put(AI_ADMISSION_TASK_CONTEXT_KEY, task.id.value)
        }))
        compactions.prepareAfterResponse(
            task,
            executor,
            conversation,
            context.agent,
            captured,
            context.runtime.tokenEstimator,
            promptScope = context.runtimeSystemPrompts,
        )
        // A fast preparation can become READY at this same boundary. A later result has its durable application task.
        return apply() ?: conversation
    }

    private suspend fun afterAcceptedResponseReview(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        conversation: Conversation,
        draft: AgentResponseDraft,
    ): Conversation {
        return try {
            val context = buildConversationRuntimeContext(
                draft.endpoint.agentId, conversation, executor, readOnlySnapshot = true)
            val assembled = assembleRuntimeRequest(
                task = task,
                conversation = conversation,
                context = context,
                rootUserMessageId = null,
                diagnosticId = "${draft.id}:accepted-review",
                readOnlySnapshot = true,
            )
            afterCommittedModelResponse(
                task, executor, conversation, context,
                assembled.request.copy(systemPrompts = assembled.unpinnedPrompts),
            )
        } catch (_: ContextSnapshotUnavailableException) {
            log.debug { "COMPACTION phase=skipped task=${task.id.value} reason=review_snapshot_unavailable" }
            conversation
        }
    }

    private suspend fun runHistoryMutationStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.HistoryMutation,
    ): ConversationRuntimeTaskOutcome {
        ensureRuntimeTaskOwner(task.conversationId, task.id, executor)
        requireActorConnected(task)
        try {
            historyMutationExecutor.execute(
                conversationId = task.conversationId,
                mutation = payload.mutation,
                expectedThreadId = payload.expectedThreadId,
                task = task,
                nativeCompactRequest = { conversation, agent ->
                    val context = buildConversationRuntimeContext(agent.id, conversation, executor, readOnlySnapshot = true)
                    val assembled = assembleRuntimeRequest(
                        task = task,
                        conversation = conversation,
                        context = context,
                        rootUserMessageId = null,
                        diagnosticId = "${task.id.value}:manual-compaction",
                        readOnlySnapshot = true,
                    )
                    assembled.request.copy(systemPrompts = assembled.unpinnedPrompts)
                },
            ) {
                ensureRuntimeTaskOwner(task.conversationId, task.id, executor)
            }
        } finally {
            if (currentCoroutineContext().isActive) {
                reprepareAfterHistoryMutationsIfReady(task, executor)
            }
        }
        val kind = when (payload.mutation) {
            is ConversationHistoryMutation.Edit -> ConversationHistoryMutationKind.EDIT
            is ConversationHistoryMutation.Delete -> ConversationHistoryMutationKind.DELETE
            is ConversationHistoryMutation.Compact -> ConversationHistoryMutationKind.COMPACT
        }
        return ConversationRuntimeTaskOutcome.HistoryChanged(kind)
    }

    private suspend fun reprepareAfterHistoryMutationsIfReady(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
    ) {
        val expected = runtimeCoordinator.proactiveCompaction(task.conversationId)
            ?.takeIf { it.status == ProactiveCompaction.Status.CANCELLED && it.reprepareAfterHistoryMutation }
            ?: return
        val pendingMutation = runtimeCoordinator.schedulingSnapshot(task.conversationId).pendingTasks
            .any { it.payload is ConversationRuntimeTask.Payload.HistoryMutation }
        if (pendingMutation) return

        var started = false
        try {
            if (task.actorUserId == expected.actorUserId) {
                val conversation = requireNotNull(conversationService.findById(task.conversationId))
                val context = buildConversationRuntimeContext(expected.agentId, conversation, executor, readOnlySnapshot = true)
                val assembledRequest = assembleRuntimeRequest(
                    task = task,
                    conversation = conversation,
                    context = context,
                    rootUserMessageId = null,
                    diagnosticId = "${expected.id}:history-mutation-reprepare",
                    readOnlySnapshot = true,
                )
                started = compactions.prepareAfterResponse(
                    task = task,
                    executor = executor,
                    conversation = conversation,
                    agent = context.agent,
                    request = assembledRequest.request.copy(systemPrompts = assembledRequest.unpinnedPrompts),
                    tokenEstimator = context.runtime.tokenEstimator,
                    promptScope = context.runtimeSystemPrompts,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            log.warn(error) {
                "Proactive compaction recheck failed after history mutation: " +
                    "conversation=${task.conversationId.value} task=${task.id.value} type=${error::class.simpleName}"
            }
        }
        if (!started) {
            if (runtimeCoordinator.finishHistoryMutationReprepare(expected, task.id)) {
                runtimeStateSyncService.invalidate(task.conversationId)
            }
        }
    }

    private suspend fun runPostMessageStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.PostMessage,
        emitMessage: suspend (Conversation.Message) -> Unit,
    ): ConversationRuntimeTaskOutcome {
        ensureRuntimeTaskOwner(task.conversationId, task.id, executor)
        requireActorConnected(task)
        payload.replaceExternalOriginalId?.let { originalId ->
            require(task.externalChannel != null && payload.autoRespondAgentIds.isEmpty())
            historyMutationExecutor.replaceExternalMessage(originalId, payload.userMessage)
            return ConversationRuntimeTaskOutcome.HistoryChanged(ConversationHistoryMutationKind.EDIT)
        }
        val agentIds = payload.autoRespondAgentIds.sortedBy { it.value }
        if (agentIds.isNotEmpty()) {
            require(payload.userMessage.role == Conversation.Message.Role.USER) {
                "Only user messages can trigger automatic responses"
            }
            val firstResponse = runAgentInvocationStep(
                task, executor,
                ConversationRuntimeTask.Payload.AgentInvocation(payload.userMessage, agentIds.first()),
                emitMessage,
            )
            check(firstResponse is ConversationRuntimeTaskOutcome.Continue)
            return firstResponse.copy(
                queuedAgentResponses = agentIds.drop(1).map { agentId ->
                    val responseId = "${task.id.value}:agent:${agentId.value}"
                    ConversationRuntimeTask(
                        id = ConversationRuntimeTask.Id(responseId),
                        conversationId = task.conversationId,
                        actorUserId = task.actorUserId,
                        payload = ConversationRuntimeTask.Payload.AgentResponse(payload.userMessage.id, agentId),
                        placement = QueuedMessagePlacement.END_OF_TURN,
                        idempotencyKey = "${task.idempotencyKey}:agent:${agentId.value}",
                        requirements = task.requirements,
                        createdAt = task.createdAt,
                    )
                },
            )
        }
        if (addRuntimeMessageIfMissing(task.conversationId, payload.userMessage)) {
            emitMessage(payload.userMessage)
        }
        return ConversationRuntimeTaskOutcome.CompleteWithoutNotification
    }

    private suspend fun runAgentInvocationStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.AgentInvocation,
        emitMessage: suspend (Conversation.Message) -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val conversationId = task.conversationId
        ensureRuntimeTaskOwner(conversationId, task.id, executor)
        val conversation = conversationService.findById(conversationId)
            ?: throw IllegalStateException("Conversation not found: $conversationId")
        payload.expectedThreadId?.let { expectedThreadId ->
            require(conversation.currentThread == expectedThreadId) {
                "Conversation thread changed before the bound message could be delivered"
            }
        }
        requireActorConnected(task, conversation)
        if (collaboration?.validateMessage(payload.userMessage) == false) return ConversationRuntimeTaskOutcome.Cancelled
        val context = buildConversationRuntimeContext(payload.agentDefinitionId, conversation, executor)
        appendUserMessageWithAutomaticMemory(
            conversationId = conversationId,
            conversation = conversation,
            runtimeContext = context.runtimeContext,
            userMessage = payload.userMessage,
            agent = context.agent,
            memorySystemPrompts = context.memorySystemPrompts,
            memoryPipelineTools = context.memoryPipelineTools,
            automaticMemoryRememberEnabled = context.automaticMemoryRememberEnabled,
            automaticMemoryRecallEnabled = context.automaticMemoryRecallEnabled,
        ).forEach { emitMessage(it) }
        // Use the same reserved-batch emission as Steer, but only the turn-start snapshot
        // captured with this root's claim. Later END_OF_TURN input must stay queued.
        val queued = emitQueuedRuntimeMessagesAtSafePoint(
            conversationId, task.id, executor, QueuedMessagePlacement.END_OF_TURN,
            conversation, context.runtimeContext, context.memorySystemPrompts, context.memoryPipelineTools,
            context.automaticMemoryRememberEnabled, context.automaticMemoryRecallEnabled,
        )
        queued.messages.forEach { emitMessage(it) }

        val fixResult = toolCallSequenceFixerService.fixNonSequentialPairs(conversationId)
        if (fixResult.fixed) {
            log.info {
                "Fixed non-sequential ToolCall/ToolResult pairs: " +
                "added ${fixResult.addedResults} error results, " +
                "converted ${fixResult.convertedResults} orphaned results"
            }
        }

        return ConversationRuntimeTaskOutcome.Continue(
            llmCallTask(
                parentTask = task,
                conversationId = conversationId,
                rootUserMessageId = payload.userMessage.id,
                agentDefinitionId = payload.agentDefinitionId,
                iteration = 1,
                actorUserId = task.actorUserId,
            ),
        )
    }

    private suspend fun runLlmCallStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.LlmCall,
        emitMessage: suspend (Conversation.Message) -> Unit,
        completeResponse: suspend () -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val diagnosticStartedAt = System.nanoTime()
        val diagnosticId = uuid7().toString()
        log.debug {
            "AI_TURN_TRACE call=$diagnosticId task=${task.id.value} phase=preparing iteration=${payload.iteration}"
        }
        val conversationId = task.conversationId
        var conversation = conversationService.findById(conversationId)
            ?: throw IllegalStateException("Conversation not found: $conversationId")
        requireActorConnected(task, conversation)
        val context = buildConversationRuntimeContext(payload.agentDefinitionId, conversation, executor)
        log.debug {
            "AI_TURN_TRACE call=$diagnosticId phase=context_ready " +
                "elapsedMs=${(System.nanoTime() - diagnosticStartedAt) / 1_000_000}"
        }

        if (payload.iteration > MAX_TOOL_LOOP_ITERATIONS) {
            collaboration?.failRequest(payload.rootUserMessageId, "Recipient reached the execution iteration limit")
            val errorMessage = AiConversationMessageMapper.createErrorMessage(
                conversationId,
                "Tool execution loop exceeded maximum iterations ($MAX_TOOL_LOOP_ITERATIONS)",
                "max_iterations"
            ).copy(id = runtimeMessageId(task.id, "max-iterations"))
            val added = addRuntimeMessageIfMissing(conversationId, errorMessage)
            if (added) {
                emitMessage(errorMessage)
            }
            if (added && context.automaticMemoryRememberEnabled) {
                routeMessageThroughMemoryRouter(
                    conversationId,
                    conversation.currentThread,
                    errorMessage,
                    context.agent,
                    context.runtimeContext,
                    context.memorySystemPrompts,
                    context.memoryPipelineTools,
                )
            }
            return failAgentTurn(payload.rootUserMessageId, ConversationRuntimeCompletion.Reason.ITERATION_LIMIT)
        }

        val beforeModel = emitQueuedRuntimeMessagesAtSafePoint(
            conversationId, task.id, executor, QueuedMessagePlacement.AFTER_TOOL_RESULT,
            conversation, context.runtimeContext, context.memorySystemPrompts, context.memoryPipelineTools,
            context.automaticMemoryRememberEnabled, context.automaticMemoryRecallEnabled,
        )
        if (beforeModel.consumedTasks) {
            beforeModel.messages.forEach { emitMessage(it) }
            return ConversationRuntimeTaskOutcome.Continue(llmCallTask(task, conversationId, payload.rootUserMessageId,
                payload.agentDefinitionId, payload.iteration + 1, beforeModel.actorUserId, payload.afterCompaction),
                backgroundDeliveryReceipts = beforeModel.backgroundDeliveryReceipts)
        }

        val activeCollaboration = collaboration.takeIf { conversation.externalChannel == null }
        val assembledRequest = assembleRuntimeRequest(
            task = task,
            conversation = conversation,
            context = context,
            rootUserMessageId = payload.rootUserMessageId,
            diagnosticId = diagnosticId,
            readOnlySnapshot = false,
        )
        val baseRequest = assembledRequest.request
        var currentMessages = assembledRequest.rawMessages

        val compacted = compactions.compactIfNeeded(task, conversation, context.agent, context.runtime, baseRequest,
            payload.afterCompaction,
            promptScope = context.runtimeSystemPrompts, unpinnedPrompts = assembledRequest.unpinnedPrompts) {
            ensureRuntimeTaskOwner(conversationId, task.id, executor)
            check(agentDomainService.findById(context.agent.id) == context.agent) { "Agent changed during compaction" }
        }
        if (compacted != null) {
            return ConversationRuntimeTaskOutcome.Continue(llmCallTask(task, conversationId, payload.rootUserMessageId,
                payload.agentDefinitionId, payload.iteration + 1, task.actorUserId, afterCompaction = true))
        }
        val runtimeRequest = if (activeCollaboration != null && context.supportsSilentCompletion() &&
            canFinishWithoutReply(activeCollaboration, task, payload, currentMessages)
        ) {
            val inlineSuggestions = context.suggestedRepliesSettings.mode == UserProfile.SuggestedRepliesSettings.Mode.INLINE
            baseRequest.copy(
                systemPrompts = baseRequest.systemPrompts + AssistantResponseFormatContract.silentCompletionInstruction(inlineSuggestions),
                options = baseRequest.options.copy(responseFormat = AssistantResponseFormatContract.runtimeResponseFormat(
                    context.assistantResponseFormat, inlineSuggestions, allowSilentCompletion = true,
                )),
            ).withFinalRuntimeTranslationControl()
        } else baseRequest
        val generationStartedAt = Clock.System.now()
        log.debug {
            "AI_TURN_TRACE call=$diagnosticId phase=request_ready messages=${assembledRequest.runtimeMessageCount} " +
                "tools=${runtimeRequest.tools.size} elapsedMs=${(System.nanoTime() - diagnosticStartedAt) / 1_000_000}"
        }
        val activeGeneration = ActiveGenerationSnapshot(
            generationId = uuid7(),
            conversationId = conversationId,
            taskId = task.id,
            provider = context.provider.name,
            modelName = context.modelName,
            iteration = payload.iteration,
            phase = ActiveGenerationSnapshot.Phase.WAITING_FOR_MODEL,
            startedAt = generationStartedAt,
            updatedAt = generationStartedAt,
            inputMessageCount = runtimeRequest.messages.size,
            inputContentItemCount = runtimeRequest.messages.sumOf { it.content.size },
            systemPromptCount = runtimeRequest.systemPrompts.size,
            availableToolCount = runtimeRequest.tools.size,
        )
        val runtimeResponse = try {
            publishActiveGeneration(activeGeneration)
            try {
                log.info { "Calling LLM runtime: model=${context.modelName}, provider=${context.provider}, iteration=${payload.iteration}" }
                ensureRuntimeTaskOwner(conversationId, task.id, executor)
                AiConversationMessageMapper.prepareResponse(context.runtime.call(runtimeRequest)).also { response ->
                    if (response.outcome == AiStepOutcome.SILENT) {
                        check(runtimeRequest.options.responseFormat.allowsSilentCompletion && activeCollaboration != null) {
                            "Model returned silent completion for a turn that requires a reply"
                        }
                        check(response.messages.all { it.content.singleOrNull() is ContentItem.ContextCompactionResult }) {
                            "Silent completion included assistant output besides a provider checkpoint"
                        }
                        check(canFinishWithoutReply(activeCollaboration, task, payload, currentMessages)) {
                            "A collaboration obligation changed during silent completion"
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(e) { "Chat call error" }
                activeCollaboration?.failRequest(payload.rootUserMessageId, "Recipient model call failed: ${e::class.simpleName}")
                if (java.lang.Boolean.getBoolean("gromozeka.memory.routing.failFast")) {
                    throw e
                }
                ensureRuntimeTaskOwner(conversationId, task.id, executor)
                val errorMessage = AiConversationMessageMapper
                    .createErrorMessage(conversationId, e)
                    .copy(id = runtimeMessageId(task.id, "llm-error"))
                val added = addRuntimeMessageIfMissing(conversationId, errorMessage)
                if (added) {
                    emitMessage(errorMessage)
                }
                if (added && context.automaticMemoryRememberEnabled) {
                    routeMessageThroughMemoryRouter(
                        conversationId,
                        conversation.currentThread,
                        errorMessage,
                        context.agent,
                        context.runtimeContext,
                        context.memorySystemPrompts,
                        context.memoryPipelineTools,
                    )
                }
                return failAgentTurn(payload.rootUserMessageId, ConversationRuntimeCompletion.Reason.MODEL_ERROR, e::class.simpleName)
            }
        } finally {
            clearActiveGeneration(activeGeneration)
        }

        log.info {
            "Runtime response received: assistantMessages=${runtimeResponse.messages.size}, " +
                "toolCalls=${runtimeResponse.toolCalls.size}, finishReason=${runtimeResponse.finishReason}"
        }
        log.debug {
            "AI_TURN_TRACE call=$diagnosticId phase=model_completed " +
                "elapsedMs=${(System.nanoTime() - diagnosticStartedAt) / 1_000_000}"
        }
        ensureRuntimeTaskOwner(conversationId, task.id, executor)

        val outcome = runtimeResponse.outcome
        val allToolCalls = runtimeResponse.toolCalls
        var mappedAssistantMessages = AiConversationMessageMapper
            .toConversationMessages(
                conversationId = conversationId,
                response = runtimeResponse,
                author = Conversation.Message.Author.Agent(
                    agentDefinitionId = context.agent.id,
                    displayName = context.agent.name,
                ),
            )
            .withRuntimeMessageIds(task.id, "assistant")
            .map { artifactService.persistAndCommitMessageOutputs(conversation, task.actorUserId, it) }
        val nativeCheckpoints = mappedAssistantMessages.takeWhile { it.content.singleOrNull() is ContentItem.ContextCompactionResult }
        check(mappedAssistantMessages.drop(nativeCheckpoints.size).none { message ->
            message.content.any { it is ContentItem.ContextCompactionResult }
        }) { "Provider checkpoint must precede the continuation it generated" }
        check(nativeCheckpoints.isEmpty() || (!outcome.isFailure && outcome != AiStepOutcome.REFUSED)) {
            "Provider generation failed after compaction; its checkpoint was not committed"
        }
        for (checkpoint in nativeCheckpoints) {
            conversation = compactions.commitNative(task, conversation, checkpoint, runtimeRequest.messages.map { it.id }) {
                ensureRuntimeTaskOwner(conversationId, task.id, executor)
            }
        }
        if (nativeCheckpoints.isNotEmpty()) {
            // Only new outputs generated AFTER this checkpoint get its replay scope; archived messages are untouched.
            mappedAssistantMessages = mappedAssistantMessages.drop(nativeCheckpoints.size).map { message ->
                message.copy(providerMetadata = JsonObject(message.providerMetadata +
                    (com.gromozeka.domain.model.ai.AI_REPLAY_THREAD_METADATA_KEY to JsonPrimitive(conversation.currentThread.value))))
            }
            currentMessages = loadRuntimeMessages(conversation, context.connectionKind).messages
        }
        if (outcome == AiStepOutcome.COMPLETE && allToolCalls.isEmpty() && activeCollaboration != null && responseReview != null) {
            val draft = responseReview.prepare(
                task, payload, conversation, currentMessages, mappedAssistantMessages,
            )
            if (draft != null) return ConversationRuntimeTaskOutcome.Continue(
                ConversationRuntimeTask(
                    id = ConversationRuntimeTask.Id("${draft.id}:check"), conversationId = conversationId,
                    turnId = task.turnId, parentTaskId = task.id, actorUserId = task.actorUserId,
                    payload = ConversationRuntimeTask.Payload.ResponseReview(draft.id, payload.agentDefinitionId),
                    placement = QueuedMessagePlacement.END_OF_TURN, idempotencyKey = "${draft.id}:check",
                    requirements = task.requirements, createdAt = Clock.System.now(),
                )
            )
        }
        val assistantMessages = when {
            outcome != AiStepOutcome.COMPLETE -> mappedAssistantMessages.withSuggestedReplies(emptyList())
            context.suggestedRepliesSettings.mode == UserProfile.SuggestedRepliesSettings.Mode.DISABLED ->
                mappedAssistantMessages.withSuggestedReplies(emptyList())
            context.suggestedRepliesSettings.mode == UserProfile.SuggestedRepliesSettings.Mode.INLINE ->
                mappedAssistantMessages
            else -> generateSeparateSuggestedReplies(
                task = task,
                conversation = conversation,
                currentMessages = currentMessages,
                assistantMessages = mappedAssistantMessages,
                settings = context.suggestedRepliesSettings,
                agentDefinitionId = context.agent.id,
                actorUserId = task.actorUserId,
            )
        }
        ensureRuntimeTaskOwner(conversationId, task.id, executor)

        assistantMessages.forEach { message ->
            ensureRuntimeTaskOwner(conversationId, task.id, executor)
            val added = addRuntimeMessageIfMissing(conversationId, message)
            if (added) {
                emitMessage(message)
                log.debug {
                    "AI_TURN_TRACE call=$diagnosticId phase=message_emitted " +
                        "elapsedMs=${(System.nanoTime() - diagnosticStartedAt) / 1_000_000}"
                }
            }
            if (added && context.automaticMemoryRememberEnabled) {
                routeMessageThroughMemoryRouter(
                    conversationId,
                    conversation.currentThread,
                    message,
                    context.agent,
                    context.runtimeContext,
                    context.memorySystemPrompts,
                    context.memoryPipelineTools,
                )
            }
        }
        if (outcome.isFailure) {
            val errorMessage = AiConversationMessageMapper.createErrorMessage(
                conversationId,
                "Model response ${outcome.name.lowercase()}: ${runtimeResponse.finishReason ?: "unspecified reason"}. No actions were executed.",
            ).copy(id = runtimeMessageId(task.id, "llm-incomplete"))
            if (addRuntimeMessageIfMissing(conversationId, errorMessage)) emitMessage(errorMessage)
            return failAgentTurn(payload.rootUserMessageId, ConversationRuntimeCompletion.Reason.MODEL_RESPONSE_INCOMPLETE)
        }
        if (outcome == AiStepOutcome.REFUSED) {
            return failAgentTurn(payload.rootUserMessageId, ConversationRuntimeCompletion.Reason.MODEL_REFUSED)
        }
        if (outcome != AiStepOutcome.SILENT) {
            conversation = afterCommittedModelResponse(task, executor, conversation, context,
                baseRequest.copy(systemPrompts = assembledRequest.unpinnedPrompts,
                    messages = (if (nativeCheckpoints.isEmpty()) baseRequest.messages else currentMessages) + assistantMessages))
        }
        // A model-only answer has no tool-result step. Do not strand human steering until a new turn.
        // If the model returned tool calls, keep their call/result pairs intact and use the existing tool boundary.
        if (allToolCalls.isEmpty()) {
            val afterModel = emitQueuedRuntimeMessagesAtSafePoint(
                conversationId, task.id, executor, QueuedMessagePlacement.AFTER_TOOL_RESULT,
                conversation, context.runtimeContext, context.memorySystemPrompts, context.memoryPipelineTools,
                context.automaticMemoryRememberEnabled, context.automaticMemoryRecallEnabled,
            )
            if (afterModel.requiresModelResponse) {
                // A final answer stays complete when later input starts another response in the same turn.
                if (outcome == AiStepOutcome.COMPLETE) completeResponse()
                afterModel.messages.forEach { emitMessage(it) }
                return ConversationRuntimeTaskOutcome.Continue(llmCallTask(task, conversationId, payload.rootUserMessageId,
                    payload.agentDefinitionId, payload.iteration + 1, afterModel.actorUserId),
                    backgroundDeliveryReceipts = afterModel.backgroundDeliveryReceipts)
            }
        }
        if (outcome == AiStepOutcome.CONTINUE) {
            return ConversationRuntimeTaskOutcome.Continue(
                llmCallTask(
                    parentTask = task,
                    conversationId = conversationId,
                    rootUserMessageId = payload.rootUserMessageId,
                    agentDefinitionId = payload.agentDefinitionId,
                    iteration = payload.iteration + 1,
                    actorUserId = task.actorUserId,
                ),
            )
        }
        if (allToolCalls.isNotEmpty()) {
            when (
                val routing = toolRoutingService.route(
                    conversation = conversation,
                    project = context.project,
                    toolCalls = allToolCalls,
                    catalog = context.toolCatalog,
                )
            ) {
                is ConversationRuntimeToolRoutingResult.Accepted -> {
                    return ConversationRuntimeTaskOutcome.Continue(
                        toolExecutionTask(
                            parentTask = task,
                            conversationId = conversationId,
                            rootUserMessageId = payload.rootUserMessageId,
                            agentDefinitionId = payload.agentDefinitionId,
                            iteration = payload.iteration,
                            toolCalls = allToolCalls,
                            routing = routing,
                            modelVisibleToolNames = runtimeRequest.tools
                                .map { it.definition.name }
                                .distinct(),
                            actorUserId = task.actorUserId,
                        ),
                    )
                }

                is ConversationRuntimeToolRoutingResult.Rejected -> {
                    val toolResultMessageId = runtimeMessageId(task.id, "tool-routing-error")
                    val toolResultMessage = Conversation.Message(
                        id = toolResultMessageId,
                        conversationId = conversationId,
                        role = Conversation.Message.Role.USER,
                        content = routing.errors.map { error ->
                            ContentItem.ToolResult(
                                toolUseId = error.toolCallId,
                                toolName = error.toolName,
                                result = listOf(ContentItem.ToolResult.Data.Text(error.message)),
                                isError = true,
                            )
                        },
                        providerMetadata = buildJsonObject {
                            putSyntheticMessageMetadata(SyntheticMessageKind.TOOL_ROUTING_ERROR)
                        },
                        createdAt = Clock.System.now(),
                    )
                    if (addRuntimeMessageIfMissing(conversationId, toolResultMessage)) {
                        emitMessage(toolResultMessage)
                    }
                    return ConversationRuntimeTaskOutcome.Continue(
                        toolResultProcessingTask(
                            parentTask = task,
                            conversationId = conversationId,
                            rootUserMessageId = payload.rootUserMessageId,
                            toolResultMessageId = toolResultMessageId,
                            agentDefinitionId = payload.agentDefinitionId,
                            iteration = payload.iteration,
                            returnDirect = false,
                            actorUserId = task.actorUserId,
                        ),
                    )
                }
            }
        }

        val memoryRecallTask = pendingMemoryRecallTaskIfNeeded(
            parentTask = task,
            conversationId = conversationId,
            threadId = conversation.currentThread,
            rootUserMessageId = payload.rootUserMessageId,
            agentDefinitionId = payload.agentDefinitionId,
            nextLlmIteration = payload.iteration + 1,
            automaticMemoryRecallEnabled = context.automaticMemoryRecallEnabled,
            actorUserId = task.actorUserId,
        )
        if (memoryRecallTask != null) return ConversationRuntimeTaskOutcome.Continue(memoryRecallTask)
        if (outcome == AiStepOutcome.SILENT) {
            log.info { "Agent turn completed without a message: task=${task.id.value}" }
            return ConversationRuntimeTaskOutcome.CompleteWithoutNotification
        }
        return ConversationRuntimeTaskOutcome.CompleteTurn
    }

    private suspend fun canFinishWithoutReply(
        collaboration: AgentCollaborationService,
        task: ConversationRuntimeTask,
        payload: ConversationRuntimeTask.Payload.LlmCall,
        messages: List<Conversation.Message>,
    ): Boolean {
        val actor = task.actorUserId ?: return false
        val rootIndex = messages.indexOfFirst { it.id == payload.rootUserMessageId }
        if (rootIndex == -1 || messages[rootIndex].author !is Conversation.Message.Author.Agent) return false
        // New input can require a reply even when the root activation did not.
        val followingMessages = messages.drop(rootIndex + 1)
        if (followingMessages.any { message ->
                message.author is Conversation.Message.Author.User || message.error != null ||
                    message.commandCompletionRequiresReply() || message.content.any {
                        it is ContentItem.VisualInteraction || it is ContentItem.ToolResult && it.isError ||
                            it is ContentItem.UserMessage && message.author !is Conversation.Message.Author.Agent
                    }
            }
        ) return false
        val peerResultMessageIds = followingMessages.filter {
            it.providerMetadata[COLLABORATION_MESSAGE_KIND] == JsonPrimitive(AgentDelivery.Kind.RESULT.name)
        }.map { it.id }
        return collaboration.allowsSilentCompletion(
            AgentAddress(task.conversationId, payload.agentDefinitionId), actor, payload.rootUserMessageId, peerResultMessageIds,
        )
    }

    private fun ConversationRuntimeStepContext.supportsSilentCompletion(): Boolean =
        assistantResponseFormat == AiModelConfiguration.AssistantResponseFormat.JSON_SCHEMA && when (connectionKind) {
            AiConnection.Kind.OPENAI_API, AiConnection.Kind.OPENAI_SUBSCRIPTION, AiConnection.Kind.ANTHROPIC_API -> true
            else -> false
        }

    private suspend fun failAgentTurn(
        rootMessageId: Conversation.Message.Id,
        reason: ConversationRuntimeCompletion.Reason,
        errorType: String? = null,
    ): ConversationRuntimeTaskOutcome.Failed {
        collaboration?.failRequest(rootMessageId, reason.summary)
        return ConversationRuntimeTaskOutcome.Failed(reason, errorType)
    }

    private suspend fun runResponseReviewStep(
        task: ConversationRuntimeTask, executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.ResponseReview,
        emitMessage: suspend (Conversation.Message) -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val service = requireNotNull(responseReview) { "Collaboration review is disabled; draft retained" }
        val collaboration = requireNotNull(collaboration)
        val draft = requireNotNull(collaboration.repository.findDraft(payload.draftId)) { "Missing response draft" }
        var conversation = requireNotNull(conversationService.findById(task.conversationId))
        require(draft.endpoint.threadId == conversation.currentThread && draft.actorUserId == task.actorUserId && draft.endpoint.agentId == payload.agentDefinitionId)
        requireActorConnected(task, conversation)
        val context = buildConversationRuntimeContext(payload.agentDefinitionId, conversation, executor)
        // A persisted review draft does not retain the exact request that produced it. Detached
        // compaction must wait for a canonical request boundary instead of rebuilding that prefix.
        suspend fun continueAfterNewInput(): ConversationRuntimeTaskOutcome {
            // Keep the actual provider output for replay, but do not publish this stale draft as an answer.
            service.acceptedMessages(draft, AgentResponseDecision(null, AgentResponseDecision.Next.CONTINUE, emptyList(), emptyList())).forEach {
                if (addRuntimeMessageIfMissing(conversation.id, it)) emitMessage(it)
            }
            val steering = emitQueuedRuntimeMessagesAtSafePoint(conversation.id, task.id, executor, QueuedMessagePlacement.AFTER_TOOL_RESULT,
                conversation, context.runtimeContext, context.memorySystemPrompts, context.memoryPipelineTools,
                context.automaticMemoryRememberEnabled, context.automaticMemoryRecallEnabled)
            steering.messages.forEach { emitMessage(it) }
            return ConversationRuntimeTaskOutcome.Continue(llmCallTask(task, conversation.id, draft.rootMessageId,
                payload.agentDefinitionId, draft.iteration + 1, if (steering.consumedTasks) steering.actorUserId else task.actorUserId),
                backgroundDeliveryReceipts = steering.backgroundDeliveryReceipts)
        }
        ensureRuntimeTaskOwner(conversation.id, task.id, executor)
        if (runtimeCoordinator.listPending(conversation.id).any { it.placement == QueuedMessagePlacement.AFTER_TOOL_RESULT }) return continueAfterNewInput()
        if (contextHistory.hasAtLeastResponseReviewContinuations(
                conversation.currentThread,
                draft.turnId,
                MAX_RESPONSE_REVIEW_CONTINUATIONS,
            )) {
            collaboration.repository.failDraft(draft.id, "Too many text-only continuations")
            collaboration.failRequest(draft.rootMessageId, "Recipient stopped after repeated text-only continuations")
            error("Repeated text-only continuation; draft retained, user input required")
        }
        val decision = try {
            service.review(draft, context.runtime, AiRuntimeOptions(
                reasoning = context.agent.runtimeOverrides.reasoning,
                toolContext = mapOf(AI_ADMISSION_CONVERSATION_CONTEXT_KEY to conversation.id.value,
                    AI_ADMISSION_TASK_CONTEXT_KEY to task.id.value, TOOL_CONTEXT_CONVERSATION_ID to conversation.id.value,
                    TOOL_CONTEXT_THREAD_ID to conversation.currentThread.value, TOOL_CONTEXT_PROJECT_ID to conversation.projectId.value,
                    TOOL_CONTEXT_USER_ID to draft.actorUserId.value, TOOL_CONTEXT_AGENT_DEFINITION_ID to payload.agentDefinitionId.value),
            ))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            collaboration.repository.failDraft(draft.id, error::class.simpleName ?: "Review failed")
            collaboration.failRequest(draft.rootMessageId, "Recipient response review failed; draft retained for inspection")
            throw IllegalStateException("Response review failed; unpublished draft retained for inspection", error)
        }
        ensureRuntimeTaskOwner(conversation.id, task.id, executor)
        if (!service.apply(draft, task.id.value, decision)) return continueAfterNewInput()
        service.acceptedMessages(draft, decision).forEach { message ->
            ensureRuntimeTaskOwner(conversation.id, task.id, executor)
            if (addRuntimeMessageIfMissing(conversation.id, message)) emitMessage(message)
        }
        // This receipt describes real committed routing, not a fabricated tool result.
        val receipt = Conversation.Message(
            id = Conversation.Message.Id("${draft.id}:receipt"), conversationId = conversation.id,
            role = Conversation.Message.Role.SYSTEM,
            content = listOf(ContentItem.System(ContentItem.System.SystemLevel.INFO,
                "Collaboration decision: next=${decision.next}; results queued=${decision.requests.filter { it.state == com.gromozeka.domain.model.AgentRequest.State.COMPLETED }.map { it.requestId }}; waitFor=${decision.waitFor}. This is a runtime receipt, not a new user request.")),
            providerMetadata = buildJsonObject { put("synthetic", true); put("collaborationReceipt", true) },
            createdAt = Clock.System.now(),
        )
        if (addRuntimeMessageIfMissing(conversation.id, receipt)) emitMessage(receipt)
        conversation = afterAcceptedResponseReview(task, executor, conversation, draft)
        return if (decision.next == AgentResponseDecision.Next.CONTINUE) {
            ConversationRuntimeTaskOutcome.Continue(llmCallTask(task, conversation.id, draft.rootMessageId,
                payload.agentDefinitionId, draft.iteration + 1, task.actorUserId))
        } else if (decision.userText == null) ConversationRuntimeTaskOutcome.CompleteWithoutNotification
        else {
            ConversationRuntimeTaskOutcome.CompleteTurn
        }
    }

    private suspend fun publishActiveGeneration(snapshot: ActiveGenerationSnapshot) {
        try {
            activeGenerationPublisher.publish(snapshot)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.warn(error) {
                "Active generation publication failed: conversation=${snapshot.conversationId.value} " +
                    "generation=${snapshot.generationId}"
            }
        }
    }

    private suspend fun clearActiveGeneration(snapshot: ActiveGenerationSnapshot) {
        withContext(NonCancellable) {
            try {
                activeGenerationPublisher.clear(snapshot.conversationId, snapshot.generationId)
            } catch (error: Throwable) {
                log.warn(error) {
                    "Active generation cleanup failed: conversation=${snapshot.conversationId.value} " +
                        "generation=${snapshot.generationId}"
                }
            }
        }
    }

    private suspend fun runToolResultProcessingStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.ToolResultProcessing,
        emitMessage: suspend (Conversation.Message) -> Unit,
        completeResponse: suspend () -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val conversationId = task.conversationId
        val conversation = conversationService.findById(conversationId)
            ?: throw IllegalStateException("Conversation not found: $conversationId")
        val context = buildConversationRuntimeContext(payload.agentDefinitionId, conversation, executor)
        val toolResultMessage = conversationHistory.findMessage(conversationId, payload.toolResultMessageId)
            ?: throw IllegalStateException(
                "Tool result message not found: conversation=${conversationId.value} " +
                    "message=${payload.toolResultMessageId.value}"
            )

        ensureRuntimeTaskOwner(conversationId, task.id, executor)
        if (context.automaticMemoryRememberEnabled) {
            routeMessageThroughMemoryRouter(
                conversationId,
                conversation.currentThread,
                toolResultMessage,
                context.agent,
                context.runtimeContext,
                context.memorySystemPrompts,
                context.memoryPipelineTools,
            )
        }
        val queuedMessageEmission = emitQueuedRuntimeMessagesAtSafePoint(
            conversationId = conversationId,
            runtimeTaskId = task.id,
            executor = executor,
            placement = QueuedMessagePlacement.AFTER_TOOL_RESULT,
            conversation = conversation,
            runtimeContext = context.runtimeContext,
            memorySystemPrompts = context.memorySystemPrompts,
            memoryPipelineTools = context.memoryPipelineTools,
            automaticMemoryRememberEnabled = context.automaticMemoryRememberEnabled,
            automaticMemoryRecallEnabled = context.automaticMemoryRecallEnabled,
        )
        if (payload.returnDirect && queuedMessageEmission.requiresModelResponse) completeResponse()
        queuedMessageEmission.messages.forEach { queuedMessage ->
            emitMessage(queuedMessage)
        }
        if (payload.returnDirect && !queuedMessageEmission.requiresModelResponse) return ConversationRuntimeTaskOutcome.CompleteTurn

        return ConversationRuntimeTaskOutcome.Continue(
            llmCallTask(
                parentTask = task,
                conversationId = conversationId,
                rootUserMessageId = payload.rootUserMessageId,
                agentDefinitionId = payload.agentDefinitionId,
                iteration = payload.iteration + 1,
                actorUserId = if (queuedMessageEmission.consumedTasks) {
                    queuedMessageEmission.actorUserId
                } else {
                    task.actorUserId
                },
            ),
            backgroundDeliveryReceipts = queuedMessageEmission.backgroundDeliveryReceipts,
        )
    }

    private suspend fun runMemoryRecallStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.MemoryRecall,
        emitMessage: suspend (Conversation.Message) -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val conversationId = task.conversationId
        ensureRuntimeTaskOwner(conversationId, task.id, executor)
        val conversation = conversationService.findById(conversationId)
            ?: throw IllegalStateException("Conversation not found: $conversationId")
        val context = buildConversationRuntimeContext(payload.agentDefinitionId, conversation, executor)
        val currentMessages = loadRuntimeMessages(conversation, context.connectionKind).messages
        if (!currentMessages.hasPendingMemoryRecall(payload.targetMessageId)) {
            log.info {
                "Skipping memory recall without pending marker: conversation=${conversationId.value} target=${payload.targetMessageId.value}"
            }
            return ConversationRuntimeTaskOutcome.CompleteTurn
        }
        if (currentMessages.hasCompletedMemoryRecall(payload.targetMessageId)) {
            log.info {
                "Skipping already completed memory recall: conversation=${conversationId.value} target=${payload.targetMessageId.value}"
            }
            return ConversationRuntimeTaskOutcome.CompleteTurn
        }
        val targetMessage = currentMessages.firstOrNull { it.id == payload.targetMessageId }
            ?: throw IllegalStateException("Memory recall target message not found: ${payload.targetMessageId.value}")

        val runtimeMemoryResult = runCatching {
            memoryApplicationService.buildRuntimeMemoryReadResult(
                conversationId = conversationId,
                threadId = conversation.currentThread,
                targetMessage = targetMessage,
                threadMessages = currentMessages,
                runtimeContext = context.runtimeContext,
                namespace = MemoryNamespace.forProject(conversation.projectId),
            )
        }.onFailure { error ->
            if (error is CancellationException) {
                throw error
            }
            log.warn(error) {
                "Async memory recall failed: conversation=${conversationId.value} target=${targetMessage.id.value} error=${error.message}"
            }
            if (java.lang.Boolean.getBoolean("gromozeka.memory.routing.failFast")) {
                throw error
            }
        }.getOrNull()

        buildSyntheticMemoryToolPair(
            conversationId = conversationId,
            targetMessage = targetMessage,
            toolName = MEMORY_ENRICH_CONTEXT_TOOL_NAME,
            arguments = buildJsonObject {
                put("target", "previous_user_message")
                put("target_message_id", targetMessage.id.value)
                put("mode", "automatic_runtime_context_enrichment_async_completed")
            },
            resultText = MemoryToolResultRenderer.enrichContextResultJsonString(runtimeMemoryResult),
            syntheticPhase = SYNTHETIC_MEMORY_PHASE_COMPLETED_ASYNC,
        ).forEach { syntheticMessage ->
            ensureRuntimeTaskOwner(conversationId, task.id, executor)
            if (addRuntimeMessageIfMissing(conversationId, syntheticMessage)) {
                emitMessage(syntheticMessage)
            }
        }

        log.info {
            "Async memory recall completed: conversation=${conversationId.value} target=${targetMessage.id.value} " +
                "memoryPromptPresent=${!runtimeMemoryResult?.runtimePrompt.isNullOrBlank()} " +
                "memoryPromptChars=${runtimeMemoryResult?.runtimePrompt?.length ?: 0}"
        }

        return ConversationRuntimeTaskOutcome.Continue(
            llmCallTask(
                parentTask = task,
                conversationId = conversationId,
                rootUserMessageId = payload.rootUserMessageId,
                agentDefinitionId = payload.agentDefinitionId,
                iteration = payload.followUpIteration,
                actorUserId = task.actorUserId,
            ),
        )
    }

    private suspend fun runExecutionIncidentStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.ExecutionIncident,
        emitMessage: suspend (Conversation.Message) -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val conversationId = task.conversationId
        ensureRuntimeTaskOwner(conversationId, task.id, executor)
        val incident = runtimeCoordinator.findTaskIncident(conversationId, payload.sourceTaskId)
            ?: throw IllegalStateException(
                "Runtime execution incident not found: " +
                    "conversation=${conversationId.value} task=${payload.sourceTaskId.value}"
            )

        return when (val sourcePayload = incident.task.payload) {
            is ConversationRuntimeTask.Payload.ToolExecution -> {
                val toolResultMessageId = runtimeMessageId(incident.task.id, "result")
                if (!conversationHistory.containsMessage(conversationId, toolResultMessageId)) {
                    val resultText = executionIncidentResult(incident)
                    val sourceThread = requireNotNull(conversationService.findById(conversationId)).currentThread
                    val toolResultMessage = Conversation.Message(
                        id = toolResultMessageId,
                        conversationId = conversationId,
                        role = Conversation.Message.Role.USER,
                        content = sourcePayload.toolCalls.map { toolCall ->
                            val recovered = if (toolCall.requestsAsync()) checkNotNull(asyncAdmission) { "Async recovery is not configured" }
                                .recoverReceipt(incident.task, sourcePayload.agentDefinitionId, toolCall, sourceThread) else null
                            recovered ?: ContentItem.ToolResult(
                                toolUseId = toolCall.id,
                                toolName = toolCall.call.name,
                                result = listOf(ContentItem.ToolResult.Data.Text(resultText)),
                                isError = true,
                            )
                        },
                        providerMetadata = buildJsonObject {
                            putSyntheticMessageMetadata(SyntheticMessageKind.RUNTIME_EXECUTION_INCIDENT)
                            put("sourceRuntimeTaskId", incident.task.id.value)
                            put("incidentKind", incident.kind.name)
                        },
                        createdAt = incident.occurredAt,
                    )
                    ensureRuntimeTaskOwner(conversationId, task.id, executor)
                    if (addRuntimeMessageIfMissing(conversationId, toolResultMessage)) {
                        emitMessage(toolResultMessage)
                    }
                }

                if (task.externalChannel != null) return ConversationRuntimeTaskOutcome.CompleteTurn
                ConversationRuntimeTaskOutcome.Continue(
                    toolResultProcessingTask(
                        parentTask = task,
                        conversationId = conversationId,
                        rootUserMessageId = sourcePayload.rootUserMessageId,
                        toolResultMessageId = toolResultMessageId,
                        agentDefinitionId = sourcePayload.agentDefinitionId,
                        iteration = sourcePayload.iteration,
                        returnDirect = false,
                        actorUserId = task.actorUserId,
                    ),
                )
            }
            is ConversationRuntimeTask.Payload.ExecutionIncident -> ConversationRuntimeTaskOutcome.CompleteTurn
            else -> {
                incident.task.userMessageOrNull()?.let { userMessage ->
                    ensureRuntimeTaskOwner(conversationId, task.id, executor)
                    if (addRuntimeMessageIfMissing(conversationId, userMessage)) {
                        emitMessage(userMessage)
                    }
                }
                val notification = Conversation.Message(
                    id = runtimeMessageId(task.id, "notification"),
                    conversationId = conversationId,
                    role = Conversation.Message.Role.SYSTEM,
                    content = listOf(
                        ContentItem.UserMessage(executionIncidentSystemNotification(incident))
                    ),
                    providerMetadata = buildJsonObject {
                        putSyntheticMessageMetadata(SyntheticMessageKind.RUNTIME_EXECUTION_INCIDENT)
                        put("sourceRuntimeTaskId", incident.task.id.value)
                        put("incidentKind", incident.kind.name)
                    },
                    createdAt = incident.occurredAt,
                )
                ensureRuntimeTaskOwner(conversationId, task.id, executor)
                if (addRuntimeMessageIfMissing(conversationId, notification)) {
                    emitMessage(notification)
                }
                ConversationRuntimeTaskOutcome.CompleteTurn
            }
        }
    }

    private suspend fun runMemoryRunCompletionStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.MemoryRunCompletion,
        emitMessage: suspend (Conversation.Message) -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val conversationId = task.conversationId
        ensureRuntimeTaskOwner(conversationId, task.id, executor)

        val conversation = conversationService.findById(conversationId)
            ?: error("Conversation not found: ${conversationId.value}")
        val statusResult = memoryToolApplicationService.memoryRunStatus(
            namespace = MemoryNamespace.forProject(conversation.projectId),
            runIdValue = payload.runId.value,
        )
        val syntheticMessages = buildSyntheticMemoryToolPair(
            conversationId = conversationId,
            syntheticTargetId = payload.runId.value,
            targetMetadataName = "runId",
            toolName = payload.statusToolName,
            arguments = buildJsonObject {
                put("run_id", payload.runId.value)
                put("include_children", true)
            },
            resultText = statusResult,
            syntheticPhase = SYNTHETIC_MEMORY_PHASE_COMPLETED_ASYNC,
        )
        syntheticMessages.forEach { syntheticMessage ->
            ensureRuntimeTaskOwner(conversationId, task.id, executor)
            if (addRuntimeMessageIfMissing(conversationId, syntheticMessage)) {
                emitMessage(syntheticMessage)
            }
        }

        val resultMessage = syntheticMessages.last()
        return ConversationRuntimeTaskOutcome.Continue(
            llmCallTask(
                parentTask = task,
                conversationId = conversationId,
                rootUserMessageId = resultMessage.id,
                agentDefinitionId = payload.agentDefinitionId,
                iteration = 1,
                actorUserId = task.actorUserId,
            ),
        )
    }

    private suspend fun runBackgroundActivityCompletionStep(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        payload: ConversationRuntimeTask.Payload.BackgroundActivityCompletion,
        emitMessage: suspend (Conversation.Message) -> Unit,
    ): ConversationRuntimeTaskOutcome {
        val conversationId = task.conversationId
        ensureRuntimeTaskOwner(conversationId, task.id, executor)
        val conversation = conversationService.findById(conversationId)
            ?: throw IllegalStateException("Conversation not found: $conversationId")

        val batch = backgroundActivityCompletionApplicationService.prepareBatch(
            conversationId = conversationId,
            sourceKey = payload.sourceKey,
        )
        if (batch.isEmpty) return ConversationRuntimeTaskOutcome.CompleteTurn

        appendBackgroundBatch(conversation, task.id, executor, batch).forEach { emitMessage(it) }

        val outcome = if (!backgroundActivityCompletionApplicationService.canContinue(batch, conversation)) {
            ConversationRuntimeTaskOutcome.CompleteBackgroundDelivery(listOf(batch.receipt))
        } else {
            ConversationRuntimeTaskOutcome.Continue(
                llmCallTask(
                    parentTask = task,
                    conversationId = conversationId,
                    rootUserMessageId = batch.resultMessageId,
                    agentDefinitionId = batch.agentDefinitionId,
                    iteration = 1,
                    actorUserId = batch.actorUserId,
                ),
                backgroundDeliveryReceipts = listOf(batch.receipt),
            )
        }

        ensureRuntimeTaskOwner(conversationId, task.id, executor)
        publishRuntimeSnapshot(conversationId)
        return outcome
    }

    private suspend fun appendBackgroundBatch(
        conversation: Conversation,
        runtimeTaskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        batch: BackgroundActivityCompletionApplicationService.Batch,
    ): List<Conversation.Message> {
        val conversationId = conversation.id
        val prepared = mutableListOf<Conversation.Message>()
        val replayedCallIds = mutableMapOf<ContentItem.ToolCall.Id, ContentItem.ToolCall.Id>()
        batch.messages.forEach { syntheticMessage ->
            ensureRuntimeTaskOwner(conversationId, runtimeTaskId, executor)
            // Existing IDs alone cannot prove async delivery; the batch repository must validate both canonical bodies after artifact persistence.
            val exactAsyncReplay = syntheticMessage.syntheticKind == SyntheticMessageKind.ASYNC_TOOL_COMPLETION
            if (exactAsyncReplay || !conversationHistory.containsMessage(conversationId, syntheticMessage.id)) {
                val toolResults = syntheticMessage.content.filterIsInstance<ContentItem.ToolResult>().map { result ->
                    result.copy(toolUseId = replayedCallIds[result.toolUseId] ?: result.toolUseId)
                }
                val persisted = artifactService.persistAndCommitToolResults(conversation, batch.actorUserId, toolResults)
                val iterator = persisted.iterator()
                val storedMessage = syntheticMessage.copy(content = syntheticMessage.content.map {
                    if (it is ContentItem.ToolResult) iterator.next() else it
                })
                prepared += storedMessage
            } else syntheticMessage.content.filterIsInstance<ContentItem.ToolCall>().singleOrNull()?.let { generatedCall ->
                replayedCallIds[generatedCall.id] = reuseStoredSyntheticCallId(conversationId, syntheticMessage.id, generatedCall.id)
            }
        }

        ensureRuntimeTaskOwner(conversationId, runtimeTaskId, executor)
        return conversationMessageAppender.appendRuntimeMessages(conversationId, prepared).also {
            if (it.isNotEmpty()) publishRuntimeSnapshot(conversationId)
        }
    }

    private fun executionIncidentResult(incident: ConversationRuntimeTaskIncident): String =
        buildJsonObject {
            put("status", incident.kind.name.lowercase())
            put("runtime_task_id", incident.task.id.value)
            put("incident_kind", incident.kind.name)
            put(
                "execution_started",
                incident.kind == ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN,
            )
            incident.executionStartedAt?.let { put("execution_started_at", it.toString()) }
            put("occurred_at", incident.occurredAt.toString())
            put("message", incident.message)
            incident.errorType?.let { put("error_type", it) }
            incident.executor?.let { executor ->
                when (executor) {
                    is ConversationRuntimeExecutorIdentity.Server -> {
                        put("executor_kind", "server")
                        put("server_session_id", executor.sessionId.value)
                    }
                    is ConversationRuntimeExecutorIdentity.Worker -> {
                        put("executor_kind", "worker")
                        put("worker_id", executor.identity.workerId.value)
                        put("worker_session_id", executor.identity.sessionId.value)
                    }
                }
            }
            put("automatic_retry_performed", false)
        }.toString()

    private fun executionIncidentSystemNotification(incident: ConversationRuntimeTaskIncident): String =
        buildString {
            append("<system-reminder>\n")
            append("A runtime execution incident occurred. ")
            append("Task ")
            append(incident.task.id.value)
            append(" ended with ")
            append(incident.kind.name)
            append(". ")
            append(incident.message)
            when (incident.kind) {
                ConversationRuntimeTaskIncident.Kind.DELIVERY_FAILED ->
                    append("\nExecution did not start and no automatic retry was performed.\n")
                ConversationRuntimeTaskIncident.Kind.OUTCOME_UNKNOWN -> {
                    append("\nExecution may have produced partial or complete side effects. ")
                    append("No automatic retry was performed. Do not assume success or failure ")
                    append("without an explicit result.\n")
                }
            }
            append("</system-reminder>")
        }

    private data class RuntimeRequestAssembly(
        val request: AiRuntimeRequest,
        val unpinnedPrompts: List<String>,
        val runtimeMessageCount: Int,
        val rawMessages: List<Conversation.Message>,
    )

    private suspend fun assembleRuntimeRequest(
        task: ConversationRuntimeTask,
        conversation: Conversation,
        context: ConversationRuntimeStepContext,
        rootUserMessageId: Conversation.Message.Id?,
        diagnosticId: String,
        readOnlySnapshot: Boolean,
    ): RuntimeRequestAssembly {
        val historyWindow = loadRuntimeMessages(conversation, context.connectionKind)
        val currentMessages = historyWindow.messages
        val runtimeMessages = stickyMessageInstructionService.materialize(
            messages = messageTemporalContextService.enrich(
                messages = currentMessages,
                enabled = context.includeMessageTemporalContext,
                previousHumanMessageAt = historyWindow.continuationState.previousHumanMessageAt,
            ),
            groups = settingsProvider.userProfile.messageInstructionGroups,
        )
        val targetMessageId = rootUserMessageId
            ?: currentMessages.lastOrNull { it.role == Conversation.Message.Role.USER }?.id
            ?: Conversation.Message.Id("history-mutation-reprepare:${task.id.value}")
        // External channels keep their existing turn lifecycle; collaboration is opt-out for the whole turn.
        val activeCollaboration = collaboration.takeIf { conversation.externalChannel == null }
        val address = AgentAddress(conversation.id, context.agent.id)
        val collaborationRequests = if (activeCollaboration != null && task.actorUserId != null) {
            activeCollaboration.context(address, requireNotNull(task.actorUserId))
        } else emptyList()
        val toolSelection = aiToolRuntimeCatalogService.selectTools(
            agent = context.agent,
            catalog = context.toolCatalog,
            messages = currentMessages,
            memoryEnabled = context.automaticMemoryRememberEnabled || context.automaticMemoryRecallEnabled,
        )
        var request = AiRuntimeRequest(
            systemPrompts = buildList {
                addAll(context.runtimeSystemPrompts)
                if (activeCollaboration != null) add(activeCollaboration.prompt(address, collaborationRequests))
                toolSelection.unavailableToolsSystemPrompt()?.let(::add)
            },
            messages = runtimeMessages,
            tools = toolSelection.tools,
            options = AiRuntimeOptions(
                maxOutputTokens = context.agent.runtimeOverrides.maxOutputTokens,
                toolAccess = context.agent.toolAccess,
                reasoning = context.agent.runtimeOverrides.reasoning,
                toolChoice = AiToolChoice.Auto,
                responseFormat = AssistantResponseFormatContract.runtimeResponseFormat(
                    context.assistantResponseFormat,
                    includeSuggestedReplies = context.suggestedRepliesSettings.mode ==
                        UserProfile.SuggestedRepliesSettings.Mode.INLINE,
                ),
                assistantResponseFormat = context.assistantResponseFormat,
                toolContext = buildMap {
                    put("aiCallDiagnosticId", diagnosticId)
                    put(AI_ADMISSION_CONVERSATION_CONTEXT_KEY, conversation.id.value)
                    put(AI_ADMISSION_TASK_CONTEXT_KEY, task.id.value)
                    put(TOOL_CONTEXT_CONVERSATION_ID, conversation.id.value)
                    put(TOOL_CONTEXT_THREAD_ID, conversation.currentThread.value)
                    put(TOOL_CONTEXT_TARGET_MESSAGE_ID, targetMessageId.value)
                    put(TOOL_CONTEXT_PROJECT_ID, context.project.id.value)
                    put(TOOL_CONTEXT_AGENT_DEFINITION_ID, context.agent.id.value)
                    task.actorUserId?.let { put(TOOL_CONTEXT_USER_ID, it.value) }
                    put("aiProvider", context.provider.name)
                    put("aiConnectionId", context.connectionId)
                    put("aiModelConfigurationId", context.modelConfigurationId)
                    put("modelName", context.modelName)
                },
                usagePurpose = "CONVERSATION",
            ),
        )
        for (enricher in requestEnrichers) {
            request = if (readOnlySnapshot) {
                enricher.enrichCompactionSnapshot(
                    conversation.id, targetMessageId, task.turnId, context.modelSpec, request)
            } else {
                enricher.enrich(conversation.id, targetMessageId, task.turnId, context.modelSpec, request)
            }
        }
        request = request.copy(messages = if (readOnlySnapshot) {
            artifactService.materializeSnapshot(conversation.id, request.messages)
        } else {
            artifactService.materialize(conversation.id, request.messages)
        })
        val unpinnedPrompts = request.withFinalRuntimeTranslationControl().systemPrompts
        request = conversationPins.append(conversation.id, request)
            .withFinalRuntimeTranslationControl()
        context.modelSpec.requireSupportsInputs(request.messages)
        return RuntimeRequestAssembly(request, unpinnedPrompts, runtimeMessages.size, currentMessages)
    }

    private data class ConversationRuntimeStepContext(
        val runtimeContext: RuntimeEnvironmentContext.ProjectBound,
        val agent: AgentDefinition,
        val runtime: AiRuntime,
        val modelSpec: AiModelSpec,
        val provider: AiProvider,
        val connectionKind: AiConnection.Kind,
        val connectionId: String,
        val modelConfigurationId: String,
        val modelName: String,
        val toolCatalog: DistributedAiToolCatalogSnapshot,
        val memoryPipelineTools: List<AiToolCallback>,
        val memorySystemPrompts: List<String>,
        val runtimeSystemPrompts: List<String>,
        val assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
        val automaticMemoryRememberEnabled: Boolean,
        val automaticMemoryRecallEnabled: Boolean,
        val includeMessageTemporalContext: Boolean,
        val suggestedRepliesSettings: UserProfile.SuggestedRepliesSettings,
    ) {
        val project get() = runtimeContext.project
    }

    private suspend fun loadRuntimeMessages(
        conversation: Conversation,
        kind: AiConnection.Kind,
    ): ThreadContextMessages = contextHistory.getContextMessagesByThread(
        conversation.currentThread,
        kind.nativeCompactionProvider(),
    )

    private suspend fun buildConversationRuntimeContext(
        agentDefinitionId: AgentDefinition.Id,
        conversation: Conversation,
        executor: ConversationRuntimeExecutorIdentity,
        readOnlySnapshot: Boolean = false,
    ): ConversationRuntimeStepContext {
        val agent = agentDomainService.findById(agentDefinitionId)
            ?: throw IllegalStateException(
                "Agent not found for conversation ${conversation.id.value}: ${agentDefinitionId.value}"
            )
        require(agent.type is AgentDefinition.Type.Global || agent.projectId == conversation.projectId) {
            "Agent ${agentDefinitionId.value} does not belong to conversation project ${conversation.projectId.value}"
        }
        require(Conversation.Participant.Agent(agentDefinitionId) in conversation.participants) {
            "Agent ${agentDefinitionId.value} is not connected to conversation ${conversation.id.value}"
        }
        val project = conversationService.getProject(conversation.id)
        val runtimeContext = RuntimeEnvironmentContext.ProjectBound(
            project = project,
            executor = executor.toRuntimeEnvironmentExecutor(),
            conversation = RuntimeEnvironmentContext.ConversationInfo(
                id = conversation.id,
                displayName = conversation.displayName,
            ),
        )
        val resolvedRuntime = aiConfigurationProvider.resolveAiRuntime(agent.runtimeSelection)
        val provider = resolvedRuntime.connection.kind.provider
        val modelName = resolvedRuntime.modelConfiguration.providerModelId
        log.info {
            "Agent config: name=${agent.name}, modelName=$modelName, provider=$provider, " +
                "runtimeOverrides=${agent.runtimeOverrides}"
        }

        val runtime = aiRuntimeProvider.getRuntime(
            agent.runtimeSelection,
            null,
        )
        val baseToolCatalog = if (readOnlySnapshot) {
            distributedToolCatalog.readSnapshot(project, agent.toolAccess, conversation)
        } else {
            distributedToolCatalog.snapshot(project, agent.toolAccess, conversation)
        }
        val agentSkillRuntime = agentSkillRuntimeCatalogService.prepare(
            agent = agent,
            projectId = project.id,
            toolCatalog = baseToolCatalog,
        )
        val toolCatalog = agentSkillRuntime.toolCatalog
        val memoryAvailability = conversationMemoryAvailability(
            conversation,
            settingsProvider.userProfile.memorySettings,
            aiConfigurationProvider,
        )
        val capabilityCatalogDefinitions = toolCatalog.tools
            .filter { it.isAvailableForConversation(memoryAvailability.enabled) }
            .map(AiToolCallback::definition)
        val toolCapabilityCatalogPrompt = if (readOnlySnapshot) {
            aiToolCapabilityCatalogService.readOnlyPromptFor(capabilityCatalogDefinitions)
        } else {
            aiToolCapabilityCatalogService.promptFor(capabilityCatalogDefinitions)
        }
        val memoryPipelineTools = aiToolProvider.getTools()
            .forMemoryPipeline(agent.toolAccess)
        val baseSystemPrompts = agentPromptAssemblyService.assembleSystemPrompt(agent, runtimeContext)
        val assistantResponseFormat = resolvedRuntime.modelConfiguration.assistantResponseFormat
        val suggestedRepliesSettings = settingsProvider.userProfile.suggestedRepliesSettings.let {
            if (conversation.externalChannel != null) it.copy(mode = UserProfile.SuggestedRepliesSettings.Mode.DISABLED) else it
        }
        val runtimeSystemPrompts = assembleConversationSystemPrompts(
            base = baseSystemPrompts,
            agent = agent,
            capabilityCatalog = toolCapabilityCatalogPrompt,
            environment = toolCatalog.environmentPrompt,
            skills = agentSkillRuntime.systemPrompt,
            responseFormat = assistantResponseFormat,
            includeSuggestedReplies = suggestedRepliesSettings.mode == UserProfile.SuggestedRepliesSettings.Mode.INLINE,
            inlineSuggestedRepliesPrompt = suggestedRepliesSettings.inlinePrompt,
        )

        return ConversationRuntimeStepContext(
            runtimeContext = runtimeContext,
            agent = agent,
            runtime = runtime,
            modelSpec = resolvedRuntime.modelSpec,
            provider = provider,
            connectionKind = resolvedRuntime.connection.kind,
            connectionId = resolvedRuntime.connection.id.value,
            modelConfigurationId = resolvedRuntime.modelConfiguration.id.value,
            modelName = modelName,
            toolCatalog = toolCatalog,
            memoryPipelineTools = memoryPipelineTools,
            memorySystemPrompts = baseSystemPrompts,
            runtimeSystemPrompts = runtimeSystemPrompts,
            assistantResponseFormat = assistantResponseFormat,
            automaticMemoryRememberEnabled = memoryAvailability.remember,
            automaticMemoryRecallEnabled = memoryAvailability.recall,
            includeMessageTemporalContext =
                settingsProvider.userProfile.agentSettings.includeMessageTemporalContext,
            suggestedRepliesSettings = suggestedRepliesSettings,
        )
    }

    private suspend fun requireActorConnected(
        task: ConversationRuntimeTask,
        conversation: Conversation? = null,
    ) {
        val resolvedConversation = conversation ?: conversationService.findById(task.conversationId)
            ?: throw IllegalStateException("Conversation not found: ${task.conversationId.value}")
        require(task.externalChannel == resolvedConversation.externalChannel) { "Conversation input source does not match its channel binding" }
        val actorUserId = task.actorUserId ?: return
        require(Conversation.Participant.User(actorUserId) in resolvedConversation.participants) {
            "User ${actorUserId.value} is not connected to conversation ${resolvedConversation.id.value}"
        }
    }

    private suspend fun generateSeparateSuggestedReplies(
        task: ConversationRuntimeTask,
        conversation: Conversation,
        currentMessages: List<Conversation.Message>,
        assistantMessages: List<Conversation.Message>,
        settings: UserProfile.SuggestedRepliesSettings,
        agentDefinitionId: AgentDefinition.Id,
        actorUserId: User.Id?,
    ): List<Conversation.Message> {
        val sourceMessage = assistantMessages.lastOrNull { message ->
            message.content.any { content ->
                content is ContentItem.AssistantMessage && content.structured.fullText.isNotBlank()
            }
        } ?: return assistantMessages.withSuggestedReplies(emptyList())
        return try {
            val runtimeSelection = suggestedRepliesGenerationService.requireConfiguredRuntimeSelection()
            val suggestionContext = when (settings.contextMode) {
                UserProfile.SuggestedRepliesSettings.ContextMode.RECENT_MESSAGES ->
                    suggestedRepliesGenerationService.recentContext(currentMessages + assistantMessages)
                UserProfile.SuggestedRepliesSettings.ContextMode.FULL_THREAD ->
                    SuggestedRepliesGenerationService.Context.Full(
                        contextHistory.getContextMessagesByThread(
                            conversation.currentThread,
                            suggestedRepliesGenerationService.nativeContextProvider(runtimeSelection),
                        ).messages + assistantMessages
                    )
            }
            val suggestions = suggestedRepliesGenerationService.generate(
                conversation = conversation,
                context = suggestionContext,
                sourceMessage = sourceMessage,
                agentDefinitionId = agentDefinitionId,
                runtimeSelection = runtimeSelection,
                actorUserId = actorUserId,
                usageId = "suggested-replies:${sourceMessage.id.value}:initial",
                settings = settings,
            )
            assistantMessages.withSuggestedReplies(suggestions)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.warn(error) {
                "Separate suggested replies generation failed: conversation=${conversation.id.value} task=${task.id.value}"
            }
            assistantMessages.withSuggestedReplies(emptyList())
        }
    }

    private suspend fun appendUserMessageWithAutomaticMemory(
        conversationId: Conversation.Id,
        conversation: Conversation,
        runtimeContext: RuntimeEnvironmentContext,
        userMessage: Conversation.Message,
        agent: AgentDefinition,
        memorySystemPrompts: List<String>,
        memoryPipelineTools: List<AiToolCallback>,
        automaticMemoryRememberEnabled: Boolean,
        automaticMemoryRecallEnabled: Boolean,
    ): List<Conversation.Message> {
        val emittedMessages = mutableListOf<Conversation.Message>()
        val userMessageAdded = addRuntimeMessageIfMissing(conversationId, userMessage)
        if (!userMessageAdded) {
            log.info {
                "Runtime user message already exists, skipping duplicate side effects: " +
                    "conversation=${conversationId.value} message=${userMessage.id.value}"
            }
            return emptyList()
        }
        emittedMessages.add(userMessage)
        if (userMessage.syntheticKind == SyntheticMessageKind.SLOT_EVENT) {
            return emittedMessages
        }

        val writeResult = if (automaticMemoryRememberEnabled) {
            routeMessageThroughMemoryRouter(
                conversationId,
                conversation.currentThread,
                userMessage,
                agent,
                runtimeContext,
                memorySystemPrompts,
                memoryPipelineTools,
            )
        } else {
            null
        }

        if (automaticMemoryRememberEnabled) {
            buildSyntheticMemoryToolPair(
                conversationId = conversationId,
                targetMessage = userMessage,
                toolName = MEMORY_REMEMBER_TOOL_NAME,
                arguments = buildJsonObject {
                    put("target", "previous_user_message")
                    put("target_message_id", userMessage.id.value)
                    put("mode", "automatic_hot_path")
                },
                resultText = MemoryToolResultRenderer.rememberResultJsonString(writeResult)
            ).forEach { syntheticMessage ->
                if (addRuntimeMessageIfMissing(conversationId, syntheticMessage)) {
                    emittedMessages.add(syntheticMessage)
                }
            }
        }

        if (automaticMemoryRecallEnabled) {
            buildSyntheticMemoryToolPair(
                conversationId = conversationId,
                targetMessage = userMessage,
                toolName = MEMORY_ENRICH_CONTEXT_TOOL_NAME,
                arguments = buildJsonObject {
                    put("target", "previous_user_message")
                    put("target_message_id", userMessage.id.value)
                    put("mode", "automatic_runtime_context_enrichment_async_pending")
                },
                resultText = MemoryToolResultRenderer.pendingEnrichContextResultJsonString(),
                syntheticPhase = SYNTHETIC_MEMORY_PHASE_PENDING,
            ).forEach { syntheticMessage ->
                if (addRuntimeMessageIfMissing(conversationId, syntheticMessage)) {
                    emittedMessages.add(syntheticMessage)
                }
            }
        }

        log.info {
            "Memory auto wiring: conversation=${conversationId.value} autoRemember=$automaticMemoryRememberEnabled autoRecall=$automaticMemoryRecallEnabled " +
                "systemPrompts=${memorySystemPrompts.size} rememberTriggered=$automaticMemoryRememberEnabled recallQueued=$automaticMemoryRecallEnabled"
        }
        return emittedMessages
    }

    private suspend fun pendingMemoryRecallTaskIfNeeded(
        parentTask: ConversationRuntimeTask,
        conversationId: Conversation.Id,
        threadId: Conversation.Thread.Id,
        rootUserMessageId: Conversation.Message.Id,
        agentDefinitionId: AgentDefinition.Id,
        nextLlmIteration: Int,
        automaticMemoryRecallEnabled: Boolean,
        actorUserId: User.Id?,
    ): ConversationRuntimeTask? {
        if (!automaticMemoryRecallEnabled) {
            return null
        }
        val targetMessageId = contextHistory.getContextMessagesByThread(threadId, nativeProvider = null).messages
            .nextPendingMemoryRecallTarget()
            ?: return null
        return memoryRecallTask(
            parentTask = parentTask,
            conversationId = conversationId,
            rootUserMessageId = rootUserMessageId,
            targetMessageId = targetMessageId,
            agentDefinitionId = agentDefinitionId,
            followUpIteration = nextLlmIteration,
            actorUserId = actorUserId,
        )
    }

    private fun llmCallTask(
        parentTask: ConversationRuntimeTask,
        conversationId: Conversation.Id,
        rootUserMessageId: Conversation.Message.Id,
        agentDefinitionId: AgentDefinition.Id,
        iteration: Int,
        actorUserId: User.Id?,
        afterCompaction: Boolean = false,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("${parentTask.turnId.value}:llm:$iteration"),
            conversationId = conversationId,
            turnId = parentTask.turnId,
            parentTaskId = parentTask.id,
            externalChannel = parentTask.externalChannel,
            actorUserId = actorUserId,
            payload = ConversationRuntimeTask.Payload.LlmCall(
                rootUserMessageId = rootUserMessageId,
                agentDefinitionId = agentDefinitionId,
                iteration = iteration,
                afterCompaction = afterCompaction,
            ),
            placement = QueuedMessagePlacement.END_OF_TURN,
            idempotencyKey = "conversation:${conversationId.value}:runtime:${parentTask.turnId.value}:llm:$iteration",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(
                    ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private fun memoryRecallTask(
        parentTask: ConversationRuntimeTask,
        conversationId: Conversation.Id,
        rootUserMessageId: Conversation.Message.Id,
        targetMessageId: Conversation.Message.Id,
        agentDefinitionId: AgentDefinition.Id,
        followUpIteration: Int,
        actorUserId: User.Id?,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("${targetMessageId.value}:memory-recall"),
            conversationId = conversationId,
            turnId = parentTask.turnId,
            parentTaskId = parentTask.id,
            externalChannel = parentTask.externalChannel,
            actorUserId = actorUserId,
            payload = ConversationRuntimeTask.Payload.MemoryRecall(
                rootUserMessageId = rootUserMessageId,
                targetMessageId = targetMessageId,
                agentDefinitionId = agentDefinitionId,
                followUpIteration = followUpIteration,
            ),
            placement = QueuedMessagePlacement.END_OF_TURN,
            idempotencyKey = "conversation:${conversationId.value}:runtime:${targetMessageId.value}:memory-recall",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(ConversationRuntimeCapability.MEMORY_PIPELINE),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private suspend fun toolExecutionTask(
        parentTask: ConversationRuntimeTask,
        conversationId: Conversation.Id,
        rootUserMessageId: Conversation.Message.Id,
        agentDefinitionId: AgentDefinition.Id,
        iteration: Int,
        toolCalls: List<ContentItem.ToolCall>,
        routing: ConversationRuntimeToolRoutingResult.Accepted,
        modelVisibleToolNames: List<String>,
        actorUserId: User.Id?,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("${parentTask.turnId.value}:tools:$iteration"),
            conversationId = conversationId,
            turnId = parentTask.turnId,
            parentTaskId = parentTask.id,
            externalChannel = parentTask.externalChannel,
            actorUserId = actorUserId,
            payload = ConversationRuntimeTask.Payload.ToolExecution(
                rootUserMessageId = rootUserMessageId,
                agentDefinitionId = agentDefinitionId,
                iteration = iteration,
                toolCalls = toolCalls,
                returnDirect = routing.returnDirect,
                executionTargetsByCallId = routing.executionTargetsByCallId,
                executionToolNamesByCallId = routing.executionToolNamesByCallId,
                modelVisibleToolNames = modelVisibleToolNames,
            ),
            placement = QueuedMessagePlacement.END_OF_TURN,
            idempotencyKey = "conversation:${conversationId.value}:runtime:${parentTask.turnId.value}:tools:$iteration",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(ConversationRuntimeCapability.TOOL_EXECUTION),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private fun toolResultProcessingTask(
        parentTask: ConversationRuntimeTask,
        conversationId: Conversation.Id,
        rootUserMessageId: Conversation.Message.Id,
        toolResultMessageId: Conversation.Message.Id,
        agentDefinitionId: AgentDefinition.Id,
        iteration: Int,
        returnDirect: Boolean,
        actorUserId: User.Id?,
    ): ConversationRuntimeTask =
        ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id("${parentTask.turnId.value}:tool-result-processing:$iteration"),
            conversationId = conversationId,
            turnId = parentTask.turnId,
            parentTaskId = parentTask.id,
            externalChannel = parentTask.externalChannel,
            actorUserId = actorUserId,
            payload = ConversationRuntimeTask.Payload.ToolResultProcessing(
                rootUserMessageId = rootUserMessageId,
                toolResultMessageId = toolResultMessageId,
                agentDefinitionId = agentDefinitionId,
                iteration = iteration,
                returnDirect = returnDirect,
            ),
            placement = QueuedMessagePlacement.END_OF_TURN,
            idempotencyKey =
                "conversation:${conversationId.value}:runtime:${parentTask.turnId.value}:tool-result-processing:$iteration",
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = setOf(
                    ConversationRuntimeCapability.CONVERSATION_TURN,
                    ConversationRuntimeCapability.MEMORY_PIPELINE,
                ),
                target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = Clock.System.now(),
        )

    private companion object {
        const val MAX_TOOL_LOOP_ITERATIONS = 200
        const val MAX_RESPONSE_REVIEW_CONTINUATIONS = 4
        const val SYNTHETIC_MEMORY_PHASE_COMPLETED = "completed"
        const val SYNTHETIC_MEMORY_PHASE_PENDING = "pending"
        const val SYNTHETIC_MEMORY_PHASE_COMPLETED_ASYNC = "completed_async"
    }

    private suspend fun routeMessageThroughMemoryRouter(
        conversationId: Conversation.Id,
        threadId: Conversation.Thread.Id,
        message: Conversation.Message,
        agent: AgentDefinition,
        runtimeContext: RuntimeEnvironmentContext,
        systemPrompts: List<String>,
        tools: List<AiToolCallback>,
    ): DirectStructuredMemoryWriteResult? {
        return runCatching {
            val conversation = conversationService.findById(conversationId)
                ?: error("Conversation not found: ${conversationId.value}")
            memoryMessageRoutingApplicationService.routeMessage(
                conversationId = conversationId,
                threadId = threadId,
                message = message,
                agent = agent,
                runtimeContext = runtimeContext,
                runtimeSystemPrompts = systemPrompts,
                runtimeTools = tools,
                namespace = MemoryNamespace.forProject(conversation.projectId),
            )
        }.onFailure { error ->
            if (error is CancellationException) {
                throw error
            }
            val failed = "Memory router trigger failed: conversation=${conversationId.value} message=${message.id.value} role=${message.role} error=${error.message}"
            log.warn(error) { failed }
            println(failed)
            if (java.lang.Boolean.getBoolean("gromozeka.memory.routing.failFast")) {
                throw error
            }
        }.getOrNull()
    }

    private suspend fun claimQueuedRuntimeMessages(
        conversationId: Conversation.Id,
        runtimeTaskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        placement: QueuedMessagePlacement,
    ): List<ConversationRuntimeTask> {
        val tasks = runtimeCoordinator.claimActiveInsertions(conversationId, runtimeTaskId, executor, placement)
        if (tasks.isNotEmpty()) {
            publishRuntimeSnapshot(conversationId)
        }
        return tasks
    }

    private suspend fun ensureRuntimeTaskOwner(
        conversationId: Conversation.Id,
        runtimeTaskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
    ) {
        val accepted = runtimeCoordinator.confirmActiveTaskOwner(conversationId, runtimeTaskId, executor)
        if (!accepted) {
            throw IllegalStateException(
                "Conversation runtime task ownership was lost before side effect: " +
                    "conversation=${conversationId.value} task=${runtimeTaskId.value} executor=$executor"
            )
        }
    }

    private suspend fun publishRuntimeSnapshot(conversationId: Conversation.Id) {
        try {
            runtimeStateSyncService.invalidate(conversationId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.warn(error) {
                "Failed to publish live runtime snapshot; clients can recover from snapshot reload: " +
                    "conversation=${conversationId.value} error=${error.message}"
            }
        }
    }

    private suspend fun emitQueuedRuntimeMessagesAtSafePoint(
        conversationId: Conversation.Id,
        runtimeTaskId: ConversationRuntimeTask.Id,
        executor: ConversationRuntimeExecutorIdentity,
        placement: QueuedMessagePlacement,
        conversation: Conversation,
        runtimeContext: RuntimeEnvironmentContext,
        memorySystemPrompts: List<String>,
        memoryPipelineTools: List<AiToolCallback>,
        automaticMemoryRememberEnabled: Boolean,
        automaticMemoryRecallEnabled: Boolean,
    ): QueuedRuntimeMessageEmission {
        val queuedMessages = claimQueuedRuntimeMessages(conversationId, runtimeTaskId, executor, placement)
        if (queuedMessages.isEmpty()) {
            return QueuedRuntimeMessageEmission()
        }

        var requiresModelResponse = false
        val receipts = mutableListOf<com.gromozeka.domain.service.BackgroundActivityDeliveryReceipt>()
        val sourcesInCurrentPacket = mutableSetOf<String>()
        val messages = queuedMessages.flatMap { queued ->
            val completion = queued.payload as? ConversationRuntimeTask.Payload.BackgroundActivityCompletion
            if (completion != null) {
                var deliveryStartedAt: kotlin.time.Instant? = null
                try {
                    val batch = backgroundActivityCompletionApplicationService.prepareBatch(conversationId, completion.sourceKey, sourcesInCurrentPacket)
                    if (batch.isEmpty) emptyList()
                    else {
                        check(batch.actorUserId == queued.actorUserId && batch.agentDefinitionId == completion.agentDefinitionId) {
                            "Background activity recipient changed after admission"
                        }
                        deliveryStartedAt = Clock.System.now()
                        val emitted = appendBackgroundBatch(conversation, runtimeTaskId, executor, batch)
                        receipts += batch.receipt
                        sourcesInCurrentPacket += batch.sourceKeys
                        requiresModelResponse = true
                        emitted
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    try {
                        checkNotNull(runtimeCoordinator.recordBackgroundInsertionFailure(conversationId, runtimeTaskId, queued.id,
                            executor, deliveryStartedAt, "Background delivery failed: ${completion.sourceKey}", error::class.simpleName)) {
                            "Background insertion ownership was lost"
                        }
                    } catch (recordingError: Exception) { error.addSuppressed(recordingError) }
                    throw error
                }
            } else {
                requiresModelResponse = true
                appendQueuedUserMessage(conversationId, conversation, runtimeContext, queued,
                    memorySystemPrompts, memoryPipelineTools, automaticMemoryRememberEnabled, automaticMemoryRecallEnabled)
            }
        }
        return QueuedRuntimeMessageEmission(
            messages = messages,
            actorUserId = queuedMessages.map(ConversationRuntimeTask::actorUserId).distinct().singleOrNull(),
            consumedTasks = true,
            requiresModelResponse = requiresModelResponse,
            backgroundDeliveryReceipts = receipts,
        )
    }

    private data class QueuedRuntimeMessageEmission(
        val messages: List<Conversation.Message> = emptyList(),
        val actorUserId: User.Id? = null,
        val consumedTasks: Boolean = false,
        val requiresModelResponse: Boolean = false,
        val backgroundDeliveryReceipts: List<com.gromozeka.domain.service.BackgroundActivityDeliveryReceipt> = emptyList(),
    )

    private suspend fun appendQueuedUserMessage(
        conversationId: Conversation.Id,
        conversation: Conversation,
        runtimeContext: RuntimeEnvironmentContext,
        queued: ConversationRuntimeTask,
        memorySystemPrompts: List<String>,
        memoryPipelineTools: List<AiToolCallback>,
        automaticMemoryRememberEnabled: Boolean,
        automaticMemoryRecallEnabled: Boolean,
    ): List<Conversation.Message> {
        val invocation = when (val payload = queued.payload) {
            is ConversationRuntimeTask.Payload.AgentInvocation -> payload
            is ConversationRuntimeTask.Payload.PostMessage -> ConversationRuntimeTask.Payload.AgentInvocation(
                payload.userMessage, requireNotNull(payload.autoRespondAgentIds.minByOrNull { it.value }),
            )
            else -> error("Safe-point input is not a message submission")
        }
        invocation.expectedThreadId?.let { expectedThreadId ->
            require(conversation.currentThread == expectedThreadId) {
                "Conversation thread changed before the bound message could be delivered"
            }
        }
        val originalMessage = invocation.userMessage
        val userMessage = if (queued.placement == QueuedMessagePlacement.AFTER_TOOL_RESULT &&
            originalMessage.author is Conversation.Message.Author.User &&
            originalMessage.instructions.none { it is Conversation.Message.Instruction.Source.Agent }) {
            originalMessage.copy(instructions = originalMessage.instructions.filterNot {
                it is Conversation.Message.Instruction.UserInstruction && it.id == "mid_turn_steer"
            } + com.gromozeka.domain.model.liveSteeringInstruction)
        } else originalMessage
        if (collaboration?.validateMessage(userMessage) == false) return emptyList()
        requireActorConnected(queued, conversation)
        require(Conversation.Participant.Agent(invocation.agentDefinitionId) in conversation.participants) {
            "Agent ${invocation.agentDefinitionId.value} is not connected to conversation ${conversation.id.value}"
        }
        val agent = agentDomainService.findById(invocation.agentDefinitionId)
            ?: throw IllegalStateException(
                "Agent not found for queued message ${userMessage.id.value}: ${invocation.agentDefinitionId.value}"
            )
        require(agent.type is AgentDefinition.Type.Global || agent.projectId == conversation.projectId) {
            "Agent ${agent.id.value} does not belong to conversation project ${conversation.projectId.value}"
        }

        return appendUserMessageWithAutomaticMemory(
            conversationId, conversation, runtimeContext, userMessage, agent,
            memorySystemPrompts, memoryPipelineTools,
            automaticMemoryRememberEnabled, automaticMemoryRecallEnabled,
        )
    }

    private suspend fun addRuntimeMessageIfMissing(
        conversationId: Conversation.Id,
        message: Conversation.Message,
    ): Boolean {
        val existsInCurrentThread = conversationHistory.containsMessage(conversationId, message.id)
        if (existsInCurrentThread) {
            log.info {
                "Runtime message side effect already applied: " +
                    "conversation=${conversationId.value} message=${message.id.value}"
            }
            return false
        }
        conversationMessageAppender.appendRuntimeMessage(conversationId, message)
        return true
    }

    private fun runtimeMessageId(
        taskId: ConversationRuntimeTask.Id,
        suffix: String,
    ): Conversation.Message.Id =
        Conversation.Message.Id("${taskId.value}:$suffix")

    private fun List<Conversation.Message>.withRuntimeMessageIds(
        taskId: ConversationRuntimeTask.Id,
        prefix: String,
    ): List<Conversation.Message> =
        mapIndexed { index, message ->
            message.copy(id = runtimeMessageId(taskId, "$prefix:$index"))
        }

    private fun List<Conversation.Message>.withSuggestedReplies(
        suggestions: List<String>,
    ): List<Conversation.Message> {
        val targetMessageIndex = indexOfLast { message ->
            message.content.any { it is ContentItem.AssistantMessage }
        }
        return mapIndexed { messageIndex, message ->
            val targetContentIndex = if (messageIndex == targetMessageIndex) {
                message.content.indexOfLast { it is ContentItem.AssistantMessage }
            } else {
                -1
            }
            message.copy(
                content = message.content.mapIndexed { contentIndex, content ->
                    if (content is ContentItem.AssistantMessage) {
                        content.copy(
                            structured = content.structured.copy(
                                suggestedReplies = if (contentIndex == targetContentIndex) suggestions else emptyList(),
                            )
                        )
                    } else {
                        content
                    }
                }
            )
        }
    }

    private suspend fun reuseStoredSyntheticCallId(
        conversationId: Conversation.Id,
        callMessageId: Conversation.Message.Id,
        generatedId: ContentItem.ToolCall.Id,
    ): ContentItem.ToolCall.Id {
        // A restart across the ID-format change may leave only the old call persisted.
        val existing = conversationHistory.findMessage(conversationId, callMessageId) ?: return generatedId
        val storedId = existing.content.filterIsInstance<ContentItem.ToolCall>().single().id
        check(storedId == generatedId || com.gromozeka.domain.model.syntheticToolCallId(storedId.value) == generatedId) {
            "Replayed synthetic completion has a different tool call identity"
        }
        return storedId
    }

    private suspend fun buildSyntheticMemoryToolPair(
        conversationId: Conversation.Id,
        targetMessage: Conversation.Message,
        toolName: String,
        arguments: JsonObject,
        resultText: String,
        syntheticPhase: String = SYNTHETIC_MEMORY_PHASE_COMPLETED,
    ): List<Conversation.Message> =
        buildSyntheticMemoryToolPair(
            conversationId = conversationId,
            syntheticTargetId = targetMessage.id.value,
            targetMetadataName = "targetMessageId",
            toolName = toolName,
            arguments = arguments,
            resultText = resultText,
            syntheticPhase = syntheticPhase,
        )

    private suspend fun buildSyntheticMemoryToolPair(
        conversationId: Conversation.Id,
        syntheticTargetId: String,
        targetMetadataName: String,
        toolName: String,
        arguments: JsonObject,
        resultText: String,
        syntheticPhase: String,
    ): List<Conversation.Message> {
        val phaseIdSuffix = if (syntheticPhase == SYNTHETIC_MEMORY_PHASE_COMPLETED) "" else ":$syntheticPhase"
        val phaseToolCallSuffix = if (syntheticPhase == SYNTHETIC_MEMORY_PHASE_COMPLETED) "" else "_${stableIdentifierSlug(syntheticPhase)}"
        val callMessageId = Conversation.Message.Id("$syntheticTargetId:memory:$toolName$phaseIdSuffix:call")
        val toolCallId = reuseStoredSyntheticCallId(conversationId, callMessageId, com.gromozeka.domain.model.syntheticToolCallId(
            "mem_${stableIdentifierSlug(syntheticTargetId)}_${stableIdentifierSlug(toolName)}$phaseToolCallSuffix"
        ))
        val createdAt = Clock.System.now()
        val toolCallMessage = Conversation.Message(
            id = callMessageId,
            conversationId = conversationId,
            role = Conversation.Message.Role.ASSISTANT,
            content = listOf(
                ContentItem.ToolCall(
                    id = toolCallId,
                    call = ContentItem.ToolCall.Data(
                        name = toolName,
                        input = arguments,
                    ),
                    state = BlockState.COMPLETE,
                )
            ),
            providerMetadata = buildJsonObject {
                putSyntheticMessageMetadata(SyntheticMessageKind.MEMORY)
                put("syntheticToolName", toolName)
                put("syntheticPhase", syntheticPhase)
                put(targetMetadataName, syntheticTargetId)
            },
            createdAt = createdAt,
        )

        val toolResultMessage = Conversation.Message(
            id = Conversation.Message.Id("$syntheticTargetId:memory:$toolName$phaseIdSuffix:result"),
            conversationId = conversationId,
            role = Conversation.Message.Role.USER,
            content = listOf(
                ContentItem.ToolResult(
                    toolUseId = toolCallId,
                    toolName = toolName,
                    result = listOf(ContentItem.ToolResult.Data.Text(resultText)),
                    isError = false,
                    state = BlockState.COMPLETE,
                )
            ),
            providerMetadata = buildJsonObject {
                putSyntheticMessageMetadata(SyntheticMessageKind.MEMORY)
                put("syntheticToolName", toolName)
                put("syntheticPhase", syntheticPhase)
                put(targetMetadataName, syntheticTargetId)
            },
            createdAt = createdAt,
        )

        return listOf(toolCallMessage, toolResultMessage)
    }

    private fun List<Conversation.Message>.nextPendingMemoryRecallTarget(): Conversation.Message.Id? {
        val completedTargets = mapNotNull { message ->
            message.syntheticMemoryTargetIdOrNull(
                toolName = MEMORY_ENRICH_CONTEXT_TOOL_NAME,
                phase = SYNTHETIC_MEMORY_PHASE_COMPLETED_ASYNC,
            )
        }.toSet()
        return asSequence()
            .mapNotNull { message ->
                message.syntheticMemoryTargetIdOrNull(
                    toolName = MEMORY_ENRICH_CONTEXT_TOOL_NAME,
                    phase = SYNTHETIC_MEMORY_PHASE_PENDING,
                )
            }
            .firstOrNull { targetMessageId -> targetMessageId !in completedTargets }
    }

    private fun List<Conversation.Message>.hasPendingMemoryRecall(targetMessageId: Conversation.Message.Id): Boolean =
        any { message ->
            message.syntheticMemoryTargetIdOrNull(
                toolName = MEMORY_ENRICH_CONTEXT_TOOL_NAME,
                phase = SYNTHETIC_MEMORY_PHASE_PENDING,
            ) == targetMessageId
        }

    private fun List<Conversation.Message>.hasCompletedMemoryRecall(targetMessageId: Conversation.Message.Id): Boolean =
        any { message ->
            message.syntheticMemoryTargetIdOrNull(
                toolName = MEMORY_ENRICH_CONTEXT_TOOL_NAME,
                phase = SYNTHETIC_MEMORY_PHASE_COMPLETED_ASYNC,
            ) == targetMessageId
        }

    private fun Conversation.Message.syntheticMemoryTargetIdOrNull(
        toolName: String,
        phase: String,
    ): Conversation.Message.Id? {
        if (syntheticKind != SyntheticMessageKind.MEMORY) {
            return null
        }
        if (providerMetadata.stringValue("syntheticToolName") != toolName) {
            return null
        }
        if (providerMetadata.stringValue("syntheticPhase") != phase) {
            return null
        }
        return providerMetadata.stringValue("targetMessageId")
            ?.takeIf { it.isNotBlank() }
            ?.let(Conversation.Message::Id)
    }

    private fun JsonObject.stringValue(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    private fun stableIdentifierSlug(value: String): String =
        value.filter { it.isLetterOrDigit() }.take(48).ifBlank { "x" }

    private fun ConversationRuntimeExecutorIdentity.toRuntimeEnvironmentExecutor(): RuntimeEnvironmentExecutor =
        when (this) {
            is ConversationRuntimeExecutorIdentity.Server -> RuntimeEnvironmentExecutor.Server
            is ConversationRuntimeExecutorIdentity.Worker ->
                RuntimeEnvironmentExecutor.Worker(identity.workerId.value)
        }

}

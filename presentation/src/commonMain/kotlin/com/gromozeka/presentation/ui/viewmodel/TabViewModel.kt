package com.gromozeka.presentation.ui.viewmodel

import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.asAttachmentFailure
import com.gromozeka.presentation.services.translation.LocalizedTextException
import com.gromozeka.presentation.services.translation.localizedText
import com.gromozeka.presentation.services.translation.localizedPlural
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gromozeka.client.ArtifactTransferService
import com.gromozeka.presentation.services.AttachmentAcquisitionController
import com.gromozeka.presentation.services.TurnCompletionNotificationService
import com.gromozeka.domain.model.Settings
import com.gromozeka.presentation.ui.AgentMentionCandidate
import com.gromozeka.presentation.ui.AgentMentionResolution
import com.gromozeka.presentation.ui.buildAgentMentionCandidates
import com.gromozeka.presentation.ui.resolveAgentMention
import com.gromozeka.presentation.ui.state.UIState
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.ArtifactLimits
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationHistoryPage
import com.gromozeka.domain.model.ConversationHistoryPageRequest
import com.gromozeka.domain.model.ConversationHistoryCursor
import com.gromozeka.domain.model.ConversationMessageSelection
import com.gromozeka.domain.model.ConversationContext
import com.gromozeka.domain.model.MessageInstructionGroup
import com.gromozeka.domain.model.MessageInstructionTextShortcut
import com.gromozeka.domain.model.MessageInputContext
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.SquashType
import com.gromozeka.domain.model.TokenUsageStatistics
import com.gromozeka.domain.model.WorkspaceContextReference
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.ConversationHistoryService
import com.gromozeka.domain.service.ConversationExecutionState
import com.gromozeka.domain.service.ConversationRuntimeControlAction
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.domain.service.ConversationRuntimeSnapshot
import com.gromozeka.domain.service.ActiveGenerationSnapshot
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.CommandMonitor
import com.gromozeka.domain.service.CommandTask
import com.gromozeka.domain.service.ConversationRuntimeService
import com.gromozeka.domain.service.ConversationRuntimeToolExecution
import com.gromozeka.domain.service.ConversationRuntimeTraceEntry
import com.gromozeka.domain.service.ConversationTokenStatsService
import com.gromozeka.domain.service.QueuedMessagePlacement
import com.gromozeka.domain.service.SettingsService
import com.gromozeka.shared.uuid.uuid7
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

class TabViewModel(
    val conversationId: Conversation.Id,
    val projectId: Project.Id,
    private val currentUserAuthor: Conversation.Message.Author.User,
    private val agentService: AgentDomainService,
    private val conversationRuntimeService: ConversationRuntimeService,
    private val conversationService: ConversationDomainService,
    private val conversationHistoryService: ConversationHistoryService,
    projectAgents: Flow<List<AgentDefinition>> = agentService.observeByProject(projectId),
    projectConversations: Flow<List<Conversation>> = conversationService.observeByProject(projectId),
    private val settingsService: SettingsService,
    parentScope: CoroutineScope,
    initialTabUiState: UIState.Tab,
    internal val attachmentAcquisitionController: AttachmentAcquisitionController,
    private val artifactTransferService: ArtifactTransferService,
    private val tokenStatsService: ConversationTokenStatsService,
    private val messageInputClientPlatform: MessageInputContext.ClientPlatform,
    private val turnCompletionNotificationService: TurnCompletionNotificationService,
    private val conversationTitle: () -> String,
    val messageDeliveryMode: StateFlow<com.gromozeka.domain.model.MessageDelivery> = MutableStateFlow(com.gromozeka.domain.model.MessageDelivery.STEER),
) {
    private val log = KLoggers.logger(this)
    private val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)
    private val settingsFlow: StateFlow<Settings> = settingsService.settingsFlow
    private val artifactUploadMutex = Mutex()
    private val composerSubmissionMutex = Mutex()
    private val composerSubmissionsInFlight = MutableStateFlow(0)
    val isSubmittingMessage: StateFlow<Boolean> = composerSubmissionsInFlight
        .map { it > 0 }
        .stateIn(scope, SharingStarted.Eagerly, false)
    private val artifactContentCacheMutex = Mutex()
    private val messageSquashMutex = Mutex()
    private val artifactContentCache = linkedMapOf<com.gromozeka.domain.model.Artifact.Id, ByteArray>()
    private var artifactContentCacheBytes = 0

    private val _uiState = MutableStateFlow(initialTabUiState)
    val uiState: StateFlow<UIState.Tab> = _uiState.asStateFlow()

    private val _messageFocusRequest = MutableStateFlow<Conversation.Message.Id?>(null)
    val messageFocusRequest: StateFlow<Conversation.Message.Id?> = _messageFocusRequest.asStateFlow()

    var jsonToShow by mutableStateOf<String?>(null)

    fun requestMessageFocus(messageId: Conversation.Message.Id) {
        scope.launch {
            if (_allMessages.value.none { it.id == messageId }) loadHistoryPage(ConversationHistoryPageRequest(around = messageId), replace = true)
            _messageFocusRequest.value = messageId
        }
    }

    fun consumeMessageFocus(messageId: Conversation.Message.Id) {
        _messageFocusRequest.compareAndSet(messageId, null)
    }

    private var currentRequestJob: kotlinx.coroutines.Job? = null
    private var lastRuntimeSnapshotRevision = -1L
    private var runtimeReplayCompleted = false
    private var claimedUserInput: String? = null
    private val textMessageInputContext = MessageInputContext(
        modality = MessageInputContext.Modality.TEXT,
        source = MessageInputContext.Source.CHAT_INPUT,
        clientPlatform = messageInputClientPlatform,
        reliability = MessageInputContext.Reliability.NORMAL,
    )

    companion object {
        private const val MAX_ARTIFACT_CONTENT_CACHE_BYTES = 32 * 1024 * 1024


    }

    val messageInstructionGroups: List<MessageInstructionGroup>
        get() = settingsFlow.value.userProfile.messageInstructionGroups

    val activeMessageInstructionIds: Set<String> get() = _uiState.value.activeMessageInstructionIds
    val userInput: String get() = _uiState.value.userInput
    val attachmentCapabilities get() = attachmentAcquisitionController.capabilities
    val activeMessageInstructionIdsFlow: StateFlow<Set<String>> = _uiState.map { it.activeMessageInstructionIds }.stateIn(
        scope, SharingStarted.Lazily, initialTabUiState.activeMessageInstructionIds
    )

    private val _allMessages = MutableStateFlow<List<Conversation.Message>>(emptyList())
    val allMessages: StateFlow<List<Conversation.Message>> = _allMessages.asStateFlow()
    private val _historyActivityRevision = MutableStateFlow(0L)
    val historyActivityRevision = _historyActivityRevision.asStateFlow()
    private val historyMutex = Mutex()
    private val historyRequestMutex = Mutex()
    private val historyEventsDuringLoad = mutableListOf<ConversationRuntimeEvent.MessageEmitted>()
    private val historyPositions = mutableMapOf<Conversation.Message.Id, Int>()
    private var historyThreadId: Conversation.Thread.Id? = null
    private var lastUserActivityPosition: Int? = null
    private val _lastUserMessageAt = MutableStateFlow<kotlin.time.Instant?>(null)
    val lastUserMessageAt = _lastUserMessageAt.asStateFlow()
    private var historySequence = 0L
    private val historyAnchor = MutableStateFlow<Conversation.Message.Id?>(null)
    private var runtimeObservationJob: Job? = null
    private val relatedHistoryMessages = MutableStateFlow<List<Conversation.Message>>(emptyList())
    private val _olderHistory = MutableStateFlow<ConversationHistoryCursor?>(null)
    val olderHistory = _olderHistory.asStateFlow()
    private val _newerHistory = MutableStateFlow<ConversationHistoryCursor?>(null)
    val newerHistory = _newerHistory.asStateFlow()
    private val _historyLoading = MutableStateFlow(false)
    val historyLoading = _historyLoading.asStateFlow()
    private val _historyError = MutableStateFlow<String?>(null)
    val historyError = _historyError.asStateFlow()
    private val _deferredHistoryMessages = MutableStateFlow<Set<Conversation.Message.Id>>(emptySet())
    val deferredHistoryMessages = _deferredHistoryMessages.asStateFlow()
    private val _selectedHistoryKinds = MutableStateFlow<Set<ConversationMessageSelection>>(emptySet())
    val selectedHistoryKinds = _selectedHistoryKinds.asStateFlow()
    private val historyDetailLoads = MutableStateFlow<Set<Conversation.Message.Id>>(emptySet())

    fun rememberHistoryAnchor(messageId: Conversation.Message.Id?) { historyAnchor.value = messageId }

    internal fun cleanup() {
        lifecycleJob.cancel()
    }

    fun loadNewerHistory() { loadAdjacentHistory(null, older = false) }

    fun loadOlderHistory(expectedFirstMessageId: Conversation.Message.Id) {
        loadAdjacentHistory(expectedFirstMessageId, older = true)
    }

    fun loadNewerHistory(expectedLastMessageId: Conversation.Message.Id) {
        loadAdjacentHistory(expectedLastMessageId, older = false)
    }

    /** Called under historyMutex; optimistic/live rows outside the page do not move its boundary. */
    private fun loadedHistoryBoundary(messages: List<Conversation.Message>, older: Boolean): Conversation.Message.Id? =
        (if (older) messages.firstOrNull { it.id in historyPositions }
        else messages.lastOrNull { it.id in historyPositions })?.id

    private fun loadAdjacentHistory(expectedBoundary: Conversation.Message.Id?, older: Boolean) {
        scope.launch {
            val request = historyMutex.withLock {
                if (_historyLoading.value) return@withLock null
                val boundary = loadedHistoryBoundary(_allMessages.value, older) ?: return@withLock null
                // The UI can still display the previous window after its request has completed.
                // Never turn a callback from that window into a request using a newer cursor.
                if (expectedBoundary != null && boundary != expectedBoundary) return@withLock null
                val cursor = (if (older) _olderHistory.value else _newerHistory.value) ?: return@withLock null
                if (older) ConversationHistoryPageRequest(before = cursor) else ConversationHistoryPageRequest(after = cursor)
            } ?: return@launch
            // loadHistoryPage also rechecks the cursor after acquiring the request mutex.
            loadHistoryPage(request)
        }
    }

    fun loadLatestHistory() {
        scope.launch { loadHistoryPage(ConversationHistoryPageRequest(), replace = true) }
    }

    fun retryHistory() { scope.launch { loadMessages() } }

    fun loadHistoryDetails(messageId: Conversation.Message.Id) {
        val source = _allMessages.value.firstOrNull { it.id == messageId } ?: return
        val callIds = source.content.filterIsInstance<Conversation.Message.ContentItem.ToolCall>().map { it.id }.toSet()
        val related = relatedHistoryMessages.value + _allMessages.value
        val ids = setOf(messageId) + related.filter { message -> message.content.any {
            it is Conversation.Message.ContentItem.ToolResult && it.toolUseId in callIds
        } }.map { it.id }
        ids.filter { it in _deferredHistoryMessages.value }.forEach { id ->
            scope.launch {
                val previous = historyDetailLoads.getAndUpdate { it + id }
                if (id in previous) return@launch
                try {
                    val full = conversationHistoryService.loadMessage(conversationId, id)
                    historyMutex.withLock {
                        _allMessages.update { messages -> messages.map { if (it.id == id) full else it } }
                        relatedHistoryMessages.update { messages -> messages.map { if (it.id == id) full else it } }
                        _deferredHistoryMessages.update { it - id }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    _historyError.value = error.message
                } finally {
                    historyDetailLoads.update { it - id }
                }
            }
        }
    }

    fun hasDeferredHistoryContent(message: Conversation.Message, deferred: Set<Conversation.Message.Id>): Boolean {
        if (message.id in deferred) return true
        val calls = message.content.filterIsInstance<Conversation.Message.ContentItem.ToolCall>().map { it.id }.toSet()
        return (relatedHistoryMessages.value + _allMessages.value).any { candidate -> candidate.id in deferred && candidate.content.any {
            it is Conversation.Message.ContentItem.ToolResult && it.toolUseId in calls
        } }
    }

    fun toggleHistorySelection(kind: ConversationMessageSelection) {
        scope.launch {
            try {
                val ids = conversationHistoryService.selectMessageIds(conversationId, kind).toSet()
                val selected = ids.isNotEmpty() && ids.all { it in _uiState.value.selectedMessageIds }
                _uiState.update { it.copy(selectedMessageIds = if (selected) it.selectedMessageIds - ids else it.selectedMessageIds + ids) }
                _selectedHistoryKinds.value = if (selected) emptySet() else setOf(kind)
            } catch (error: CancellationException) { throw error
            } catch (error: Exception) { _historyError.value = error.message }
        }
    }
    val conversation = projectConversations.map { conversations ->
        conversations.firstOrNull { it.id == conversationId }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5000), null)

    val conversationDisplayName: String get() = conversationTitle()

    val externalChannel = conversation.map { it?.externalChannel }
        .stateIn(scope, SharingStarted.WhileSubscribed(5000), null)

    val agents: StateFlow<List<AgentDefinition>> = projectAgents
        .stateIn(scope, SharingStarted.WhileSubscribed(5000), emptyList())

    val agentMentionCandidates: StateFlow<List<AgentMentionCandidate>> = combine(
        agents,
        projectConversations,
    ) { agents, conversations ->
        val conversation = conversations.firstOrNull { it.id == conversationId }
        buildAgentMentionCandidates(
            agents,
            conversation?.connectedAgentIds().orEmpty(),
            conversation?.autoRespondAgentIds.orEmpty(),
        )
    }.stateIn(scope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _messageSubmissionError = MutableStateFlow<LocalizedText?>(null)
    val messageSubmissionError: StateFlow<LocalizedText?> = _messageSubmissionError.asStateFlow()

    private val _isWaitingForResponse = MutableStateFlow(false)
    val isWaitingForResponse: StateFlow<Boolean> = _isWaitingForResponse.asStateFlow()
    private val _suggestedRepliesOverride = MutableStateFlow<SuggestedRepliesOverride?>(null)
    val suggestedRepliesOverride: StateFlow<SuggestedRepliesOverride?> = _suggestedRepliesOverride.asStateFlow()
    private val _suggestedRepliesRegeneratingFor = MutableStateFlow<Conversation.Message.Id?>(null)
    val suggestedRepliesRegeneratingFor: StateFlow<Conversation.Message.Id?> =
        _suggestedRepliesRegeneratingFor.asStateFlow()
    private val _executionPauseRequested = MutableStateFlow(false)
    val executionPauseRequested: StateFlow<Boolean> = _executionPauseRequested.asStateFlow()

    private val _pendingMessages = MutableStateFlow<List<PendingUserMessage>>(emptyList())
    val pendingMessages: StateFlow<List<PendingUserMessage>> = _pendingMessages.asStateFlow()
    private val _activeToolExecutions = MutableStateFlow<List<ConversationRuntimeToolExecution>>(emptyList())
    val activeToolExecutions: StateFlow<List<ConversationRuntimeToolExecution>> = _activeToolExecutions.asStateFlow()
    private val _runtimeTrace = MutableStateFlow<List<ConversationRuntimeTraceEntry>>(emptyList())
    val runtimeTrace: StateFlow<List<ConversationRuntimeTraceEntry>> = _runtimeTrace.asStateFlow()
    private val _runtimeSnapshot = MutableStateFlow<ConversationRuntimeSnapshot?>(null)
    val runtimeSnapshot: StateFlow<ConversationRuntimeSnapshot?> = _runtimeSnapshot.asStateFlow()
    private val _activeGeneration = MutableStateFlow<ActiveGenerationSnapshot?>(null)
    val activeGeneration: StateFlow<ActiveGenerationSnapshot?> = _activeGeneration.asStateFlow()
    val pendingMessagesCount: StateFlow<Int> = pendingMessages
        .map { it.size }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    data class SuggestedRepliesOverride(
        val sourceMessageId: Conversation.Message.Id,
        val values: List<String>,
    )

    fun regenerateSuggestedReplies(sourceMessageId: Conversation.Message.Id) {
        if (_suggestedRepliesRegeneratingFor.value != null) return
        scope.launch {
            _suggestedRepliesRegeneratingFor.value = sourceMessageId
            try {
                val replies = conversationService.regenerateSuggestedReplies(
                    conversationId = conversationId,
                    sourceMessageId = sourceMessageId,
                )
                _suggestedRepliesOverride.value = SuggestedRepliesOverride(sourceMessageId, replies)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.error(error) {
                    "Failed to regenerate suggested replies: conversation=${conversationId.value} source=${sourceMessageId.value}"
                }
            } finally {
                _suggestedRepliesRegeneratingFor.value = null
            }
        }
    }
    private val _tokenStats = MutableStateFlow<TokenUsageStatistics.ThreadTotals?>(null)
    val tokenStats: StateFlow<TokenUsageStatistics.ThreadTotals?> = _tokenStats.asStateFlow()
    private val _messageSquashState = MutableStateFlow<MessageSquashUiState>(MessageSquashUiState.Idle)
    val messageSquashState: StateFlow<MessageSquashUiState> = _messageSquashState.asStateFlow()

    private val _memoryActionItemsRefreshKey = MutableStateFlow(0)
    val memoryActionItemsRefreshKey: StateFlow<Int> = _memoryActionItemsRefreshKey.asStateFlow()

    init {
        _uiState.update { it.copy(isWaitingForResponse = false) }

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            observeActiveGeneration()
        }

        scope.launch {
            combine(
                settingsFlow.map { it.userProfile.messageInstructionGroups }.distinctUntilChanged(),
                agentMentionCandidates,
                messageDeliveryMode,
            ) { instructionGroups, mentionCandidates, delivery ->
                Triple(instructionGroups, mentionCandidates, delivery)
            }.collect { (instructionGroups, mentionCandidates, delivery) ->
                _pendingMessages.update { messages ->
                    messages.map { message ->
                        message.copy(
                            composerRoundTripInstructionIds = message.composerRoundTripInstructionIdsOrNull(
                                instructionGroups,
                                currentUserAuthor,
                                mentionCandidates,
                                delivery,
                            ),
                        )
                    }
                }
            }
        }

        scope.launch {
            loadMessages()
            loadTokenStats()
        }
    }

    private suspend fun loadMessages() {
        val request = historyMutex.withLock {
            val anchor = historyAnchor.value
            ConversationHistoryPageRequest(around = anchor, positionHint = anchor?.let { historyPositions[it] })
        }
        loadHistoryPage(request, replace = true)
    }

    private suspend fun loadHistoryPage(request: ConversationHistoryPageRequest, replace: Boolean = false) {
        historyRequestMutex.withLock {
            if (request.before != null && request.before != _olderHistory.value) return
            if (request.after != null && request.after != _newerHistory.value) return
            historyMutex.withLock {
                _historyLoading.value = true
                _historyError.value = null
                historyEventsDuringLoad.clear()
            }
            try {
                val page = conversationHistoryService.loadPage(conversationId, request)
                historyMutex.withLock {
                    applyHistoryPage(page, replace || page.reset || historyThreadId != page.threadId, preserveAnchor = request.positionHint != null)
                    historyEventsDuringLoad.filter { event ->
                        (event.cursorSequence?.let { it > page.eventSequence } != false) &&
                            (event.historyThreadId == null || event.historyThreadId == page.threadId)
                    }.forEach(::applyHistoryEvent)
                }
                if (runtimeObservationJob == null) {
                    runtimeObservationJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        observeRuntimeEvents(page.eventSequence)
                    }
                }
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                _historyError.value = "History request timed out"
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _historyError.value = error.message ?: "History could not be loaded"
                log.error(error) { "Failed to load conversation history page" }
            } finally {
                historyMutex.withLock {
                    historyEventsDuringLoad.clear()
                    _historyLoading.value = false
                }
            }
        }
    }

    private fun applyHistoryPage(page: ConversationHistoryPage, replace: Boolean, preserveAnchor: Boolean) {
        if (historyThreadId != page.threadId) {
            lastUserActivityPosition = page.lastUserActivity?.position
            _lastUserMessageAt.value = page.lastUserActivity?.createdAt
        } else page.lastUserActivity?.let { activity ->
            if (lastUserActivityPosition?.let { activity.position >= it } != false) {
                lastUserActivityPosition = activity.position
                _lastUserMessageAt.value = activity.createdAt
            }
        }
        val anchorPosition = historyAnchor.value?.let { historyPositions[it] }
        val optimistic = _allMessages.value.filter { it.id !in historyPositions }
        val retainedDetails = if (replace) emptyMap() else {
            (_allMessages.value + relatedHistoryMessages.value)
                .filter { it.id !in _deferredHistoryMessages.value }.associateBy { it.id }
        }
        if (replace) {
            historyPositions.clear()
            relatedHistoryMessages.value = emptyList()
            _deferredHistoryMessages.value = emptySet()
            _olderHistory.value = page.older
            _newerHistory.value = page.newer
            historySequence = page.eventSequence
        } else {
            if (page.messages.firstOrNull()?.position?.let { it < (historyPositions.values.minOrNull() ?: Int.MAX_VALUE) } == true) _olderHistory.value = page.older
            if (page.messages.lastOrNull()?.position?.let { it > (historyPositions.values.maxOrNull() ?: -1) } == true) _newerHistory.value = page.newer
        }
        if (replace && preserveAnchor && anchorPosition != null && page.messages.none { it.message.id == historyAnchor.value }) {
            _messageFocusRequest.value = page.messages.minByOrNull { kotlin.math.abs(it.position - anchorPosition) }?.message?.id
        }
        historyThreadId = page.threadId
        page.messages.forEach { historyPositions[it.message.id] = it.position }
        val existing = (if (replace) optimistic else _allMessages.value).associateBy { it.id }
        _allMessages.value = (page.messages.associate { it.message.id to it.message } + existing).values
            .sortedWith(compareBy<Conversation.Message> { historyPositions[it.id] ?: Int.MAX_VALUE }.thenBy { it.createdAt })
        relatedHistoryMessages.update { previous ->
            (previous + page.relatedMessages.map { retainedDetails[it.message.id] ?: it.message })
                .associateBy { it.id }.values.toList()
        }
        _deferredHistoryMessages.update { previous ->
            previous + (page.messages + page.relatedMessages)
                .filter { it.hasMoreContent && it.message.id !in retainedDetails }.map { it.message.id }
        }
    }

    private suspend fun observeRuntimeEvents(afterSequence: Long) {
        try {
            conversationRuntimeService.observeConversation(conversationId, afterSequence).collect { event ->
                handleRuntimeEvent(event)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.error(error) { "Conversation runtime observation failed for $conversationId" }
            _isWaitingForResponse.value = false
            _executionPauseRequested.value = false
            _uiState.update { it.copy(isWaitingForResponse = false) }
        }
    }

    private suspend fun observeActiveGeneration() {
        try {
            conversationRuntimeService.observeActiveGeneration(conversationId).collect {
                _activeGeneration.value = it
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            _activeGeneration.value = null
            log.warn(error) { "Active generation observation failed for $conversationId" }
        }
    }

    private suspend fun handleRuntimeEvent(event: ConversationRuntimeEvent) {
        when (event) {
            is ConversationRuntimeEvent.SnapshotUpdated -> applyRuntimeSnapshot(event.snapshot)
            is ConversationRuntimeEvent.ReplayCompleted -> {
                if (event.historyReset) loadMessages()
                runtimeReplayCompleted = true
            }
            is ConversationRuntimeEvent.MessageEmitted -> {
                val needsRefresh = historyMutex.withLock {
                    if (_historyLoading.value) historyEventsDuringLoad += event
                    if (event.cursorSequence?.let { it <= historySequence } == true) return@withLock false
                    if (event.historyThreadId != null && event.historyThreadId != historyThreadId) {
                        true
                    } else {
                        applyHistoryEvent(event)
                        if (runtimeReplayCompleted) {
                            _historyActivityRevision.update { it + 1 }
                        }
                        false
                    }
                }
                if (needsRefresh) loadMessages()
            }
            is ConversationRuntimeEvent.HistoryChanged -> loadMessages()
            is ConversationRuntimeEvent.CompactionWaitChanged,
            is ConversationRuntimeEvent.AgentResponseCompleted,
            is ConversationRuntimeEvent.AgentTurnFailed -> Unit
            is ConversationRuntimeEvent.ExecutionCompleted -> {
                finishRuntimeExecution()
                if (runtimeReplayCompleted && event.shouldNotifyUser) {
                    turnCompletionNotificationService.notifyTurnCompleted(conversationTitle())
                }
            }
            is ConversationRuntimeEvent.ExecutionFailed -> {
                log.error { "Conversation runtime failed: ${event.failureType ?: "unknown"} ${event.message}" }
                _messageSubmissionError.value = LocalizedText.Literal(event.message)
                finishRuntimeExecution()
            }
        }
    }

    private fun applyHistoryEvent(event: ConversationRuntimeEvent.MessageEmitted) {
        val author = event.message.author as? Conversation.Message.Author.User
        val userPosition = event.historyPosition
        if (event.message.role == Conversation.Message.Role.USER && author?.userId == currentUserAuthor.userId &&
            event.message.providerMetadata["synthetic"] != kotlinx.serialization.json.JsonPrimitive(true) && userPosition != null &&
            lastUserActivityPosition?.let { userPosition > it } != false) {
            lastUserActivityPosition = userPosition
            _lastUserMessageAt.value = event.message.createdAt
        }
        val results = event.message.content.filterIsInstance<Conversation.Message.ContentItem.ToolResult>()
        if (results.isNotEmpty()) {
            val resultIds = results.mapTo(mutableSetOf()) { it.toolUseId }
            val referenced = _allMessages.value.any { message -> message.content.any {
                it is Conversation.Message.ContentItem.ToolCall && it.id in resultIds
            } }
            if (referenced) {
                relatedHistoryMessages.update { previous ->
                    previous.filterNot { it.id == event.message.id } + event.message
                }
                _deferredHistoryMessages.update { if (event.hasMoreContent) it + event.message.id else it - event.message.id }
            }
        }
        val position = event.historyPosition
        if (position != null) {
            val first = historyPositions.values.minOrNull() ?: position
            val last = historyPositions.values.maxOrNull() ?: (position - 1)
            if (position < first) return
            if (position > last + 1) {
                _newerHistory.value = historyThreadId?.let { ConversationHistoryCursor(it, last) }
                return
            }
            historyPositions[event.message.id] = position
        }
        _deferredHistoryMessages.update { if (event.hasMoreContent) it + event.message.id else it - event.message.id }
        upsertRuntimeMessage(event.message)
    }

    private fun applyRuntimeSnapshot(snapshot: ConversationRuntimeSnapshot) {
        if (snapshot.revision < lastRuntimeSnapshotRevision) {
            log.warn {
                "Ignoring stale runtime snapshot: conversation=${conversationId.value} " +
                    "revision=${snapshot.revision} last=$lastRuntimeSnapshotRevision"
            }
            return
        }
        lastRuntimeSnapshotRevision = snapshot.revision

        _pendingMessages.value = snapshot.pendingTasks.mapNotNull {
            it.toPendingUserMessageOrNull(
                messageInstructionGroups,
                currentUserAuthor,
                agentMentionCandidates.value,
                messageDeliveryMode.value,
            )
        }
        _activeToolExecutions.value = snapshot.toolExecutions
        _runtimeTrace.value = snapshot.trace
        _runtimeSnapshot.value = snapshot
        val controlState = snapshot.state?.controlState
        val isRuntimeActive = snapshot.state != null || snapshot.pendingTasks.isNotEmpty()
        val isPaused = controlState == ConversationExecutionState.ControlState.PAUSED ||
            controlState == ConversationExecutionState.ControlState.PAUSE_REQUESTED
        _isWaitingForResponse.value = isRuntimeActive
        _executionPauseRequested.value = isPaused
        _uiState.update { it.copy(isWaitingForResponse = isRuntimeActive) }
    }

    private fun upsertRuntimeMessage(message: Conversation.Message) {
        _pendingMessages.update { pendingMessages ->
            pendingMessages.filterNot { it.userMessage.id == message.id }
        }

        _allMessages.update { current ->
            val existingIndex = current.indexOfFirst { it.id == message.id }
            if (existingIndex != -1) {
                current.toMutableList().also { it[existingIndex] = message }
            } else {
                current + message
            }
        }
        log.debug { "Applied runtime message ${message.id}" }
        if (message.error != null) {
            log.error { "Stream error: ${message.error}" }
            log.error { "Message with error: id=${message.id}, role=${message.role}, content.size=${message.content.size}" }
        }
    }

    private suspend fun finishRuntimeExecution() {
        if (runtimeReplayCompleted) {
            scope.launch { loadTokenStats() }
            notifyMemoryActionItemsMayHaveChanged()
        }
        log.debug { "Conversation runtime completed" }
        currentRequestJob = null
        _activeToolExecutions.value = emptyList()
    }

    private suspend fun loadTokenStats() {
        try {
            val stats = tokenStatsService.getTokenStats(conversationId)
            _tokenStats.value = stats
            log.debug { "Loaded token stats for conversation $conversationId: $stats" }
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            log.error(e) { "Failed to load token stats for conversation $conversationId" }
        }
    }

    val historyContent: StateFlow<ConversationHistoryContent> = combine(
        allMessages,
        settingsFlow
    ) { messages, settings ->
        val visibleMessages = messages.filter { it.isVisibleHistoryMessage(settings) }
        historyMutex.withLock {
            ConversationHistoryContent(visibleMessages, loadedHistoryBoundary(messages, older = true), loadedHistoryBoundary(messages, older = false))
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ConversationHistoryContent()
    )

    val toolResultsMap: StateFlow<Map<String, Conversation.Message.ContentItem.ToolResult>> =
        combine(allMessages, relatedHistoryMessages) { messages, related ->
                (related + messages)
                    .flatMap { message ->
                        message.content.filterIsInstance<Conversation.Message.ContentItem.ToolResult>()
                    }
                    .associateBy { it.toolUseId.value }
            }
            .stateIn(
                scope = scope,
                started = SharingStarted.Lazily,
                initialValue = emptyMap()
            )

    fun selectMessageInstruction(group: MessageInstructionGroup, controlIndex: Int) {
        _uiState.update { currentState -> currentState.withSelectedMessageInstruction(group, controlIndex) }
    }

    fun setVoiceAutoSend(enabled: Boolean) {
        _uiState.update { it.copy(voiceAutoSend = enabled) }
    }

    fun updateUserInput(input: String) {
        _messageSubmissionError.value = null
        val claimedInput = claimedUserInput
        if (claimedInput != null) {
            if (input.isBlank() || input.trimEnd() == claimedInput.trimEnd()) {
                return
            }
            claimedUserInput = null
        }
        val profile = settingsFlow.value.userProfile
        val shortcut = MessageInstructionTextShortcut.consume(
            input = input,
            settings = profile.messageInstructionTextShortcuts,
            groups = profile.messageInstructionGroups,
        )
        _uiState.update { currentState ->
            val selectedState = shortcut?.let { match ->
                currentState.withSelectedMessageInstruction(match.group, match.controlIndex)
            } ?: currentState
            val updatedInput = shortcut?.remainingInput ?: input
            selectedState.copy(
                userInput = updatedInput,
                composerMessageInputContext = selectedState.composerMessageInputContext
                    .takeUnless { updatedInput.isBlank() },
            )
        }
    }

    fun appendUserInput(
        input: String,
        messageInputContext: MessageInputContext? = null,
    ) {
        val appendedText = input.trim()
        if (appendedText.isEmpty()) return

        claimedUserInput = null
        _messageSubmissionError.value = null
        _uiState.update { currentState ->
            currentState.copy(
                userInput = appendComposerText(currentState.userInput, appendedText),
                composerMessageInputContext = messageInputContext ?: currentState.composerMessageInputContext,
            )
        }
    }

    suspend fun sendMessageToSession(
        message: String,
        additionalInstructions: List<Conversation.Message.Instruction> = emptyList(),
        messageInputContext: MessageInputContext? = null,
    ) {
        if (message.isBlank()) {
            return
        }

        val agentDefinitionId = when (val resolution = resolveCurrentAgentMention(message)) {
            AgentMentionResolution.None -> null
            is AgentMentionResolution.Target -> resolution.candidate.agentDefinitionId
            is AgentMentionResolution.Invalid -> {
                _messageSubmissionError.value = resolution.message
                return
            }
        }

        val queuedMessage = createPendingUserMessage(
            message = message,
            additionalInstructions = additionalInstructions,
            messageInputContext = messageInputContext,
            agentDefinitionId = agentDefinitionId,
        )
        _messageSubmissionError.value = null
        sendPendingUserMessage(queuedMessage)
    }

    suspend fun invokeAgent(
        message: String,
        additionalInstructions: List<Conversation.Message.Instruction>,
        agentDefinitionId: AgentDefinition.Id,
        messageInputContext: MessageInputContext? = null,
    ) {
        if (message.isBlank()) return

        _messageSubmissionError.value = null
        val pendingMessage = createPendingUserMessage(
            message = message,
            additionalInstructions = additionalInstructions,
            messageInputContext = messageInputContext,
            agentDefinitionId = agentDefinitionId,
        )
        sendPendingUserMessage(pendingMessage)
    }

    fun submitUserInputToSession() {
        val pendingMessage = claimUserInput() ?: return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            composerSubmissionsInFlight.update { it + 1 }
            var awaitingMentionResolution = true
            try {
                composerSubmissionMutex.withLock {
                    val agentDefinitionId = when (val resolution = resolveCurrentAgentMention(pendingMessage.text)) {
                        AgentMentionResolution.None -> null
                        is AgentMentionResolution.Target -> resolution.candidate.agentDefinitionId
                        is AgentMentionResolution.Invalid -> {
                            _messageSubmissionError.value = resolution.message
                            restoreComposerMessage(pendingMessage)
                            awaitingMentionResolution = false
                            return@withLock
                        }
                    }
                    awaitingMentionResolution = false
                    sendPendingUserMessage(
                        pendingMessage.copy(agentDefinitionId = agentDefinitionId),
                        composerClaimed = true,
                    )
                }
            } catch (error: CancellationException) {
                if (awaitingMentionResolution) restoreComposerMessage(pendingMessage)
                throw error
            } finally {
                if (claimedUserInput == pendingMessage.text) claimedUserInput = null
                composerSubmissionsInFlight.update { it - 1 }
            }
        }
    }

    private suspend fun sendPendingUserMessage(
        queuedMessage: PendingUserMessage,
        composerClaimed: Boolean = false,
    ) {
        if (currentRequestJob?.isActive == true || _isWaitingForResponse.value) {
            if (submitPendingMessage(queuedMessage)) {
                showPendingMessage(queuedMessage)
                if (!composerClaimed) {
                    _uiState.update {
                        it.copy(
                            userInput = "",
                            composerArtifacts = emptyList(),
                            composerMessageInputContext = null,
                            workspaceContextReferences = emptyList(),
                        )
                    }
                }
                log.info {
                    "Queued user message for conversation $conversationId because previous request is still running"
                }
            } else {
                if (composerClaimed) restoreComposerMessage(queuedMessage)
                log.warn { "Runtime queue rejected end-of-turn message for conversation $conversationId" }
            }
            return
        }

        sendPendingMessageToSession(queuedMessage, composerClaimed)
    }

    private fun claimUserInput(): PendingUserMessage? {
        while (true) {
            val currentState = _uiState.value
            if (currentState.userInput.isBlank() && currentState.composerArtifacts.isEmpty()) return null

            val pendingMessage = createPendingUserMessage(
                message = currentState.userInput,
                additionalInstructions = emptyList(),
                messageInputContext = currentState.composerMessageInputContext ?: textMessageInputContext,
                currentState = currentState,
            )
            val clearedState = currentState.copy(
                userInput = "",
                composerArtifacts = emptyList(),
                composerMessageInputContext = null,
                workspaceContextReferences = emptyList(),
            )
            if (_uiState.compareAndSet(currentState, clearedState)) {
                claimedUserInput = currentState.userInput
                _messageSubmissionError.value = null
                return pendingMessage
            }
        }
    }

    private suspend fun resolveCurrentAgentMention(message: String): AgentMentionResolution {
        if ('@' !in message) return AgentMentionResolution.None
        return try {
            val agents = agentService.findByProject(projectId)
            val conversation = conversationService.findById(conversationId)
                ?: error("Conversation not found: ${conversationId.value}")
            resolveAgentMention(
                message = message,
                candidates = buildAgentMentionCandidates(agents, conversation.connectedAgentIds()),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AgentMentionResolution.Invalid(error.localizedText("client.mention.failed"))
        }
    }

    private fun restoreComposerMessage(pendingMessage: PendingUserMessage) {
        claimedUserInput = null
        _uiState.update { currentState ->
            val restoredInput = when {
                currentState.userInput.isBlank() -> pendingMessage.text
                currentState.userInput == pendingMessage.text -> currentState.userInput
                else -> "${pendingMessage.text}\n\n${currentState.userInput}"
            }
            currentState.copy(
                userInput = restoredInput,
                composerMessageInputContext = pendingMessage.messageInputContext
                    ?: currentState.composerMessageInputContext,
                composerArtifacts = (pendingMessage.artifacts + currentState.composerArtifacts)
                    .distinctBy { it.id },
                workspaceContextReferences =
                    (pendingMessage.workspaceContextReferences + currentState.workspaceContextReferences)
                        .distinctBy { it.kind to it.relativePath },
            )
        }
    }

    fun cancelPendingMessage(messageId: String) {
        val message = _pendingMessages.value.firstOrNull { it.id == messageId }
        _pendingMessages.update { messages ->
            messages.filterNot { it.id == messageId }
        }
        message?.let { pendingMessage ->
            scope.launch {
                pendingMessage.cancelRuntimeQueueIfNeeded()
            }
        }
    }

    fun editPendingMessage(messageId: String) {
        val message = _pendingMessages.value.firstOrNull { it.id == messageId } ?: return
        val instructionIds = message.composerRoundTripInstructionIdsOrNull(
            messageInstructionGroups,
            currentUserAuthor,
            agentMentionCandidates.value,
            messageDeliveryMode.value,
        ) ?: return
        _pendingMessages.update { messages ->
            messages.filterNot { it.id == messageId }
        }
        scope.launch {
            message.cancelRuntimeQueueIfNeeded()
        }
        _uiState.update {
            it.copy(
                userInput = message.text,
                composerArtifacts = message.artifacts,
                composerMessageInputContext = message.messageInputContext,
                workspaceContextReferences = message.workspaceContextReferences,
                activeMessageInstructionIds = instructionIds,
            )
        }
    }

    fun sendPendingMessageInCurrentTurn(messageId: String) {
        val pendingMessage = _pendingMessages.value.firstOrNull { it.id == messageId } ?: return
        if (pendingMessage.isRuntime) return
        val agentDefinitionId = pendingMessage.steeringAgentId
        val activeAgentDefinitionId = (_runtimeSnapshot.value?.activeTask ?: _runtimeSnapshot.value?.continuationTask)
            ?.primaryAgentDefinitionIdOrNull()
        if (agentDefinitionId == null ||
            agentDefinitionId != activeAgentDefinitionId ||
            pendingMessage.delivery == MessageDelivery.STEER
        ) {
            return
        }

        val steeredMessage = pendingMessage.copy(
            agentDefinitionId = agentDefinitionId,
            delivery = MessageDelivery.STEER,
        )
        _pendingMessages.update { messages ->
            messages.map { message ->
                if (message.id == messageId) steeredMessage else message
            }
        }
        scope.launch {
            val runtimeAccepted = runCatching {
                conversationRuntimeService.submitMessage(
                    conversationId = conversationId,
                    message = steeredMessage.userMessage,
                    agentDefinitionId = agentDefinitionId,
                    delivery = MessageDelivery.STEER,
                )
            }.onFailure { error ->
                log.warn(error) {
                    "Runtime queue rejected live steering message for conversation $conversationId: ${error.message}"
                }
            }.getOrDefault(false)

            if (!runtimeAccepted) {
                _pendingMessages.update { messages ->
                    messages.map { message ->
                        if (message.id == messageId && message.delivery == MessageDelivery.STEER) {
                            pendingMessage
                        } else {
                            message
                        }
                    }
                }
                return@launch
            }
        }
    }

    private fun createPendingUserMessage(
        message: String,
        additionalInstructions: List<Conversation.Message.Instruction>,
        messageInputContext: MessageInputContext? = null,
        currentState: UIState.Tab = _uiState.value,
        agentDefinitionId: AgentDefinition.Id? = null,
    ): PendingUserMessage {
        val activeInstructions = messageInstructionGroups.mapNotNull { group ->
            val activeControlIndex = group.controls.indexOfFirst { control ->
                control.data.id in currentState.activeMessageInstructionIds
            }

            val selectedControlIndex = if (activeControlIndex >= 0) activeControlIndex else group.selectedByDefault
            val selectedControl = group.controls[selectedControlIndex]

            if (selectedControl.includeInMessage) {
                selectedControl.data
            } else null
        }

        val workspaceContextInstruction = currentState.workspaceContextReferences
            .takeIf { it.isNotEmpty() }
            ?.let { Conversation.Message.Instruction.WorkspaceContext(it) }

        val suppliedInputContextInstruction = additionalInstructions
            .filterIsInstance<Conversation.Message.Instruction.MessageInputRuntimeContext>()
            .lastOrNull()
        val inputContextInstruction = messageInputContext
            ?.let { Conversation.Message.Instruction.MessageInputRuntimeContext(it) }
            ?: suppliedInputContextInstruction
        val otherAdditionalInstructions = additionalInstructions.filterNot {
            it is Conversation.Message.Instruction.MessageInputRuntimeContext
        }
        val instructions = listOfNotNull(inputContextInstruction) +
            activeInstructions +
            listOfNotNull(workspaceContextInstruction) +
            otherAdditionalInstructions

        val content = buildList {
            message.takeIf(String::isNotBlank)?.let {
                add(Conversation.Message.ContentItem.UserMessage(it))
            }
            currentState.composerArtifacts.forEach { artifact ->
                add(Conversation.Message.ContentItem.ArtifactItem(artifact))
            }
        }
        require(content.isNotEmpty()) { "User message must contain text or an attachment" }

        val userMessage = Conversation.Message(
            id = Conversation.Message.Id(uuid7()),
            conversationId = conversationId,
            role = Conversation.Message.Role.USER,
            author = currentUserAuthor.takeUnless {
                instructions.any { instruction ->
                    instruction is Conversation.Message.Instruction.Source.Agent
                }
            },
            content = content,
            createdAt = Clock.System.now(),
            instructions = instructions
        )

        val pendingMessage = PendingUserMessage(
            userMessage = userMessage,
            agentDefinitionId = agentDefinitionId,
            autoRespondAgentIds = agentMentionCandidates.value.filter { it.connected && it.autoRespond }
                .mapTo(linkedSetOf()) { it.agentDefinitionId },
            delivery = messageDeliveryMode.value,
        )
        return pendingMessage.copy(
            composerRoundTripInstructionIds = pendingMessage.composerRoundTripInstructionIdsOrNull(
                messageInstructionGroups,
                currentUserAuthor,
                agentMentionCandidates.value,
                messageDeliveryMode.value,
            ),
        )
    }

    private suspend fun sendPendingMessageToSession(
        pendingMessage: PendingUserMessage,
        composerClaimed: Boolean,
    ) {
        val userMessage = pendingMessage.userMessage

        _allMessages.update { it + userMessage }
        _isWaitingForResponse.value = true
        _executionPauseRequested.value = false
        _uiState.update {
            if (composerClaimed) {
                it.copy(isWaitingForResponse = true)
            } else {
                it.copy(
                    userInput = "",
                    composerArtifacts = emptyList(),
                    composerMessageInputContext = null,
                    workspaceContextReferences = emptyList(),
                    isWaitingForResponse = true,
                )
            }
        }

        val requestJob = scope.launch {
            try {
                log.debug { "Submitting message to conversation $conversationId" }
                val accepted = submitPendingMessage(pendingMessage)
                if (!accepted) {
                    _allMessages.update { messages ->
                        messages.filterNot { it.id == userMessage.id }
                    }
                    _isWaitingForResponse.value = false
                    restoreComposerMessage(pendingMessage)
                    _uiState.update { it.copy(isWaitingForResponse = false) }
                    log.warn { "Runtime rejected submitted message for conversation $conversationId" }
                }
            } catch (e: Exception) {
                _allMessages.update { messages ->
                    messages.filterNot { it.id == userMessage.id }
                }
                _isWaitingForResponse.value = false
                restoreComposerMessage(pendingMessage)
                _uiState.update { it.copy(isWaitingForResponse = false) }
                log.error(e) { "Failed to submit message" }
            } finally {
                currentRequestJob = null
            }
        }
        currentRequestJob = requestJob
        requestJob.join()
    }

    private suspend fun submitPendingMessage(pendingMessage: PendingUserMessage): Boolean = try {
        val accepted = conversationRuntimeService.submitMessage(
            conversationId = conversationId,
            message = pendingMessage.userMessage,
            agentDefinitionId = pendingMessage.agentDefinitionId,
            delivery = pendingMessage.delivery,
        )
        if (!accepted) {
            _messageSubmissionError.value = localizedText("client.message.rejected")
        }
        accepted
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        _messageSubmissionError.value = error.localizedText("client.message.submissionFailed")
        log.warn(error) {
            "Runtime queue request failed for conversation $conversationId: ${error.message}"
        }
        false
    }

    private fun showPendingMessage(pendingMessage: PendingUserMessage) {
        _pendingMessages.update { messages ->
            if (messages.any { it.id == pendingMessage.id }) {
                messages
            } else {
                messages + pendingMessage
            }
        }
    }

    private suspend fun PendingUserMessage.cancelRuntimeQueueIfNeeded() {
        conversationRuntimeService.cancelQueuedMessage(conversationId, userMessage.id)
    }

    private fun Conversation.connectedAgentIds(): Set<AgentDefinition.Id> =
        participants.filterIsInstance<Conversation.Participant.Agent>()
            .mapTo(mutableSetOf(), Conversation.Participant.Agent::agentDefinitionId)

    fun notifyMemoryActionItemsMayHaveChanged() {
        _memoryActionItemsRefreshKey.update { it + 1 }
    }

    fun interrupt() {
        log.debug { "Interrupting current request for conversation $conversationId" }
        _activeToolExecutions.value = emptyList()
        _runtimeTrace.value = emptyList()
        scope.launch {
            runCatching {
                conversationRuntimeService.controlExecution(conversationId, ConversationRuntimeControlAction.INTERRUPT)
            }.onFailure { error ->
                log.warn(error) { "Runtime interrupt request failed for conversation $conversationId: ${error.message}" }
            }
        }
        currentRequestJob?.cancel()
        currentRequestJob = null
        _isWaitingForResponse.value = false
        _uiState.update { it.copy(isWaitingForResponse = false) }
    }

    fun cancelCommandTask(taskId: CommandTask.Id) {
        scope.launch {
            runCatching {
                conversationRuntimeService.cancelCommandTask(conversationId, taskId)
            }.onFailure { error ->
                log.warn(error) { "Command task cancellation failed for ${taskId.value}: ${error.message}" }
            }
        }
    }

    fun cancelCommandMonitor(monitorId: CommandMonitor.Id) {
        scope.launch {
            runCatching {
                conversationRuntimeService.cancelCommandMonitor(conversationId, monitorId)
            }.onFailure { error ->
                log.warn(error) { "Command monitor cancellation failed for ${monitorId.value}: ${error.message}" }
            }
        }
    }

    fun pauseExecution() {
        scope.launch {
            val accepted = runCatching {
                conversationRuntimeService.controlExecution(conversationId, ConversationRuntimeControlAction.PAUSE)
            }.onFailure { error ->
                log.warn(error) { "Runtime pause request failed for conversation $conversationId: ${error.message}" }
            }.getOrDefault(false)
            if (accepted) {
                _executionPauseRequested.value = true
            }
        }
    }

    fun resumeExecution() {
        scope.launch {
            val accepted = runCatching {
                conversationRuntimeService.controlExecution(conversationId, ConversationRuntimeControlAction.RESUME)
            }.onFailure { error ->
                log.warn(error) { "Runtime resume request failed for conversation $conversationId: ${error.message}" }
            }.getOrDefault(false)
            if (accepted) {
                _executionPauseRequested.value = false
            }
        }
    }

    fun stopExecution(): Job =
        scope.launch {
            val accepted = runCatching {
                conversationRuntimeService.controlExecution(conversationId, ConversationRuntimeControlAction.STOP)
            }.onFailure { error ->
                log.warn(error) { "Runtime stop request failed for conversation $conversationId: ${error.message}" }
            }.getOrDefault(false)
            if (accepted) {
                _activeToolExecutions.value = emptyList()
                _runtimeTrace.value = emptyList()
            }
        }

    fun pickAttachments() {
        acquireAndUploadAttachments(attachmentAcquisitionController::pickAttachments)
    }

    fun captureScreenshot() {
        acquireAndUploadAttachments {
            listOfNotNull(attachmentAcquisitionController.captureScreenshot())
        }
    }

    fun removeComposerArtifact(id: com.gromozeka.domain.model.Artifact.Id) {
        val removedArtifact = _uiState.value.composerArtifacts.firstOrNull { it.id == id }
        _uiState.update { state ->
            state.copy(
                composerArtifacts = state.composerArtifacts.filterNot { it.id == id },
                composerArtifactError = null,
            )
        }
        if (removedArtifact != null) {
            scope.launch {
                runCatching { artifactTransferService.deleteDraft(id) }
                    .onFailure { error ->
                        log.warn(error) { "Failed to release draft artifact ${id.value}: ${error.message}" }
                    }
            }
        }
    }

    fun clearComposerArtifactError() {
        _uiState.update { it.copy(composerArtifactError = null) }
    }

    suspend fun loadArtifactContent(id: com.gromozeka.domain.model.Artifact.Id): ByteArray {
        artifactContentCacheMutex.withLock {
            artifactContentCache[id]?.let { return it }
        }

        val content = artifactTransferService.download(id)
        if (content.size > MAX_ARTIFACT_CONTENT_CACHE_BYTES) return content

        artifactContentCacheMutex.withLock {
            artifactContentCache[id]?.let { return it }
            while (
                artifactContentCacheBytes + content.size > MAX_ARTIFACT_CONTENT_CACHE_BYTES &&
                artifactContentCache.isNotEmpty()
            ) {
                val oldest = artifactContentCache.entries.first()
                artifactContentCache.remove(oldest.key)
                artifactContentCacheBytes -= oldest.value.size
            }
            artifactContentCache[id] = content
            artifactContentCacheBytes += content.size
        }
        return content
    }

    internal fun acquireAndUploadAttachments(
        acquire: suspend () -> List<com.gromozeka.domain.model.ArtifactUpload>,
    ): Job {
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            artifactUploadMutex.withLock {
                _uiState.update {
                    it.copy(
                        composerArtifactUploadInProgress = true,
                        composerArtifactError = null,
                    )
                }
                try {
                    acquire().forEach { upload ->
                        if (upload.content.size > ArtifactLimits.MAX_FILE_BYTES) {
                            throw LocalizedTextException(localizedText(
                                "client.attachment.fileTooLarge",
                                "file" to upload.fileName,
                                "limit" to ArtifactLimits.MAX_FILE_BYTES / (1024 * 1024),
                            ))
                        }
                        val currentArtifacts = _uiState.value.composerArtifacts
                        if (currentArtifacts.size >= ArtifactLimits.MAX_ARTIFACTS_PER_MESSAGE) {
                            throw LocalizedTextException(localizedPlural(
                                "client.attachment.tooMany",
                                ArtifactLimits.MAX_ARTIFACTS_PER_MESSAGE.toLong(),
                            ))
                        }
                        val totalBytes = currentArtifacts.sumOf { it.sizeBytes ?: 0L } + upload.content.size
                        if (totalBytes > ArtifactLimits.MAX_TOTAL_BYTES_PER_MESSAGE) {
                            throw LocalizedTextException(localizedText(
                                "client.attachment.totalTooLarge",
                                "limit" to ArtifactLimits.MAX_TOTAL_BYTES_PER_MESSAGE / (1024 * 1024),
                            ))
                        }
                        val reference = artifactTransferService.upload(conversationId, upload)
                        _uiState.update { state ->
                            state.copy(
                                composerArtifacts = (state.composerArtifacts + reference)
                                    .distinctBy { it.id },
                            )
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    log.warn(error) { "Artifact acquisition failed: ${error.message}" }
                    _uiState.update {
                        it.copy(composerArtifactError = error.asAttachmentFailure())
                    }
                } finally {
                    _uiState.update { it.copy(composerArtifactUploadInProgress = false) }
                }
            }
        }
    }

    fun toggleMessageSelection(messageId: Conversation.Message.Id) {
        _selectedHistoryKinds.value = emptySet()
        _uiState.update { currentState ->
            val selectedIds = currentState.selectedMessageIds
            val wasSelected = messageId in selectedIds
            val newSelectedIds = if (wasSelected) {
                selectedIds - messageId
            } else {
                selectedIds + messageId
            }
            val action = !wasSelected
            
            currentState.copy(
                selectedMessageIds = newSelectedIds,
                lastToggledMessageId = messageId,
                lastToggleAction = action
            )
        }
    }
    
    fun toggleMessageSelectionRange(messageId: Conversation.Message.Id, isShiftPressed: Boolean) {
        _selectedHistoryKinds.value = emptySet()
        if (!isShiftPressed || _uiState.value.lastToggledMessageId == null) {
            toggleMessageSelection(messageId)
            return
        }

        val lastId = _uiState.value.lastToggledMessageId ?: return
        val allMessages = _allMessages.value.filter { it.isVisibleHistoryMessage(settingsFlow.value) }
        
        val lastIndex = allMessages.indexOfFirst { it.id == lastId }
        val currentIndex = allMessages.indexOfFirst { it.id == messageId }
        
        if (lastIndex == -1 || currentIndex == -1) {
            toggleMessageSelection(messageId)
            return
        }

        val startIndex = minOf(lastIndex, currentIndex)
        val endIndex = maxOf(lastIndex, currentIndex)
        val rangeIds = allMessages.subList(startIndex, endIndex + 1).map { it.id }.toSet()

        _uiState.update { currentState ->
            val action = currentState.lastToggleAction ?: true
            
            val newSelectedIds = if (action) {
                currentState.selectedMessageIds + rangeIds
            } else {
                currentState.selectedMessageIds - rangeIds
            }
            
            currentState.copy(
                selectedMessageIds = newSelectedIds,
                lastToggledMessageId = messageId,
                lastToggleAction = action
            )
        }
    }

    fun toggleActivityExpansion(key: String) {
        if (key !in _uiState.value.expandedActivityKeys) {
            key.split(':').getOrNull(1)?.let { loadHistoryDetails(Conversation.Message.Id(it)) }
        }
        _uiState.update { current ->
            val expanded = current.expandedActivityKeys
            current.copy(expandedActivityKeys = if (key in expanded) expanded - key else expanded + key)
        }
    }

    fun toggleContentItemCollapse(messageId: Conversation.Message.Id, contentItemIndex: Int) {
        _uiState.update { currentState ->
            val currentCollapsed = currentState.collapsedContentItems[messageId] ?: emptySet()
            val newCollapsed = if (contentItemIndex in currentCollapsed) {
                currentCollapsed - contentItemIndex
            } else {
                currentCollapsed + contentItemIndex
            }
            
            val newCollapsedContentItems = if (newCollapsed.isEmpty()) {
                currentState.collapsedContentItems - messageId
            } else {
                currentState.collapsedContentItems + (messageId to newCollapsed)
            }
            
            currentState.copy(collapsedContentItems = newCollapsedContentItems)
        }
    }

    fun clearMessageSelection() {
        _selectedHistoryKinds.value = emptySet()
        _uiState.update { it.copy(selectedMessageIds = emptySet()) }
    }

    /** Paging projections can be truncated; pin from one explicitly loaded full message instead. */
    suspend fun loadPinMessageText(messageId: Conversation.Message.Id): String? {
        val message = conversationHistoryService.loadMessage(conversationId, messageId)
        require(message.id == messageId && message.conversationId == conversationId) {
            "Conversation pin source is unavailable"
        }
        return message.pinTextSnapshot()
    }

    fun startEditMessage(messageId: Conversation.Message.Id) {
        if (messageId in ConversationContext(_allMessages.value).protectedMessageIds()) return
        scope.launch {
            try {
                val message = conversationHistoryService.loadMessage(conversationId, messageId)
                if (messageId in ConversationContext(_allMessages.value).protectedMessageIds()) return@launch
                val text = message.editableText() ?: return@launch
                _uiState.update { it.copy(editingMessageId = messageId, editingMessageText = text) }
            } catch (error: CancellationException) { throw error
            } catch (error: Exception) { _historyError.value = error.message }
        }
    }

    fun startEditLatestUserMessage(): Boolean {
        scope.launch {
            try {
                val message = conversationHistoryService.latestUserMessage(conversationId) ?: return@launch
                if (message.id in ConversationContext(_allMessages.value).protectedMessageIds()) return@launch
                val text = message.editableText() ?: return@launch
                _uiState.update { it.copy(editingMessageId = message.id, editingMessageText = text) }
            } catch (error: CancellationException) { throw error
            } catch (error: Exception) { _historyError.value = error.message }
        }
        return true
    }

    fun updateEditingMessageText(text: String) {
        _uiState.update { it.copy(editingMessageText = text) }
    }

    fun cancelEditMessage() {
        _uiState.update {
            it.copy(
                editingMessageId = null,
                editingMessageText = ""
            )
        }
    }

    suspend fun confirmEditMessage() {
        val editingId = _uiState.value.editingMessageId ?: return
        val newText = _uiState.value.editingMessageText

        try {
            val message = conversationHistoryService.loadMessage(conversationId, editingId)
            val newContent = message.withEditedText(newText)

            conversationHistoryService.editMessage(conversationId, editingId, newContent)

            cancelEditMessage()
            clearMessageSelection()
            loadMessages()

            log.debug { "Message $editingId edited successfully" }
        } catch (e: Exception) {
            log.error(e) { "Failed to edit message $editingId" }
        }
    }

    suspend fun deleteMessage(messageId: Conversation.Message.Id) {
        try {
            conversationHistoryService.deleteMessages(conversationId, listOf(messageId))
            loadMessages()
            log.debug { "Message $messageId deleted successfully" }
        } catch (e: Exception) {
            log.error(e) { "Failed to delete message $messageId" }
        }
    }

    suspend fun squashSelectedMessages() {
        runSelectedMessageSquash(SquashType.CONCATENATE)
    }

    suspend fun distillSelectedMessages() {
        runSelectedMessageSquash(SquashType.DISTILL)
    }

    suspend fun compactSelectedMessages() {
        runSelectedMessageSquash(SquashType.COMPACT)
    }

    private suspend fun runSelectedMessageSquash(
        squashType: SquashType,
    ) {
        val selectedIds = _uiState.value.selectedMessageIds
        val fullSelection = ConversationMessageSelection.ALL in _selectedHistoryKinds.value
        val minimum = if (squashType == SquashType.CONCATENATE) 2 else 1
        if (selectedIds.size < minimum) {
            _messageSquashState.value = MessageSquashUiState.Failed(
                squashType,
                if (minimum == 2) localizedText("client.message.selectAtLeastTwo")
                else localizedText("client.message.selectAtLeastOne"),
            )
            return
        }
        if (!messageSquashMutex.tryLock()) return

        _messageSquashState.value = MessageSquashUiState.Running(squashType)
        try {
            conversationHistoryService.compactMessages(
                conversationId = conversationId,
                messageIds = if (fullSelection) emptyList() else selectedIds.toList(),
                fullSelection = fullSelection,
                strategy = squashType,
            )
            clearMessageSelection()
            loadMessages()
            val succeededState = MessageSquashUiState.Succeeded(squashType)
            _messageSquashState.value = succeededState
            scope.launch {
                delay(3_000)
                _messageSquashState.compareAndSet(succeededState, MessageSquashUiState.Idle)
            }
            log.info { "Message squash completed: type=$squashType selectedCount=${selectedIds.size}" }
        } catch (error: CancellationException) {
            _messageSquashState.value = MessageSquashUiState.Idle
            throw error
        } catch (error: Exception) {
            val message = error.localizedText()
            _messageSquashState.value = MessageSquashUiState.Failed(squashType, message)
            log.error(error) { "Message squash failed: type=$squashType" }
        } finally {
            messageSquashMutex.unlock()
        }
    }

    suspend fun deleteSelectedMessages() {
        val selectedIds = _uiState.value.selectedMessageIds
        if (selectedIds.isEmpty()) {
            log.warn { "No messages selected for deletion" }
            return
        }

        try {
            conversationHistoryService.deleteMessages(
                conversationId,
                selectedIds.toList()
            )

            clearMessageSelection()
            loadMessages()

            log.debug { "Deleted ${selectedIds.size} message(s) successfully" }
        } catch (e: Exception) {
            log.error(e) { "Failed to delete messages" }
        }
    }
}

internal fun appendComposerText(currentInput: String, appendedText: String): String {
    val normalizedAppend = appendedText.trim()
    if (normalizedAppend.isEmpty()) return currentInput
    val separator = if (currentInput.isBlank() || currentInput.last().isWhitespace()) "" else " "
    return "$currentInput$separator$normalizedAppend"
}

sealed interface MessageSquashUiState {
    data object Idle : MessageSquashUiState
    data class Running(val squashType: SquashType) : MessageSquashUiState
    data class Succeeded(val squashType: SquashType) : MessageSquashUiState
    data class Failed(val squashType: SquashType, val message: LocalizedText) : MessageSquashUiState
}

private fun UIState.Tab.withSelectedMessageInstruction(
    group: MessageInstructionGroup,
    controlIndex: Int,
): UIState.Tab {
    val selectedControl = group.controls.getOrNull(controlIndex) ?: return this
    val selectedId = selectedControl.data.id
    if (selectedId in activeMessageInstructionIds) return this

    val groupInstructionIds = group.controls.mapTo(mutableSetOf()) { control -> control.data.id }
    return copy(activeMessageInstructionIds = activeMessageInstructionIds - groupInstructionIds + selectedId)
}

/** Visible messages and their unfiltered loaded-window boundaries are one presentation snapshot. */
private fun Conversation.Message.isVisibleHistoryMessage(settings: Settings): Boolean {
    val containsOnlyToolResults = content.isNotEmpty() &&
        content.all { it is Conversation.Message.ContentItem.ToolResult }
    if (containsOnlyToolResults) return false
    if (settings.userDeviceSettings.showSystemMessages) return true
    return role != Conversation.Message.Role.SYSTEM || content.any { item ->
        item is Conversation.Message.ContentItem.System &&
            item.level == Conversation.Message.ContentItem.System.SystemLevel.ERROR
    }
}

data class ConversationHistoryContent(
    val messages: List<Conversation.Message> = emptyList(),
    val firstLoadedMessageId: Conversation.Message.Id? = null,
    val lastLoadedMessageId: Conversation.Message.Id? = null,
)

data class PendingUserMessage(
    val userMessage: Conversation.Message,
    val agentDefinitionId: AgentDefinition.Id?,
    val delivery: MessageDelivery,
    val autoRespondAgentIds: Set<AgentDefinition.Id> = emptySet(),
    val composerRoundTripInstructionIds: Set<String>? = null,
) {
    val steeringAgentId: AgentDefinition.Id? get() = agentDefinitionId ?: autoRespondAgentIds.singleOrNull()
    val id: String get() = userMessage.id.value
    val isRuntime: Boolean get() = userMessage.role == Conversation.Message.Role.RUNTIME

    val text: String
        get() = userMessage.content.mapNotNull { item ->
            when (item) {
                is Conversation.Message.ContentItem.UserMessage -> item.text
                is Conversation.Message.ContentItem.VisualInteraction -> "[Visual] ${item.caption()}"
                else -> null
            }
        }.joinToString("\n")

    val editable: Boolean get() = composerRoundTripInstructionIds != null

    val artifacts: List<com.gromozeka.domain.model.Artifact.Reference>
        get() = userMessage.content
            .filterIsInstance<Conversation.Message.ContentItem.ArtifactItem>()
            .map { it.artifact }

    val workspaceContextReferences: List<WorkspaceContextReference>
        get() = userMessage.instructions
            .filterIsInstance<Conversation.Message.Instruction.WorkspaceContext>()
            .flatMap { it.references }

    val messageInputContext: MessageInputContext?
        get() = userMessage.instructions
            .filterIsInstance<Conversation.Message.Instruction.MessageInputRuntimeContext>()
            .lastOrNull()
            ?.context
}

private fun Conversation.Message.composerRoundTripInstructionIdsOrNull(
    instructionGroups: List<MessageInstructionGroup>,
    currentUserAuthor: Conversation.Message.Author.User,
): Set<String>? {
    if (
        role != Conversation.Message.Role.USER ||
        (author as? Conversation.Message.Author.User)?.userId != currentUserAuthor.userId ||
        originalIds.isNotEmpty() ||
        replyTo != null ||
        providerMetadata.isNotEmpty() ||
        error != null
    ) return null

    val textItems = content.filterIsInstance<Conversation.Message.ContentItem.UserMessage>()
    if (textItems.size > 1) return null
    val text = textItems.singleOrNull()?.text.orEmpty()
    val artifacts = content.filterIsInstance<Conversation.Message.ContentItem.ArtifactItem>()
    val expectedContent = buildList {
        text.takeIf(String::isNotBlank)?.let {
            add(Conversation.Message.ContentItem.UserMessage(it))
        }
        artifacts.forEach { add(Conversation.Message.ContentItem.ArtifactItem(it.artifact)) }
    }
    if (expectedContent.isEmpty() || content != expectedContent) return null

    val inputContexts = instructions.filterIsInstance<Conversation.Message.Instruction.MessageInputRuntimeContext>()
    val workspaceContexts = instructions.filterIsInstance<Conversation.Message.Instruction.WorkspaceContext>()
    val userInstructions = instructions.filterIsInstance<Conversation.Message.Instruction.UserInstruction>()
    if (
        inputContexts.size > 1 ||
        workspaceContexts.size > 1 ||
        instructions.size != inputContexts.size + workspaceContexts.size + userInstructions.size
    ) return null

    val selectedControls = buildList {
        instructionGroups.forEach { group ->
            val matchingInstructions = userInstructions.filter { instruction ->
                group.controls.any { it.data.id == instruction.id }
            }
            if (matchingInstructions.size > 1) return null
            val selected = if (matchingInstructions.isNotEmpty()) {
                val instruction = matchingInstructions.single()
                group.controls.singleOrNull { control ->
                    control.includeInMessage && control.data == instruction
                } ?: return null
            } else {
                group.controls.singleOrNull { !it.includeInMessage } ?: return null
            }
            add(selected)
        }
    }
    val expectedUserInstructions = selectedControls.filter { it.includeInMessage }.map { it.data }
    val expectedInstructions = inputContexts + expectedUserInstructions + workspaceContexts
    if (instructions != expectedInstructions) return null

    return selectedControls.mapTo(linkedSetOf()) { it.data.id }
}

private fun PendingUserMessage.composerRoundTripInstructionIdsOrNull(
    instructionGroups: List<MessageInstructionGroup>,
    currentUserAuthor: Conversation.Message.Author.User,
    mentionCandidates: List<AgentMentionCandidate>,
    currentDelivery: MessageDelivery,
): Set<String>? {
    if (delivery != currentDelivery) return null
    val routeMatches = when (val mention = resolveAgentMention(text, mentionCandidates)) {
        AgentMentionResolution.None -> agentDefinitionId == null && autoRespondAgentIds == mentionCandidates
            .filter { it.connected && it.autoRespond }
            .mapTo(linkedSetOf()) { it.agentDefinitionId }

        is AgentMentionResolution.Target -> agentDefinitionId == mention.candidate.agentDefinitionId
        is AgentMentionResolution.Invalid -> false
    }
    if (!routeMatches) return null
    return userMessage.composerRoundTripInstructionIdsOrNull(instructionGroups, currentUserAuthor)
}

private fun ConversationRuntimeTask.toPendingUserMessageOrNull(
    instructionGroups: List<MessageInstructionGroup>,
    currentUserAuthor: Conversation.Message.Author.User,
    mentionCandidates: List<AgentMentionCandidate>,
    currentDelivery: MessageDelivery,
): PendingUserMessage? =
    when (val taskPayload = payload) {
        is ConversationRuntimeTask.Payload.AgentInvocation -> PendingUserMessage(
            userMessage = taskPayload.userMessage,
            agentDefinitionId = taskPayload.agentDefinitionId,
            delivery = placement.toMessageDelivery(),
        ).let { pendingMessage ->
            pendingMessage.copy(composerRoundTripInstructionIds = pendingMessage.composerRoundTripInstructionIdsOrNull(
                instructionGroups,
                currentUserAuthor,
                mentionCandidates,
                currentDelivery,
            ))
        }

        is ConversationRuntimeTask.Payload.PostMessage -> PendingUserMessage(
            userMessage = taskPayload.userMessage,
            agentDefinitionId = null,
            autoRespondAgentIds = taskPayload.autoRespondAgentIds,
            delivery = placement.toMessageDelivery(),
        ).let { pendingMessage ->
            pendingMessage.copy(composerRoundTripInstructionIds = pendingMessage.composerRoundTripInstructionIdsOrNull(
                instructionGroups,
                currentUserAuthor,
                mentionCandidates,
                currentDelivery,
            ))
        }

        else -> null
    }

private fun QueuedMessagePlacement.toMessageDelivery(): MessageDelivery = when (this) {
    QueuedMessagePlacement.AFTER_TOOL_RESULT -> MessageDelivery.STEER
    QueuedMessagePlacement.END_OF_TURN -> MessageDelivery.QUEUE
}

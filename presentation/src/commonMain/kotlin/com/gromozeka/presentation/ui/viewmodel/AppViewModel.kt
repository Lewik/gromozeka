package com.gromozeka.presentation.ui.viewmodel

import com.gromozeka.presentation.services.translation.data.Translation
import com.gromozeka.domain.model.*
import com.gromozeka.domain.repository.TabManager
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.ConversationHistoryService
import com.gromozeka.domain.service.ConversationRuntimeService
import com.gromozeka.domain.service.ConversationTabLayoutService
import com.gromozeka.domain.service.ConversationUnreadStateService
import com.gromozeka.domain.service.ConversationTokenStatsService
import com.gromozeka.domain.service.DefaultAgentProvider
import com.gromozeka.domain.service.SettingsService
import com.gromozeka.client.ArtifactTransferService
import com.gromozeka.presentation.services.AttachmentAcquisitionController
import com.gromozeka.presentation.services.TurnCompletionNotificationService
import com.gromozeka.presentation.ui.state.UIState
import com.gromozeka.presentation.ui.effectiveDisplayName
import com.gromozeka.shared.uuid.uuid7
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AppTabsState(
    val tabs: List<TabViewModel>,
    val currentTabIndex: Int?,
    internal val recentConversationIds: List<Conversation.Id> = emptyList(),
) {
    init {
        require(currentTabIndex == null || currentTabIndex < 0 || currentTabIndex in tabs.indices) {
            "Current tab index $currentTabIndex is outside 0..${tabs.lastIndex}"
        }
    }

    val currentTab: TabViewModel?
        get() = currentTabIndex?.takeIf { it >= 0 }?.let(tabs::get)

    internal fun conversationSwitchOrder(): List<Conversation.Id> =
        (recentConversationIds + tabs.map(TabViewModel::conversationId)).distinct()
}

open class AppViewModel(
    private val currentUserAuthor: Conversation.Message.Author.User,
    private val agentService: AgentDomainService,
    private val conversationRuntimeService: ConversationRuntimeService,
    private val conversationService: ConversationDomainService,
    private val conversationHistoryService: ConversationHistoryService,
    private val settingsService: SettingsService,
    private val scope: CoroutineScope,
    internal val attachmentAcquisitionController: AttachmentAcquisitionController,
    private val artifactTransferService: ArtifactTransferService,
    private val defaultAgentProvider: DefaultAgentProvider,
    private val tokenStatsService: ConversationTokenStatsService,
    private val conversationTabLayoutService: ConversationTabLayoutService,
    private val conversationUnreadStateService: ConversationUnreadStateService,
    private val messageInputClientPlatform: MessageInputContext.ClientPlatform,
    private val turnCompletionNotificationService: TurnCompletionNotificationService,
    private val currentTranslation: () -> Translation,
    private val messageDeliveryMode: StateFlow<MessageDelivery> = MutableStateFlow(MessageDelivery.STEER),
) : TabManager {
    private val log = KLoggers.logger(this)
    private val mutex = Mutex()

    private val mutableTabState = MutableStateFlow(AppTabsState(emptyList(), null))
    val tabState: StateFlow<AppTabsState> = mutableTabState.asStateFlow()
    private var latestAppliedTabLayoutRevision: Long? = null

    private val _conversations = MutableStateFlow<Map<Conversation.Id, Conversation>>(emptyMap())
    val conversations: StateFlow<Map<Conversation.Id, Conversation>> = _conversations.asStateFlow()
    private val sharedProjectAgents = mutableMapOf<Project.Id, StateFlow<List<AgentDefinition>>>()

    private val _unreadConversationIds = MutableStateFlow<Set<Conversation.Id>>(emptySet())
    val unreadConversationIds: StateFlow<Set<Conversation.Id>> = _unreadConversationIds.asStateFlow()
    private val windowFocused = MutableStateFlow(false)

    init {
        // Open tabs own their metadata subscriptions, independently of which UI panels are visible.
        scope.launch {
            tabState.map { state -> state.tabs.mapTo(mutableSetOf()) { it.projectId } }
                .distinctUntilChanged()
                .flatMapLatest { projectIds ->
                    merge(*projectIds.map { projectId ->
                        conversationService.observeByProject(projectId)
                            .retryProjectObservation("conversations", projectId)
                            .map { conversations -> projectId to conversations }
                    }.toTypedArray())
                }
                .collect { (projectId, conversations) ->
                    replaceProjectConversationSnapshots(projectId, conversations)
                }
        }
        scope.launch {
            conversationUnreadStateService.observe()
                .catch { error -> log.warn(error) { "Conversation unread state observation failed" } }
                .collect { state -> _unreadConversationIds.value = state.conversationIds }
        }
        scope.launch {
            combine(tabState.map { it.currentTab }, windowFocused) { tab, focused -> tab.takeIf { focused } }
                .distinctUntilChanged()
                .flatMapLatest { tab ->
                    tab?.allMessages
                        ?.map { messages -> tab.conversationId to messages.lastOrNull()?.id }
                        ?: emptyFlow()
                }
                .distinctUntilChanged()
                .collect { (conversationId) ->
                    runCatching { conversationUnreadStateService.markRead(conversationId) }
                        .onSuccess { state -> _unreadConversationIds.value = state.conversationIds }
                        .onFailure { error ->
                            log.warn(error) {
                                "Failed to mark conversation ${conversationId.value} read: ${error.message}"
                            }
                        }
                }
        }
    }

    fun reportWindowFocus(focused: Boolean) {
        windowFocused.value = focused
    }

    /** Restart keeps the existing default-agent/new-history behavior, but copies the pin catalog atomically. */
    suspend fun restartWithCopiedPins(sourceConversationId: Conversation.Id) {
        val source = conversationService.findById(sourceConversationId)
            ?: error("Conversation is unavailable for restart")
        val defaultAgent = defaultAgentProvider.getDefault()
        val created = conversationService.createWithCopiedPins(
            projectId = source.projectId,
            participants = setOf(
                Conversation.Participant.User(currentUserAuthor.userId),
                Conversation.Participant.Agent(defaultAgent.id),
            ),
            sourceConversationId = sourceConversationId,
        )
        createTab(projectId = created.projectId, conversationId = created.id, initiator = ConversationInitiator.User)
        // Close by captured identity, not an index which another tab change may have shifted.
        val closedLayout = conversationTabLayoutService.close(sourceConversationId)
        mutex.withLock {
            removeLocalTab(sourceConversationId)
            recordTabLayoutRevision(closedLayout.revision)
        }
    }

    override suspend fun createTab(
        projectId: Project.Id,
        agent: AgentDefinition?,
        conversationId: Conversation.Id?,
        initialMessage: Conversation.Message?,
        setAsCurrent: Boolean,
        initiator: ConversationInitiator,
    ): Int = mutex.withLock {
        if (conversationId != null) {
            val current = mutableTabState.value
            val existingIndex = current.tabs.indexOfFirst { it.conversationId == conversationId }
            if (existingIndex >= 0) {
                val openedLayout = conversationTabLayoutService.open(conversationId)
                recordTabLayoutRevision(openedLayout.revision)
                if (setAsCurrent) {
                    updateTabs(current.tabs, existingIndex)
                }
                initialMessage?.let { message ->
                    current.tabs[existingIndex].sendInitialMessage(message, agent?.id)
                }
                return existingIndex
            }
        }

        val tabId = Tab.Id(uuid7())

        val (conversation, initialAgentId) = if (conversationId != null) {
            val existing = conversationService.findById(conversationId)
                ?: error("Conversation not found: $conversationId")
            require(existing.projectId == projectId) {
                "Conversation ${conversationId.value} belongs to project ${existing.projectId.value}, not ${projectId.value}"
            }
            agent?.let {
                require(Conversation.Participant.Agent(it.id) in existing.participants) {
                    "Agent ${it.id.value} is not connected to conversation ${existing.id.value}"
                }
            }
            existing to agent?.id
        } else {
            val newConversationAgent = agent ?: defaultAgentProvider.getDefault()
            conversationService.create(
                projectId = projectId,
                participants = setOf(
                    Conversation.Participant.User(currentUserAuthor.userId),
                    Conversation.Participant.Agent(newConversationAgent.id),
                ),
            ) to agent?.id
        }
        mergeConversationSnapshots(listOf(conversation))

        val parentTabId =
            initialMessage?.instructions?.filterIsInstance<Conversation.Message.Instruction.Source.Agent>()
                ?.firstOrNull()?.tabId

        val initialTabUiState = newTabUiState(
            conversation = conversation,
            tabId = tabId.value,
            parentTabId = parentTabId,
            initiator = initiator,
        )
        val tabViewModel = createTabViewModel(conversation, initialTabUiState)

        val openedLayout = conversationTabLayoutService.open(conversation.id)
        recordTabLayoutRevision(openedLayout.revision)

        val current = mutableTabState.value
        val updatedTabs = current.tabs + tabViewModel
        val newTabIndex = updatedTabs.size - 1
        updateTabs(updatedTabs, if (setAsCurrent) newTabIndex else current.currentTabIndex)

        log.info("Created tab at index $newTabIndex for project=${projectId.value}")
        if (setAsCurrent) log.info("Switched to new tab at index $newTabIndex")

        if (initialMessage != null) {
            tabViewModel.sendInitialMessage(initialMessage, initialAgentId)
        }

        return newTabIndex
    }

    suspend fun sendInterruptToCurrentSession() {
        tabState.value.currentTab?.interrupt()
    }

    suspend fun closeTab(index: Int) {
        val conversationId = mutex.withLock {
            mutableTabState.value.tabs.getOrNull(index)?.conversationId
        } ?: return

        closeConversationTab(conversationId)
    }

    suspend fun closeConversationTab(conversationId: Conversation.Id) {
        val closedLayout = conversationTabLayoutService.close(conversationId)
        mutex.withLock {
            removeLocalTab(conversationId)
            recordTabLayoutRevision(closedLayout.revision)
        }
    }

    suspend fun moveTab(conversationId: Conversation.Id, targetIndex: Int) {
        applyConversationTabLayout(conversationTabLayoutService.move(conversationId, targetIndex))
    }

    suspend fun selectTab(index: Int?) = mutex.withLock {
        val current = mutableTabState.value
        if (index != null && index !in systemTabIndexes) {
            require(index >= 0 && index < current.tabs.size) {
                "Tab index $index out of bounds (0..${current.tabs.size - 1})"
            }
        }
        updateTabs(current.tabs, index)
        log.info("Selected tab: $index")
    }

    internal suspend fun selectOpenConversation(id: Conversation.Id, previous: Conversation.Id?) = mutex.withLock {
        val current = mutableTabState.value
        if (current.currentTab?.conversationId != previous) return@withLock
        val index = current.tabs.indexOfFirst { it.conversationId == id }
        if (index >= 0) updateTabs(current.tabs, index)
    }

    private fun updateTabs(tabs: List<TabViewModel>, selectedIndex: Int?) {
        val openIds = tabs.mapTo(mutableSetOf(), TabViewModel::conversationId)
        val selected = selectedIndex?.takeIf { it >= 0 }?.let { tabs[it].conversationId }
        val recent = mutableTabState.value.recentConversationIds.filter { it in openIds && it != selected }
        mutableTabState.value = AppTabsState(tabs, selectedIndex, listOfNotNull(selected) + recent)
    }

    suspend fun selectTab(tabId: Tab.Id): TabViewModel? {
        val tab = findTabByTabId(tabId)
        if (tab != null) {
            val index = tabState.value.tabs.indexOf(tab)
            selectTab(index)
            return tab
        } else {
            log.warn("Tab not found for ID: ${tabId.value}")
            return null
        }
    }

    fun findTabByTabId(tabId: Tab.Id): TabViewModel? {
        return tabState.value.tabs.find { it.uiState.value.tabId == tabId.value }
    }

    // TabManager implementation

    private suspend fun TabViewModel.toTabInfo(): TabManager.TabInfo {
        val uiState = this.uiState.first()
        return TabManager.TabInfo(
            tabId = Tab.Id(uiState.tabId),
            conversationId = this.conversationId,
            agentIds = requireConversation().connectedAgentIds(),
            projectId = this.projectId,
            isWaitingForResponse = uiState.isWaitingForResponse,
            parentTabId = uiState.parentTabId?.let { Tab.Id(it) }
        )
    }

    override suspend fun switchToTab(tabId: Tab.Id): TabManager.TabInfo? {
        val tab = selectTab(tabId)
        return tab?.toTabInfo()
    }

    override suspend fun sendMessageToTab(
        tabId: Tab.Id,
        message: String,
        instructions: List<Conversation.Message.Instruction>,
    ) {
        val tab = findTabByTabId(tabId)
            ?: throw IllegalArgumentException("Tab not found: ${tabId.value}")
        val targetAgentId = tab.requireConversation().connectedAgentIds().singleOrNull()
            ?: error("Sending to a tab requires exactly one connected agent")
        tab.invokeAgent(message, instructions, targetAgentId)
    }

    override suspend fun listTabs(): List<TabManager.TabInfo> {
        return tabState.value.tabs.map { it.toTabInfo() }
    }

    override suspend fun findTabById(tabId: Tab.Id): TabManager.TabInfo? {
        return findTabByTabId(tabId)?.toTabInfo()
    }

    suspend fun restoreTabs(uiState: UIState, layout: ConversationTabLayout) {
        val savedIndex = uiState.currentTabIndex
        val preferredConversationId = savedIndex?.let(uiState.tabs::getOrNull)?.conversationId
        mutex.withLock {
            val current = mutableTabState.value
            updateTabs(current.tabs, savedIndex?.takeIf { it in systemTabIndexes })
        }
        applyConversationTabLayout(layout, uiState.tabs.associateBy(UIState.Tab::conversationId), preferredConversationId)
    }

    suspend fun applyConversationTabLayout(layout: ConversationTabLayout) {
        applyConversationTabLayout(layout, emptyMap(), null)
    }

    fun snapshotUIState(): UIState = mutableTabState.value.let { state ->
        UIState(
            tabs = state.tabs.map { it.uiState.value },
            currentTabIndex = state.currentTabIndex,
        )
    }

    private suspend fun applyConversationTabLayout(
        layout: ConversationTabLayout,
        savedTabs: Map<Conversation.Id, UIState.Tab>,
        preferredConversationId: Conversation.Id?,
    ) = mutex.withLock {
        latestAppliedTabLayoutRevision?.let { latestRevision ->
            if (layout.revision < latestRevision) {
                log.debug(
                    "Ignoring stale conversation tab layout revision=${layout.revision}; latest=$latestRevision",
                )
                return@withLock
            }
        }

        val current = mutableTabState.value
        val currentSystemTab = current.currentTabIndex?.takeIf { it in systemTabIndexes }
        val selectedConversationId = current.currentTab?.conversationId ?: preferredConversationId
        val existingTabs = current.tabs.associateBy(TabViewModel::conversationId)
        val synchronizedTabs = layout.conversationIds.mapNotNull { conversationId ->
            existingTabs[conversationId] ?: restoreTab(conversationId, savedTabs[conversationId])
        }
        val synchronizedIds = synchronizedTabs.mapTo(mutableSetOf(), TabViewModel::conversationId)
        existingTabs.values.filterNot { it.conversationId in synchronizedIds }.forEach(TabViewModel::cleanup)

        val synchronizedIndex = currentSystemTab ?: selectedConversationId?.let { conversationId ->
            synchronizedTabs.indexOfFirst { it.conversationId == conversationId }.takeIf { it >= 0 }
        }
        updateTabs(synchronizedTabs, synchronizedIndex)
        recordTabLayoutRevision(layout.revision)
        log.info("Applied shared conversation tab layout revision=${layout.revision} tabs=${synchronizedTabs.size}")
    }

    private fun recordTabLayoutRevision(revision: Long) {
        val latest = latestAppliedTabLayoutRevision
        if (latest == null || revision > latest) latestAppliedTabLayoutRevision = revision
    }

    private suspend fun restoreTab(
        conversationId: Conversation.Id,
        savedTab: UIState.Tab?,
    ): TabViewModel? = runCatching {
        val conversation = conversationService.findById(conversationId)
            ?: error("Conversation not found: ${conversationId.value}")
        mergeConversationSnapshots(listOf(conversation))
        val uiState = savedTab?.copy(
            projectId = conversation.projectId,
            conversationId = conversation.id,
        ) ?: newTabUiState(
            conversation = conversation,
            tabId = uuid7(),
            parentTabId = null,
            initiator = ConversationInitiator.User,
        )
        createTabViewModel(conversation, uiState)
    }.onFailure { error ->
        log.warn("Failed to restore shared tab for conversation ${conversationId.value}: ${error.message}")
    }.getOrNull()

    private fun newTabUiState(
        conversation: Conversation,
        tabId: String,
        parentTabId: String?,
        initiator: ConversationInitiator,
    ): UIState.Tab = UIState.Tab(
        projectId = conversation.projectId,
        conversationId = conversation.id,
        activeMessageInstructionIds = settingsService.settingsFlow.value.userProfile.messageInstructionGroups
            .map { group -> group.controls[group.selectedByDefault].data.id }
            .toSet(),
        tabId = tabId,
        parentTabId = parentTabId,
        initiator = initiator,
    )

    private fun createTabViewModel(
        conversation: Conversation,
        initialTabUiState: UIState.Tab,
    ): TabViewModel = TabViewModel(
        conversationId = conversation.id,
        projectId = conversation.projectId,
        currentUserAuthor = currentUserAuthor,
        agentService = agentService,
        conversationRuntimeService = conversationRuntimeService,
        conversationService = conversationService,
        conversationHistoryService = conversationHistoryService,
        projectAgents = sharedAgents(conversation.projectId),
        projectConversations = conversations.map { snapshots ->
            snapshots.values.filter { it.projectId == conversation.projectId }
        }.distinctUntilChanged(),
        settingsService = settingsService,
        parentScope = scope,
        initialTabUiState = initialTabUiState,
        attachmentAcquisitionController = attachmentAcquisitionController,
        artifactTransferService = artifactTransferService,
        tokenStatsService = tokenStatsService,
        messageInputClientPlatform = messageInputClientPlatform,
        turnCompletionNotificationService = turnCompletionNotificationService,
        conversationTitle = { _conversations.value.getValue(conversation.id).effectiveDisplayName(currentTranslation()) },
        messageDeliveryMode = messageDeliveryMode,
    )

    private fun sharedAgents(projectId: Project.Id): StateFlow<List<AgentDefinition>> =
        sharedProjectAgents.getOrPut(projectId) {
            agentService.observeByProject(projectId)
                .retryProjectObservation("agents", projectId)
                .stateIn(
                    scope,
                    SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
                    emptyList(),
                )
        }

    private fun <T> Flow<T>.retryProjectObservation(kind: String, projectId: Project.Id): Flow<T> =
        retryWhen { error, _ ->
            if (error is CancellationException) throw error
            log.warn(error) { "Failed to observe $kind for project ${projectId.value}; retrying" }
            delay(PROJECT_OBSERVATION_RETRY_DELAY_MILLIS)
            true
        }

    private suspend fun TabViewModel.sendInitialMessage(
        message: Conversation.Message,
        agentDefinitionId: AgentDefinition.Id?,
    ) {
        val messageContent = message.content.filterIsInstance<Conversation.Message.ContentItem.UserMessage>()
            .firstOrNull()?.text ?: currentTranslation().text("client.message.initial")
        log.debug("Sending initial message with ${messageContent.length} characters")
        try {
            if (agentDefinitionId == null) {
                sendMessageToSession(messageContent, message.instructions)
            } else {
                invokeAgent(messageContent, message.instructions, agentDefinitionId)
            }
            log.info("Initial message sent successfully")
        } catch (error: Exception) {
            log.warn(error, "Failed to send initial message: ${error.message}")
        }
    }

    private suspend fun TabViewModel.requireConversation(): Conversation =
        conversationService.findById(conversationId)
            ?: error("Conversation not found: ${conversationId.value}")

    private fun Conversation.connectedAgentIds(): Set<AgentDefinition.Id> =
        participants.filterIsInstance<Conversation.Participant.Agent>()
            .mapTo(mutableSetOf(), Conversation.Participant.Agent::agentDefinitionId)

    private fun removeLocalTab(conversationId: Conversation.Id) {
        val current = mutableTabState.value
        val index = current.tabs.indexOfFirst { it.conversationId == conversationId }
        if (index < 0) return
        current.tabs[index].cleanup()
        val updatedTabs = current.tabs.filterIndexed { tabIndex, _ -> tabIndex != index }
        val updatedIndex = when {
            current.currentTabIndex == null || current.currentTabIndex in systemTabIndexes -> current.currentTabIndex
            current.currentTabIndex == index -> (index - 1).takeIf { it >= 0 }
            current.currentTabIndex > index -> current.currentTabIndex - 1
            else -> current.currentTabIndex
        }
        updateTabs(updatedTabs, updatedIndex)
        log.info("Closed tab for conversation ${conversationId.value}")
    }

    fun mergeConversationSnapshots(conversations: Iterable<Conversation>) {
        val updates = conversations.associateBy(Conversation::id)
        if (updates.isEmpty()) return

        _conversations.update { current -> current + updates }
    }

    private fun replaceProjectConversationSnapshots(
        projectId: Project.Id,
        conversations: Iterable<Conversation>,
    ) {
        val replacement = conversations.associateBy(Conversation::id)
        _conversations.update { current ->
            current.filterValues { conversation -> conversation.projectId != projectId } + replacement
        }
    }

    fun focusMessage(
        conversationId: Conversation.Id,
        messageId: Conversation.Message.Id,
    ) {
        mutableTabState.value.tabs.firstOrNull { it.conversationId == conversationId }?.requestMessageFocus(messageId)
    }

    suspend fun renameConversation(
        conversationId: Conversation.Id,
        displayName: String,
    ): Conversation {
        val updatedConversation = conversationService.updateDisplayName(
            conversationId = conversationId,
            displayName = displayName.trim(),
        ) ?: error("Conversation not found: ${conversationId.value}")

        mergeConversationSnapshots(listOf(updatedConversation))
        log.info("Renamed conversation ${conversationId.value} to: ${updatedConversation.displayName}")
        return updatedConversation
    }

    suspend fun cleanup() {
        mutex.withLock {
            mutableTabState.value.tabs.forEach(TabViewModel::cleanup)
            updateTabs(emptyList(), null)
            latestAppliedTabLayoutRevision = null
            _conversations.value = emptyMap()
            _unreadConversationIds.value = emptySet()
        }
    }

    private companion object {
        const val PROJECT_OBSERVATION_RETRY_DELAY_MILLIS = 1_000L
        val systemTabIndexes = setOf(-1, -2, -3)
    }
}

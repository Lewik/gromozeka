package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.gromozeka.client.RemoteConnectionState
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.KeyboardShortcutAction
import com.gromozeka.domain.model.KeyboardShortcutScope
import com.gromozeka.domain.model.Settings
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.presentation.services.OpenAiSiwcSignInService
import com.gromozeka.presentation.services.PttEventHandler
import com.gromozeka.presentation.services.PttState
import com.gromozeka.presentation.services.VoiceInputTarget
import com.gromozeka.presentation.services.VoiceTranscriptionActivity
import com.gromozeka.presentation.services.messageTranslationContextRevisions
import com.gromozeka.presentation.services.translatableText
import com.gromozeka.presentation.ui.ClientPlatform
import com.gromozeka.presentation.ui.GromozekaLoadingIndicator
import com.gromozeka.presentation.ui.GromozekaTheme
import com.gromozeka.presentation.ui.LocalTranslation
import com.gromozeka.presentation.ui.NavigationControlDefaults
import com.gromozeka.presentation.ui.OptionalTooltip
import com.gromozeka.presentation.ui.UiTestTag
import com.gromozeka.presentation.ui.icons.Icon
import com.gromozeka.presentation.ui.icons.Icons
import com.gromozeka.presentation.ui.viewmodel.TabViewModel
import com.gromozeka.remote.protocol.OpenAiSiwcSessionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Clock

@Composable
internal fun SessionScreen(
    viewModel: TabViewModel,
    onSendMessage: () -> Unit,
    activityPresentation: ConversationActivityPresentation,
    conversationSidePanelVisible: Boolean,
    messageSelectionEnabled: Boolean,
    conversationSidePanelContent: @Composable () -> Unit,
    sidePanelResize: ConversationSidePanelResizeState,


    // Services
    coroutineScope: CoroutineScope,
    openAiSiwcSignInService: OpenAiSiwcSignInService,
    aiConfigurationProvider: AiConfigurationProvider,
    pttEventHandler: PttEventHandler,
    pttState: PttState = PttState.IDLE,
    pttStatusMessage: String? = null,
    pttUnavailableReason: String? = null,
    pttTarget: VoiceInputTarget? = null,
    voiceTranscriptions: List<VoiceTranscriptionActivity> = emptyList(),
    threadVoiceState: com.gromozeka.presentation.services.ThreadVoiceControllerState = com.gromozeka.presentation.services.ThreadVoiceControllerState(),
    selectedAudioInputId: com.gromozeka.domain.model.AudioInput.Id = com.gromozeka.domain.model.AudioInput.SystemDefault.id,
    onSelectThreadVoiceAudioInput: (com.gromozeka.domain.model.AudioInput.Id) -> Unit = {},
    onStartThreadVoice: (com.gromozeka.presentation.services.ThreadVoiceTarget) -> Unit = {},
    onStopThreadVoice: () -> Unit = {},
    messageTranslations: Map<Conversation.Message.Id, com.gromozeka.presentation.services.MessageTranslationState> = emptyMap(),
    onRequestMessageTranslation: suspend (
        Conversation.Id,
        Conversation.Thread.Id,
        Conversation.Message,
        AgentDefinition.Id,
        String,
        String,
    ) -> Unit = { _, _, _, _, _, _ -> },
    onMessageTranslationSettingsChange: (com.gromozeka.domain.model.UserDeviceSettings.MessageTranslationSettings) -> Unit = {},
    remoteConnectionState: RemoteConnectionState = RemoteConnectionState(RemoteConnectionState.Status.CONNECTED),

    // Settings - moved to ChatApplication level, but we still need settings for UI
    settings: Settings,
    onInspectRuntime: (RuntimeInspectionSection) -> Unit,


    onInsertCurrentLocation: (() -> Unit)? = null,

    // Dev mode
    isDev: Boolean = false,
    isCompactLayout: Boolean = false,
    clientPlatform: ClientPlatform = ClientPlatform.DESKTOP,
    contentPadding: Dp = 16.dp,
    slotInventory: SlotInventoryState,
    onOpenSlots: () -> Unit,
) {
    val localization = LocalTranslation.current
    val spacing = GromozekaTheme.spacing
    // All data comes from ViewModel
    // Capture one immutable emission: paging callbacks must not re-read a newer State.value.
    val historyContent = viewModel.historyContent.collectAsState().value
    val filteredHistory = historyContent.messages
    val olderHistory by viewModel.olderHistory.collectAsState()
    val newerHistory by viewModel.newerHistory.collectAsState()
    val historyLoading by viewModel.historyLoading.collectAsState()
    val historyActivityRevision by viewModel.historyActivityRevision.collectAsState()
    val historyError by viewModel.historyError.collectAsState()
    val deferredHistory by viewModel.deferredHistoryMessages.collectAsState()
    val conversation by viewModel.conversation.collectAsState()
    val externalChannel by viewModel.externalChannel.collectAsState()
    val toolResultsMap by viewModel.toolResultsMap.collectAsState()
    val isWaitingForResponse by viewModel.isWaitingForResponse.collectAsState()
    val messageDeliveryMode by viewModel.messageDeliveryMode.collectAsState()
    val pendingMessagesCount by viewModel.pendingMessagesCount.collectAsState()
    val pendingMessages by viewModel.pendingMessages.collectAsState()
    val lastUserMessageAt by viewModel.lastUserMessageAt.collectAsState()
    val agents by viewModel.agents.collectAsState()
    val agentMentionCandidates by viewModel.agentMentionCandidates.collectAsState()
    val translationContextRevisions = remember(filteredHistory) {
        messageTranslationContextRevisions(filteredHistory)
    }
    val preferredTranslationAgentId = agentMentionCandidates
        .firstOrNull { it.connected && it.autoRespond }?.agentDefinitionId
        ?: agentMentionCandidates.firstOrNull { it.connected }?.agentDefinitionId
        ?: agentMentionCandidates.firstOrNull { it.autoRespond }?.agentDefinitionId
        ?: agentMentionCandidates.firstOrNull()?.agentDefinitionId
    val aiCatalogSnapshot by aiConfigurationProvider.snapshotFlow.collectAsState()
    val messageSubmissionError by viewModel.messageSubmissionError.collectAsState()
    val isSubmittingMessage by viewModel.isSubmittingMessage.collectAsState()
    val suggestedRepliesOverride by viewModel.suggestedRepliesOverride.collectAsState()
    val suggestedRepliesRegeneratingFor by viewModel.suggestedRepliesRegeneratingFor.collectAsState()
    val uiState by viewModel.uiState.collectAsState()
    val runtimeSnapshot by viewModel.runtimeSnapshot.collectAsState()
    val attachmentReceiver = remember(viewModel) {
        ComposerAttachmentReceiver(viewModel.attachmentAcquisitionController, viewModel::acquireAndUploadAttachments)
    }
    val tokenStats by viewModel.tokenStats.collectAsState()
    val messageFocusRequest by viewModel.messageFocusRequest.collectAsState()
    val userInput = uiState.userInput
    val aiCatalog = aiCatalogSnapshot?.catalog ?: aiConfigurationProvider.catalog
    var openAiSiwcSession by remember(openAiSiwcSignInService) {
        mutableStateOf<OpenAiSiwcSessionResponse?>(null)
    }
    LaunchedEffect(
        openAiSiwcSignInService,
        viewModel.conversationId,
        historyActivityRevision,
        remoteConnectionState.status,
    ) {
        if (remoteConnectionState.status != RemoteConnectionState.Status.CONNECTED) {
            openAiSiwcSession = null
            return@LaunchedEffect
        }
        openAiSiwcSession = try {
            openAiSiwcSignInService.session()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
    val chatGptPlanConfiguredForComposer = isChatGptPlanConfiguredForComposer(
        input = userInput,
        candidates = agentMentionCandidates,
        agents = agents,
        aiCatalog = aiCatalog,
    )
    val showChatGptPlanUsage = openAiSiwcSession.canUseChatGptPlan() && chatGptPlanConfiguredForComposer
    val suggestedReplies = when {
        isWaitingForResponse -> null
        settings.userProfile.suggestedRepliesSettings.mode ==
            UserProfile.SuggestedRepliesSettings.Mode.DISABLED -> null
        else -> latestSuggestedReplies(filteredHistory)?.let { persisted ->
            suggestedRepliesOverride
                ?.takeIf { it.sourceMessageId == persisted.sourceMessageId }
                ?.let { SuggestedReplyOptions(it.sourceMessageId, it.values) }
                ?: persisted
        }
    }
    val voiceError = listOfNotNull(
        pttStatusMessage?.takeIf { pttState == PttState.IDLE && pttTarget?.tabId?.value == uiState.tabId },
        voiceTranscriptions.firstOrNull { it.target.tabId.value == uiState.tabId && it.error != null }?.error?.resolve(localization),
    ).firstOrNull()
    val jsonToShow = viewModel.jsonToShow
    val modelActivity = activityPresentation.modelRequest.takeIf { newerHistory == null }
    val messageEntries = rememberConversationTimeline(
        messages = filteredHistory,
        collapsedContentItems = uiState.collapsedContentItems,
        toolResultsMap = toolResultsMap,
        expandedActivityKeys = uiState.expandedActivityKeys,
        modelRequest = modelActivity,
    )
    var visibleTimelineItems by remember(viewModel.conversationId) {
        mutableStateOf(emptyList<ConversationTimelineItem>())
    }
    val resolvedTranslationSettings = conversation?.currentThread?.let { threadId ->
        settings.userDeviceSettings.messageTranslationSettings.resolve(threadId.value, localization.languageCode)
    }
    val visibleMessageIds = visibleTimelineItems.mapNotNullTo(linkedSetOf(), ConversationTimelineItem::messageId)
    val visibleTranslationRequests = remember(
        conversation,
        filteredHistory,
        visibleMessageIds,
        resolvedTranslationSettings,
        agentMentionCandidates,
        preferredTranslationAgentId,
        translationContextRevisions,
    ) {
        val currentConversation = conversation
        val translation = resolvedTranslationSettings
        if (currentConversation == null || translation?.enabled != true) {
            emptyList()
        } else {
            filteredHistory.mapNotNull { message ->
                if (message.id !in visibleMessageIds || message.translatableText().isBlank()) return@mapNotNull null
                val agentId = (message.author as? Conversation.Message.Author.Agent)
                    ?.agentDefinitionId
                    ?.takeIf { candidate -> agentMentionCandidates.any { it.agentDefinitionId == candidate } }
                    ?: preferredTranslationAgentId
                    ?: return@mapNotNull null
                val revision = translationContextRevisions[message.id] ?: return@mapNotNull null
                VisibleMessageTranslationRequest(
                    conversationId = currentConversation.id,
                    threadId = currentConversation.currentThread,
                    message = message,
                    agentDefinitionId = agentId,
                    targetLanguage = translation.targetLanguage,
                    contextRevision = revision,
                )
            }
        }
    }
    VisibleMessageTranslationEffects(visibleTranslationRequests, onRequestMessageTranslation)
    val runtimeStrings = LocalTranslation.current.runtime
    val editLastMessageShortcut = remember(settings.userProfile.keyboardShortcuts) {
        settings.userProfile.keyboardShortcuts
            .binding(KeyboardShortcutAction.EDIT_LAST_USER_MESSAGE)
            .takeIf { it.enabled && it.scope == KeyboardShortcutScope.FOCUSED }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .testTag(UiTestTag.SessionScreen.value)
    ) {
        // Main chat content
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            val availableWidth = maxWidth
            val density = androidx.compose.ui.platform.LocalDensity.current
            val narrow = isCompactLayout || maxWidth < 600.dp
            val resizable = !narrow && (clientPlatform == ClientPlatform.DESKTOP || clientPlatform == ClientPlatform.WEB_DESKTOP)
            val rightWidth = sidePanelResize.width(availableWidth)
            val inspectRuntimeOverview = { onInspectRuntime(RuntimeInspectionSection.OVERVIEW) }
            val lampContent: @Composable () -> Unit = {
                OptionalTooltip(activityPresentation.tooltip) {
                    Box(Modifier.size(NavigationControlDefaults.size).testTag("composer-state-indicator")
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                            enabled = modelActivity == null,
                            role = Role.Button, onClickLabel = localization.text("chat.activity.details"),
                            onClick = inspectRuntimeOverview), contentAlignment = Alignment.Center) {
                        if (modelActivity == null) ConversationIndicator(activityPresentation.indicator, ConversationIndicatorDrawing.FULL, activityPresentation.tooltip)
                    }
                }
            }
            val controlsContent: @Composable () -> Unit = {
                ConversationExecutionControls(
                    activityPresentation.indicator.activity == ConversationActivity.PAUSED || activityPresentation.indicator.activity == ConversationActivity.PAUSING,
                    activityPresentation.indicator.activity == ConversationActivity.STOPPING, activityPresentation.canControl,
                    viewModel::pauseExecution, viewModel::resumeExecution, viewModel::stopExecution)
            }
            val chatContent: @Composable () -> Unit = {
                val timestampNow = produceState(Clock.System.now()) {
                    while (true) {
                        delay(15_000)
                        value = Clock.System.now()
                    }
                }
                Column(modifier = Modifier.fillMaxSize()) {

                    Column(
                        Modifier.weight(1f).fillMaxWidth().padding(horizontal = contentPadding),
                    ) {

                        Spacer(modifier = Modifier.height(spacing.panelPadding))

                        if (historyLoading) {
                            Box(Modifier.fillMaxWidth().testTag("history-loading"), contentAlignment = Alignment.Center) {
                                GromozekaLoadingIndicator(Modifier.size(24.dp))
                            }
                        }
                        if (historyError != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(historyError.orEmpty(), modifier = Modifier.weight(1f))
                                TextButton(onClick = viewModel::retryHistory) { Text(localization.text("chat.error.retry")) }
                            }
                        }
                        key(viewModel.conversationId) {
                            FollowLatestLazyColumn(
                                items = messageEntries,
                                hasOlderItems = olderHistory != null,
                                hasNewerItems = newerHistory != null,
                                isLoadingHistory = historyLoading,
                                paginationKey = historyContent.firstLoadedMessageId to historyContent.lastLoadedMessageId,
                                onLoadOlder = { historyContent.firstLoadedMessageId?.let { viewModel.loadOlderHistory(it) } },
                                onLoadNewer = { historyContent.lastLoadedMessageId?.let { viewModel.loadNewerHistory(it) } },
                                onLoadLatest = viewModel::loadLatestHistory,
                                onVisibleItemChanged = { item -> item?.messageId?.let(viewModel::rememberHistoryAnchor) },
                                onVisibleItemsChanged = { visibleTimelineItems = it },
                                itemKey = ConversationTimelineItem::key,
                                unreadKey = ConversationTimelineItem::messageId,
                                contentRevision = messageEntries,
                                unreadRevision = historyActivityRevision,
                                unreadLabel = { count ->
                                    if (count > 0) {
                                        localization.plural("chat.history.unreadMessages", count.toLong())
                                    } else {
                                        runtimeStrings.newActivityLabel
                                    }
                                },
                                focusKey = messageFocusRequest?.value,
                                focusItemKey = { it.messageId?.value },
                                onFocusConsumed = {
                                    messageFocusRequest?.let(viewModel::consumeMessageFocus)
                                },
                                modifier = Modifier.weight(1f),
                            ) { timelineItem, pauseFollowingLatest ->
                                ConversationTimelineItemContent(timelineItem, inspectRuntimeOverview) { entry ->
                                    if ((entry.isFirstInMessage || entry.segment is MessageSegment.Activity) && viewModel.hasDeferredHistoryContent(entry.message, deferredHistory)) {
                                        TextButton(
                                            onClick = { pauseFollowingLatest(); viewModel.loadHistoryDetails(entry.message.id) },
                                            modifier = Modifier.testTag("history-details:${entry.message.id.value}"),
                                        ) { Text(localization.text("chat.history.loadFull")) }
                                    }
                                    MessageItem(
                                        entry = entry,
                                        workspaceRootPath = null,
                                        isCompactLayout = isCompactLayout,
                                        translationSettings = resolvedTranslationSettings,
                                        translationState = messageTranslations[entry.message.id],
                                        messageSelectionEnabled = messageSelectionEnabled,
                                        isSelected = messageSelectionEnabled && entry.message.id in uiState.selectedMessageIds,
                                        onToggleSelection = { messageId, isShiftPressed ->
                                            viewModel.toggleMessageSelectionRange(messageId, isShiftPressed)
                                        },
                                        onToggleContentItemCollapse = { messageId, contentItemIndex ->
                                            viewModel.toggleContentItemCollapse(messageId, contentItemIndex)
                                        },
                                        onManualContentResize = pauseFollowingLatest,
                                        onModelRequestClick = inspectRuntimeOverview,
                                        expandedActivityKeys = uiState.expandedActivityKeys,
                                        onToggleActivityExpansion = viewModel::toggleActivityExpansion,
                                        timestampNow = { timestampNow.value },
                                        onResumeChatGptPlanUsage = if (openAiSiwcSession?.usageLimitPaused == true) {
                                            {
                                                openAiSiwcSession = openAiSiwcSignInService.resumePlanUsage()
                                            }
                                        } else {
                                            null
                                        },
                                        loadArtifactContent = viewModel::loadArtifactContent,
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(spacing.panelPadding))

                        // Dev buttons only
                        if (isDev && externalChannel == null) {
                            Spacer(modifier = Modifier.height(spacing.panelPadding))
                            DevButtons(
                                onSendMessage = { message -> viewModel.sendMessageToSession(message) },
                                coroutineScope = coroutineScope,
                            )
                        }
                    }
                }
            }
            val composerContent: @Composable () -> Unit = {
                DisableSelection {
                    Column(Modifier.fillMaxWidth()) {
                        if (remoteConnectionState.status != RemoteConnectionState.Status.CONNECTED) {
                            com.gromozeka.presentation.ui.RemoteConnectionStatus(remoteConnectionState,
                                Modifier.padding(horizontal = spacing.panelPadding, vertical = 2.dp))
                        }
                        if (!voiceError.isNullOrBlank()) {
                            OptionalTooltip(voiceError) {
                                Text(voiceError, Modifier.padding(horizontal = spacing.panelPadding, vertical = 2.dp),
                                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (externalChannel == null) {
                            conversation?.let { currentConversation ->
                                MessageTranslationControl(
                                    settings = settings.userDeviceSettings.messageTranslationSettings,
                                    threadId = currentConversation.currentThread.value,
                                    interfaceLanguage = localization.languageCode,
                                    onChange = onMessageTranslationSettingsChange,
                                )
                            }
                            ThreadVoiceComposerControl(
                                conversation = conversation,
                                conversationTitle = viewModel.conversationDisplayName,
                                candidates = agentMentionCandidates,
                                state = threadVoiceState,
                                selectedAudioInputId = selectedAudioInputId,
                                onSelectAudioInput = onSelectThreadVoiceAudioInput,
                                onStart = onStartThreadVoice,
                                onStop = onStopThreadVoice,
                            )
                            if (showChatGptPlanUsage) {
                                ChatGptPlanUsageIndicator(
                                    Modifier.padding(horizontal = spacing.panelPadding),
                                )
                            }
                            // The ViewModel claims the composer draft atomically before asynchronous submission.
                            MessageInput(
                                leadingContent = lampContent,
                                beforeActionsContent = controlsContent,
                                messageDeliveryMode = messageDeliveryMode,
                                userInput = userInput,
                                onUserInputChange = { viewModel.updateUserInput(it) },
                                isWaitingForResponse = isWaitingForResponse,
                                pendingMessagesCount = pendingMessagesCount,
                                agentMentionCandidates = agentMentionCandidates,
                                messageSubmissionError = messageSubmissionError?.resolve(localization),
                                suggestedReplies = suggestedReplies,
                                suggestedRepliesRegenerating = suggestedRepliesRegeneratingFor != null,
                                onRegenerateSuggestedReplies = viewModel::regenerateSuggestedReplies,
                                onSendMessage = onSendMessage,
                                isSubmittingMessage = isSubmittingMessage,
                                coroutineScope = coroutineScope,
                                pttEventHandler = pttEventHandler,
                                pttState = pttState,
                                voiceAutoSend = uiState.voiceAutoSend ?: settings.userDeviceSettings.voiceInputSettings.autoSend,
                                onVoiceAutoSendChange = viewModel::setVoiceAutoSend,
                                pttUnavailableReason = pttUnavailableReason,
                                showPttButton = settings.userProfile.speechSettings.speechToText.enabled,
                                clientPlatform = clientPlatform,
                                instructionGroups = viewModel.messageInstructionGroups,
                                activeInstructionIds = uiState.activeMessageInstructionIds,
                                onSelectInstruction = viewModel::selectMessageInstruction,
                                composerArtifacts = uiState.composerArtifacts,
                                artifactUploadInProgress = uiState.composerArtifactUploadInProgress,
                                artifactError = uiState.composerArtifactError?.resolve(localization),
                                attachmentReceiver = attachmentReceiver,
                                canPickAttachments = viewModel.attachmentCapabilities.filePicker,
                                canCaptureScreenshot = viewModel.attachmentCapabilities.screenshot,
                                onPickAttachments = viewModel::pickAttachments,
                                onCaptureScreenshot = viewModel::captureScreenshot,
                                onRemoveArtifact = viewModel::removeComposerArtifact,
                                onInsertCurrentLocation = onInsertCurrentLocation,
                                editLastMessageShortcut = editLastMessageShortcut,
                                enterKeyAction = settings.userProfile.keyboardShortcuts.enterKeyAction,
                                onEditLastUserMessage = viewModel::startEditLatestUserMessage,
                            )
                        } else {
                            ComposerPanel {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    lampContent()
                                    Spacer(Modifier.weight(1f))
                                    controlsContent()
                                }
                            }
                        }
                    }
                }
            }
            ConversationWorkspaceLayout(
                summaryWidth = rightWidth,
                showSidePanel = conversationSidePanelVisible,
                narrow = narrow,
                modifier = Modifier.fillMaxSize(),
                onResize = if (resizable) { delta -> sidePanelResize.dragBy(availableWidth, with(density) { delta.toDp() }) } else null,
                onResetWidth = if (resizable) sidePanelResize::reset else null,
                chat = chatContent,
                sidePanel = conversationSidePanelContent,
                composer = composerContent,
                summary = {
                    ConversationFooterSummary(runtimeSnapshot, pendingMessages, tokenStats, lastUserMessageAt,
                        messageCount = filteredHistory.size, hasMoreMessages = olderHistory != null || newerHistory != null,
                        conversationId = viewModel.conversationId, slotLoad = slotInventory.load, onOpenSlots = onOpenSlots,
                        onInspect = onInspectRuntime)
                },
            )
        }

        // JSON Dialog at top level to avoid hierarchy issues
        jsonToShow?.let { json ->
            JsonDialog(
                json = json,
                onDismiss = { viewModel.jsonToShow = null }
            )
        }

        // Edit message dialog at top level to avoid hierarchy issues
        if (uiState.editingMessageId != null) {
            EditMessageDialog(
                messageText = uiState.editingMessageText,
                onTextChange = { viewModel.updateEditingMessageText(it) },
                onConfirm = {
                    coroutineScope.launch {
                        viewModel.confirmEditMessage()
                    }
                },
                onDismiss = {
                    viewModel.cancelEditMessage()
                }
            )
        }

    }
}

internal data class VisibleMessageTranslationRequest(
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val message: Conversation.Message,
    val agentDefinitionId: AgentDefinition.Id,
    val targetLanguage: String,
    val contextRevision: String,
)

@Composable
internal fun VisibleMessageTranslationEffects(
    requests: List<VisibleMessageTranslationRequest>,
    present: suspend (
        Conversation.Id,
        Conversation.Thread.Id,
        Conversation.Message,
        AgentDefinition.Id,
        String,
        String,
    ) -> Unit,
) {
    requests.forEach { request ->
        key(request.message.id) {
            LaunchedEffect(request) {
                present(
                    request.conversationId,
                    request.threadId,
                    request.message,
                    request.agentDefinitionId,
                    request.targetLanguage,
                    request.contextRevision,
                )
            }
        }
    }
}

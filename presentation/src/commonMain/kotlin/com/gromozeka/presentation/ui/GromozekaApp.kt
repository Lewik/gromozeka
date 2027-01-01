package com.gromozeka.presentation.ui

import com.gromozeka.presentation.ui.session.sidePanelResizeHandleWidth

import com.gromozeka.presentation.ui.session.SidePanelResizeHandle

import com.gromozeka.presentation.ui.session.ConversationSidePanelResizeState

import androidx.compose.foundation.layout.offset

import com.gromozeka.presentation.ui.session.SidePanelToggle

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.gromozeka.client.RemoteConnectionState
import com.gromozeka.device.telemetry.DeviceLocationResult
import com.gromozeka.device.telemetry.DeviceLocationSnapshot
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AppMode
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationInitiator
import com.gromozeka.domain.model.KeyboardShortcutAction
import com.gromozeka.domain.model.KeyboardShortcutKey
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.QuickTextAction
import com.gromozeka.domain.model.Settings
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.presentation.AppComponents
import com.gromozeka.presentation.services.MessageTranslationController
import com.gromozeka.presentation.services.PttState
import com.gromozeka.presentation.services.LiveVoiceController
import com.gromozeka.presentation.services.LiveVoiceMedia
import com.gromozeka.presentation.services.ThreadVoiceController
import com.gromozeka.presentation.services.ThreadVoicePhase
import com.gromozeka.presentation.services.UiFeedbackEvent
import com.gromozeka.presentation.services.UnifiedGestureDetector
import com.gromozeka.presentation.services.translation.data.Translation
import com.gromozeka.presentation.ui.agents.AgentConstructorScreen
import com.gromozeka.presentation.ui.notifications.UserNotificationsDialog
import com.gromozeka.presentation.ui.notifications.UserNotificationsState
import com.gromozeka.presentation.ui.session.ConversationParticipantsPanel
import com.gromozeka.presentation.ui.session.ConversationCornerControlRail
import com.gromozeka.presentation.ui.session.ConversationCornerControlSide
import com.gromozeka.presentation.ui.session.ConversationCornerTabArm
import com.gromozeka.presentation.ui.session.conversationCornerControlsEnabled
import com.gromozeka.presentation.ui.session.ConversationPinsPanel
import com.gromozeka.presentation.ui.session.ConversationPinsPanelState
import com.gromozeka.presentation.ui.session.ConversationRuntimePanel
import com.gromozeka.presentation.ui.session.ConversationPanelFrame
import com.gromozeka.presentation.ui.session.MessageTranslationControl
import com.gromozeka.presentation.ui.session.ThreadVoiceControl
import com.gromozeka.presentation.ui.session.ThreadVoiceGlobalIndicator
import com.gromozeka.presentation.ui.session.ConversationSidePanel
import com.gromozeka.presentation.ui.session.ConversationSidePanelState
import com.gromozeka.presentation.ui.session.ConversationSidePanelTab
import com.gromozeka.presentation.ui.session.ConversationSidePanelTab.Section as SidebarSection
import com.gromozeka.presentation.ui.session.ConversationThreadPanel
import com.gromozeka.presentation.ui.session.ConversationVisualPanel
import com.gromozeka.presentation.ui.session.RuntimeAgentTabSelection
import com.gromozeka.presentation.ui.session.RuntimeInspectionRequest
import com.gromozeka.presentation.ui.session.RuntimeInspectionSection
import com.gromozeka.presentation.ui.session.RuntimePanelView
import com.gromozeka.presentation.ui.session.SessionScreen
import com.gromozeka.presentation.ui.session.SlotInventoryPanel
import com.gromozeka.presentation.ui.session.SlotInventoryState
import com.gromozeka.presentation.ui.session.VisualContent
import com.gromozeka.presentation.ui.session.VisualPanelState
import com.gromozeka.presentation.ui.session.recordingControl
import com.gromozeka.presentation.ui.session.rememberConversationActivityPresentation
import com.gromozeka.presentation.ui.session.rememberThreadVoiceAgentSelection
import com.gromozeka.presentation.ui.viewmodel.TabViewModel
import com.gromozeka.shared.uuid.uuid7
import klog.KLoggers
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@Composable
fun GromozekaApp(
    appComponents: AppComponents,
    skipLoadingScreen: Boolean = false,
    forceCompactLayout: Boolean = false,
    clientPlatform: ClientPlatform = ClientPlatform.DESKTOP,
    liveVoiceMediaFactory: (() -> LiveVoiceMedia)? = null,
) {
    val currentTheme by appComponents.themeService.currentTheme.collectAsState()
    GromozekaTheme(
        currentTheme = currentTheme,
        density = if (clientPlatform.showSoftwareKeyboardControls) UiDensity.TOUCH else UiDensity.COMPACT,
    ) {
        val currentTranslation by appComponents.translationService.currentTranslation.collectAsState()
        TranslationProvider(currentTranslation) {
            GromozekaAppContent(
                appComponents = appComponents,
                skipLoadingScreen = skipLoadingScreen,
                forceCompactLayout = forceCompactLayout,
                clientPlatform = clientPlatform,
                liveVoiceMediaFactory = liveVoiceMediaFactory,
            )
        }
    }
}

@Composable
fun GromozekaAppContent(
    appComponents: AppComponents,
    skipLoadingScreen: Boolean = false,
    forceCompactLayout: Boolean = false,
    clientPlatform: ClientPlatform = ClientPlatform.DESKTOP,
    liveVoiceMediaFactory: (() -> LiveVoiceMedia)? = null,
) {
    val localization = LocalTranslation.current
    val log = KLoggers.logger("ChatWindow")
    val coroutineScope = rememberCoroutineScope()
    val liveVoiceController = remember(appComponents, liveVoiceMediaFactory, coroutineScope) {
        liveVoiceMediaFactory?.let { LiveVoiceController(appComponents.liveVoiceService, it, coroutineScope) }
    }
    androidx.compose.runtime.DisposableEffect(liveVoiceController) {
        onDispose { liveVoiceController?.shutdown() }
    }
    val liveVoiceState = liveVoiceController?.state?.collectAsState()?.value
    val liveVoiceConfigured = if (liveVoiceController != null) {
        appComponents.aiConfigurationService.snapshotFlow.collectAsState().value?.availableRuntimeSelectionFor(
            com.gromozeka.domain.model.ai.AiRuntimeAssignment.Purpose.LIVE_VOICE,
        ) != null
    } else false
    val threadVoiceController = remember(appComponents, coroutineScope) {
        ThreadVoiceController(
            appComponents.threadVoiceService,
            appComponents.pcmAudioStreamer,
            coroutineScope,
        ) { appComponents.ttsQueueService.isPlaying.value }
    }
    val messageTranslationController = key(appComponents.textTranslationService, appComponents.authenticatedUser.id) {
        val translationScope = rememberCoroutineScope()
        remember {
            MessageTranslationController(
                appComponents.textTranslationService,
                appComponents.authenticatedUser.id,
                translationScope,
            )
        }
    }
    val messageTranslations by messageTranslationController.state.collectAsState()
    LaunchedEffect(threadVoiceController) { threadVoiceController.observeAvailability() }
    androidx.compose.runtime.DisposableEffect(threadVoiceController) {
        onDispose { threadVoiceController.shutdown() }
    }
    val threadVoiceState by threadVoiceController.state.collectAsState()
    val launchThreadVoiceAction: (suspend () -> Unit) -> Unit = { action ->
        coroutineScope.launch {
            try {
                action()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // The controller exposes the user-facing failure; retain diagnostics for developers too.
                log.warn(error) { "Thread Voice action failed: ${error.message}" }
            }
        }
    }
    val threadVoiceRecording = threadVoiceState.recordingControl {
        launchThreadVoiceAction { threadVoiceController.stop() }
    }
    val hapticFeedback = LocalHapticFeedback.current

    var recordingShortcut by remember { mutableStateOf(false) }
    var initialized by remember { mutableStateOf(false) }
    var isLoadingComplete by remember(skipLoadingScreen) { mutableStateOf(skipLoadingScreen) }
    val sidePanels = remember(appComponents) { ConversationSidePanelState() }
    val sidePanelResize = remember { ConversationSidePanelResizeState() }
    val notificationState = remember(appComponents) { UserNotificationsState(appComponents.authenticatedUser.id) }
    LaunchedEffect(appComponents, notificationState.observationRetry) {
        notificationState.observe(appComponents.userNotificationService, appComponents.userNotificationSink)
    }
    UserNotificationsDialog(notificationState, appComponents.userNotificationService) { id ->
        val conversation = appComponents.conversationService.findById(id)
            ?: error("Notification conversation is not available")
        appComponents.appViewModel.createTab(projectId = conversation.projectId, conversationId = id, setAsCurrent = true)
    }
    val pinsPanelState = remember(appComponents) { ConversationPinsPanelState() }
    val slotInventory = remember(appComponents.slotService) { SlotInventoryState() }
    LaunchedEffect(appComponents.slotService, slotInventory.observationAttempt) {
        slotInventory.observe(appComponents.slotService)
    }
    var pinSourceLoads by remember(appComponents) { mutableStateOf(emptySet<Conversation.Id>()) }
    val runtimeAgentTabSelection = remember(appComponents) { RuntimeAgentTabSelection() }
    val visualPanelState = remember(appComponents) { VisualPanelState() }
    LaunchedEffect(appComponents.clientPresentationService) {
        appComponents.clientPresentationService.directives.collect { directive ->
            if (directive is com.gromozeka.remote.protocol.HighlightVisualDirective) {
                visualPanelState.applyHighlight(directive.command)
            }
        }
    }
    var runtimeInspectionRequest by remember { mutableStateOf<RuntimeInspectionRequest?>(null) }
    var refreshTrigger by remember { mutableStateOf(0) }
    var hoveredTabIndex by remember { mutableStateOf(-1) }
    var utilityTabsVisible by remember { mutableStateOf(true) }
    var projectArea by remember { mutableStateOf(ProjectArea.CONVERSATIONS) }
    var workspaceManagerProjectId by remember { mutableStateOf<Project.Id?>(null) }

    val currentSettings by appComponents.settingsService.settingsFlow.collectAsState()
    val remoteClientSettings by appComponents.remoteClientSettingsService.settingsFlow.collectAsState()
    val remoteConnectionState by appComponents.remoteConnectionState.collectAsState()
    val appTabsState by appComponents.appViewModel.tabState.collectAsState()
    val tabs = appTabsState.tabs
    val currentTabIndex = appTabsState.currentTabIndex
    val currentTab = appTabsState.currentTab
    val pinnedOperator = remoteClientSettings.pinnedOperatorConversationId
    val currentConversation = if (liveVoiceConfigured) currentTab?.conversation?.collectAsState(initial = null)?.value else null
    val operatorId = com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults.operatorAgentId
    val liveVoiceTarget = currentConversation?.takeIf {
        it.externalChannel == null && (pinnedOperator == null || pinnedOperator == it.id) &&
            Conversation.Participant.Agent(operatorId) in it.participants
    }
    var openingOperator by remember { mutableStateOf(false) }
    var operatorOpenError by remember { mutableStateOf<String?>(null) }
    val openOperator: (() -> Unit)? = if (liveVoiceConfigured && (pinnedOperator != null || currentTab != null)) {
        {
            if (!openingOperator) {
                openingOperator = true
                operatorOpenError = null
                coroutineScope.launch {
                    try {
                        val saved = liveVoiceState?.conversationId ?: pinnedOperator
                        val target = if (saved != null) {
                            requireNotNull(appComponents.conversationService.findById(saved)) { "The pinned Operator conversation is unavailable" }
                        } else {
                            val project = requireNotNull(currentTab).projectId
                            val operator = requireNotNull(appComponents.agentService.findById(operatorId)) { "The Operator agent is unavailable" }
                            appComponents.conversationService.create(
                                projectId = project,
                                participants = setOf(
                                    Conversation.Participant.User(appComponents.authenticatedUser.id),
                                    Conversation.Participant.Agent(operator.id),
                                ),
                                displayName = operator.name,
                            )
                        }
                        val settings = appComponents.remoteClientSettingsService
                        if (pinnedOperator != target.id) settings.saveSettings(settings.settingsFlow.value.copy(pinnedOperatorConversationId = target.id))
                        appComponents.appViewModel.createTab(projectId = target.projectId, conversationId = target.id,
                            setAsCurrent = true, initiator = ConversationInitiator.User)
                        if (pinnedOperator != target.id) appComponents.appViewModel.moveTab(target.id, 0)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        operatorOpenError = error.message ?: "Could not open Operator"
                    } finally {
                        openingOperator = false
                    }
                }
            }
        }
    } else null
    val latestCurrentTab = rememberUpdatedState(currentTab)
    val conversations by appComponents.appViewModel.conversations.collectAsState()
    val unreadConversationIds by appComponents.appViewModel.unreadConversationIds.collectAsState()
    LaunchedEffect(currentTab?.conversationId, appComponents.visualService) {
        val conversationId = currentTab?.conversationId ?: return@LaunchedEffect
        try {
            appComponents.visualService.observe(conversationId).collect { snapshots ->
                visualPanelState.accept(conversationId, snapshots)
                sidePanels.acceptVisuals(conversationId, snapshots.mapTo(mutableSetOf()) { it.id })
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { visualPanelState.loadError = error.message ?: localization.text("visuals.loadFailed") }
    }
    val pttState by appComponents.pttService.state.collectAsState()
    val pttTarget by appComponents.pttService.target.collectAsState()
    val voiceTranscriptions by appComponents.voiceInputDelivery.transcriptions.collectAsState()
    val conversationActivities = tabs.associate { tab ->
        tab.conversationId to key(tab.conversationId) {
            rememberConversationActivityPresentation(tab, tab.conversationId in unreadConversationIds,
                remoteConnectionState.status == RemoteConnectionState.Status.CONNECTED,
                appComponents.aiRequestActivityService, voiceTranscriptions)
        }
    }
    val pttStatusMessage by appComponents.pttService.statusMessage.collectAsState()
    val pttUnavailableReason by appComponents.pttService.unavailableReason.collectAsState()
    val keyboardPttController = remember {
        UnifiedGestureDetector(appComponents.pttEventRouter, coroutineScope)
    }
    val windowInfo = LocalWindowInfo.current
    val isWindowFocused = windowInfo.isWindowFocused
    val desktopFocusRequester = remember(clientPlatform) {
        if (clientPlatform == ClientPlatform.DESKTOP) FocusRequester() else null
    }
    var contentHasFocus by remember { mutableStateOf(false) }
    val reportsComposeWindowFocus =
        clientPlatform != ClientPlatform.WEB_DESKTOP &&
            clientPlatform != ClientPlatform.WEB_TOUCH

    LaunchedEffect(Unit) {
        initialized = true
    }

    LaunchedEffect(appComponents.uiFeedbackController) {
        appComponents.uiFeedbackController.events.collect { event ->
            when (event) {
                UiFeedbackEvent.ERROR -> {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.Reject)
                    delay(ERROR_HAPTIC_GAP_MILLIS)
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.Reject)
                }
            }
        }
    }

    LaunchedEffect(isWindowFocused, reportsComposeWindowFocus, desktopFocusRequester) {
        if (isWindowFocused && !contentHasFocus) desktopFocusRequester?.requestFocus()
        appComponents.appViewModel.reportWindowFocus(isWindowFocused)
        appComponents.turnCompletionNotificationService.reportWindowFocus(isWindowFocused)
        if (reportsComposeWindowFocus && isWindowFocused) {
            appComponents.clientPresentationService.reportWindowFocused()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            coroutineScope.launch {
                appComponents.appViewModel.cleanup()
            }
        }
    }

    val createSession: (Project.Id, AgentDefinition?, String?) -> Unit = { projectId, agent, initialText ->
        coroutineScope.launch {
            runCatching {
                val initialMessage = initialText?.let { text ->
                    Conversation.Message(
                        id = Conversation.Message.Id(uuid7()),
                        conversationId = Conversation.Id(""),
                        role = Conversation.Message.Role.USER,
                        content = listOf(Conversation.Message.ContentItem.UserMessage(text)),
                        createdAt = Clock.System.now(),
                        instructions = listOf(Conversation.Message.Instruction.Source.User),
                    )
                }
                val tabIndex = appComponents.appViewModel.createTab(
                    projectId = projectId,
                    agent = agent,
                    initialMessage = initialMessage,
                    initiator = ConversationInitiator.User,
                )
                appComponents.appViewModel.selectTab(tabIndex)
            }.onFailure { it.printStackTrace() }
        }
    }

    val createNewSessionForProject: (Project) -> Unit = { project ->
        createSession(project.id, null, null)
    }

    val createNewSessionInCurrentProject: () -> Unit = {
        val tab = latestCurrentTab.value
        if (tab == null) {
            log.warn { "Cannot create a session without an explicitly selected project" }
        } else {
            createSession(tab.projectId, null, null)
        }
    }

    val createNewSessionWithMessage: (String) -> Unit = { initialMessage ->
        val tab = latestCurrentTab.value
        if (tab == null) {
            log.warn { "Cannot create a session without an explicitly selected project" }
        } else {
            createSession(tab.projectId, null, initialMessage)
        }
    }

    val onSettingsChange: (Settings) -> Unit = { newSettings ->
        appComponents.settingsService.saveSettings(newSettings)
    }
    val onRemoteClientSettingsChange: (com.gromozeka.client.RemoteClientSettings) -> Unit = { settings ->
        coroutineScope.launch { appComponents.remoteClientSettingsService.saveSettings(settings) }
    }
    val currentUiSettings = currentSettings.userDeviceSettings.uiSettings
    val windowShortcuts = LocalDesktopWindowShortcuts.current
    val desktopShortcuts = remember(appComponents, clientPlatform, windowShortcuts) {
        if (clientPlatform == ClientPlatform.DESKTOP) {
            windowShortcuts ?: DesktopWindowShortcuts(desktopConversationTabModifier)
        } else null
    }
    val tabSwitcher = desktopShortcuts?.tabSwitcher
    val embeddedSwitcherPreview = if (windowShortcuts == null) {
        desktopShortcuts?.let { it::onTabSwitcherPreviewKey }
    } else null
    var confirmingTabSwitch by remember(tabSwitcher) { mutableStateOf(false) }
    val tabSwitcherEnabled = initialized && isLoadingComplete && !recordingShortcut && pttState == PttState.IDLE
    val shortcuts = currentSettings.userProfile.keyboardShortcuts
    val reservedTabChords = remember(tabSwitcher, shortcuts) {
        if (tabSwitcher == null) emptySet() else shortcuts.normalized().bindings
            .filter { it.enabled && it.key == KeyboardShortcutKey.TAB }
            .mapTo(mutableSetOf()) { it.modifiers }
    }
    val selectConversation: (Conversation.Id, Conversation.Id?) -> Unit = { id, previous ->
        confirmingTabSwitch = true
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                appComponents.appViewModel.selectOpenConversation(id, previous)
            } finally {
                confirmingTabSwitch = false
            }
        }
    }
    val tabSwitcherKeyHandler by rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
        tabSwitcher?.handleKey(
            event.key, event.type, event.keyboardShortcutModifiers(), appComponents.appViewModel.tabState.value,
            tabSwitcherEnabled && !confirmingTabSwitch && windowInfo.isWindowFocused, reservedTabChords,
            select = selectConversation,
        ) == true
    }
    val focusedShortcuts = rememberFocusedKeyboardShortcuts(
        settings = shortcuts,
        globalShortcutsAreLocal = clientPlatform.isBrowser,
        enabled = !recordingShortcut,
        pttGestureDetector = keyboardPttController,
        onActivate = { action ->
            when (action) {
                KeyboardShortcutAction.FIX_CLIPBOARD_TEXT -> coroutineScope.launch {
                    appComponents.quickTextActionRunner.run(QuickTextAction.FIX_TEXT_ID)
                }
                KeyboardShortcutAction.TRANSLATE_CLIPBOARD_TEXT -> coroutineScope.launch {
                    appComponents.quickTextActionRunner.run(QuickTextAction.TRANSLATE_INTERFACE_LANGUAGE_ID)
                }
                KeyboardShortcutAction.NEW_CONVERSATION -> createNewSessionInCurrentProject()
                else -> Unit
            }
        },
    )
    val currentFocusedShortcuts by rememberUpdatedState(focusedShortcuts)
    DisposableEffect(desktopShortcuts) {
        desktopShortcuts?.attach(
            focused = { currentFocusedShortcuts },
            switcher = { event -> tabSwitcherKeyHandler(event) },
            reportUserInteraction = appComponents.clientPresentationService::reportUserInteraction,
        )
        onDispose { desktopShortcuts?.detach() }
    }
    LaunchedEffect(desktopShortcuts, isWindowFocused, tabSwitcherEnabled, reservedTabChords) {
        if (!isWindowFocused) desktopShortcuts?.reset() else tabSwitcher?.cancel()
    }
    LaunchedEffect(tabSwitcher, appTabsState) {
        if (tabSwitcher?.selection(appTabsState) == null) tabSwitcher?.cancel()
    }
    val tabSwitcherSelection = if (tabSwitcherEnabled && isWindowFocused) tabSwitcher?.selection(appTabsState) else null
    fun submitConversationDraft(tab: TabViewModel) {
        // A key press or accessibility action can reach the composer from the previous frame.
        if (!confirmingTabSwitch && tabSwitcher?.isOpen != true &&
            appComponents.appViewModel.tabState.value.currentTab === tab
        ) {
            tab.submitUserInputToSession()
        }
    }
    val platformDensity = LocalDensity.current
    val effectiveUiScale = currentUiSettings.uiScale.coerceIn(0.5f, 3.0f)

    CompositionLocalProvider(
        LocalDensity provides Density(
            density = platformDensity.density * effectiveUiScale,
            fontScale = platformDensity.fontScale * currentUiSettings.fontScale,
        ),
        LocalPttGestureDetector provides keyboardPttController,
        LocalConversationTabSwitcher provides tabSwitcher,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .then(desktopShortcuts?.let { desktop ->
                    Modifier.onPreviewKeyEvent { event ->
                        embeddedSwitcherPreview?.invoke(event) == true || desktop.onMainPreviewKey(event)
                    }
                } ?: Modifier)
                .then(desktopFocusRequester?.let { requester ->
                    Modifier.focusRequester(requester).onFocusChanged { contentHasFocus = it.hasFocus }
                } ?: Modifier)
                .focusTarget()
                .pointerInput(appComponents.clientPresentationService) {
                    awaitEachGesture {
                        awaitFirstDown(
                            requireUnconsumed = false,
                            pass = PointerEventPass.Initial,
                        )
                        appComponents.clientPresentationService.reportUserInteraction()
                    }
                }
                .then(if (desktopShortcuts == null) {
                    Modifier.onPreviewKeyEvent(focusedShortcuts::onPreviewKey).onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown) {
                            appComponents.clientPresentationService.reportUserInteraction()
                        }
                        false
                    }
                } else Modifier)
                .testTag(UiTestTag.AppRoot.value)
        ) {
            when {
                !initialized -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        GromozekaLoadingIndicator(Modifier.size(80.dp))
                    }
                }

                !isLoadingComplete -> {
                    LoadingScreen(
                        loadingViewModel = appComponents.loadingViewModel,
                        onComplete = { isLoadingComplete = true }
                    )
                }

                else -> {
                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val scaledDensity = LocalDensity.current
                        val unscaledMaxWidth = with(platformDensity) {
                            with(scaledDensity) { maxWidth.toPx() }.toDp()
                        }
                        val isCompactLayout = forceCompactLayout || unscaledMaxWidth < 700.dp
                        val conversationId = currentTab?.conversationId
                        val cornerPlacement = currentUiSettings.cornerControlsPlacement
                        val cornerControlsActive = conversationCornerControlsEnabled(
                            hasCurrentConversation = currentTab != null,
                            showTabsAtBottom = currentUiSettings.showTabsAtBottom,
                            placement = cornerPlacement,
                        )
                        val cornerTabUiState = currentTab?.uiState?.collectAsState()?.value
                        val cornerSubmitting = currentTab?.isSubmittingMessage?.collectAsState()?.value ?: false
                        val cornerPendingMessages = currentTab?.pendingMessages?.collectAsState()?.value.orEmpty()
                        val cornerMessageDelivery = currentTab?.messageDeliveryMode?.collectAsState()?.value
                        val cornerPermissionGroup = currentTab?.messageInstructionGroups?.firstOrNull { group ->
                            val ids = group.controls.mapTo(mutableSetOf()) { it.data.id }
                            "mode_readonly" in ids && "mode_writable" in ids
                        }
                        val cornerPttAvailable = currentSettings.userProfile.speechSettings.speechToText.enabled &&
                            pttUnavailableReason == null
                        val sidePanel = conversationId?.let { sidePanels.panel(it, isCompactLayout) }
                            ?: sidePanels.settings(isCompactLayout)
                        val sidePanelVisible = sidePanel.visible
                        val sidePanelTab = sidePanel.selected
                        val panelConversation = currentTab?.conversation?.collectAsState()?.value
                        val sidePanelCoversComposer = isCompactLayout && sidePanelVisible
                        val composerVoiceControlVisible = currentTab != null &&
                            panelConversation?.externalChannel == null && !sidePanelCoversComposer
                        val cornerRailsVisible = cornerControlsActive && cornerTabUiState != null && cornerMessageDelivery != null
                        val threadVoiceError = threadVoiceState.error?.takeIf {
                            threadVoiceState.phase == ThreadVoicePhase.FAILED &&
                                conversationId != null && threadVoiceState.target?.conversationId == conversationId
                        }?.resolve(localization)
                        val sidePanelToggleEndInset = if (cornerControlsActive && cornerPlacement.showsRight) {
                            NavigationControlDefaults.size
                        } else 0.dp
                        val threadVoiceAgents = currentTab?.agentMentionCandidates?.collectAsState()?.value.orEmpty()
                        var threadVoiceAgentId by rememberThreadVoiceAgentSelection(conversationId, threadVoiceAgents)
                        val hideSidePanel: () -> Unit = sidePanel::hide
                        val openSidePanel: (ConversationSidePanelTab) -> Unit = { tab ->
                            check(conversationId != null || tab == SidebarSection.SETTINGS) {
                                "Only settings can be opened without a conversation"
                            }
                            sidePanel.open(tab)
                        }
                        val availableWidth = maxWidth
                        val resizable = !isCompactLayout && (clientPlatform == ClientPlatform.DESKTOP || clientPlatform == ClientPlatform.WEB_DESKTOP)
                        val contentPadding = if (isCompactLayout) GromozekaTheme.spacing.panelPadding else GromozekaTheme.spacing.contentPadding
                        val leaveDisconnectedConversation: () -> Unit = {
                            hideSidePanel()
                            coroutineScope.launch { appComponents.appViewModel.selectTab(null) }
                        }
                        val closeThread: (() -> Unit)? = conversationId?.let { id ->
                            { coroutineScope.launch { appComponents.appViewModel.closeConversationTab(id) } }
                        }
                        val settingsContent: @Composable (SettingsPanelContentMode) -> Unit = { mode ->
                            SettingsPanel(
                                clientPlatform = clientPlatform,
                                onRecordingShortcutChange = { recordingShortcut = it },
                                isVisible = true,
                                settings = currentSettings,
                                onSettingsChange = onSettingsChange,
                                remoteClientSettings = remoteClientSettings,
                                onRemoteClientSettingsChange = onRemoteClientSettingsChange,
                                translationService = appComponents.translationService,
                                themeService = appComponents.themeService,
                                aiThemeGenerator = appComponents.aiThemeGenerator,
                                settingsService = appComponents.settingsService,
                                messageDeliveryPreferenceService = appComponents.messageDeliveryPreferenceService,
                                globalHotkeyController = appComponents.globalHotkeyController,
                                agentService = appComponents.agentService,
                                aiConfigurationService = appComponents.aiConfigurationService,
                                aiUsageReportService = appComponents.aiUsageReportService,
                                runtimeCatalogTemplateService = appComponents.runtimeCatalogTemplateService,
                                workerCatalogService = appComponents.workerCatalogService,
                                clientAudioInputs = appComponents.pcmAudioStreamer::availableAudioInputs,
                                mcpServerService = appComponents.mcpServerService,
                                distributionService = appComponents.distributionService,
                                deviceConnectionService = appComponents.deviceConnectionService,
                                openAiSiwcSignInService = appComponents.openAiSiwcSignInService,
                                personalAccessTokenService = appComponents.personalAccessTokenService,
                                aiUserCredentialService = appComponents.aiUserCredentialService,
                                namedSecretService = appComponents.namedSecretService,
                                userAdministrationService = appComponents.userAdministrationService,
                                telegramService = appComponents.telegramService,
                                securityAuditService = appComponents.securityAuditService,
                                userDirectoryService = appComponents.userDirectoryService,
                                canAdministerUsers =
                                    appComponents.authenticatedUser.role == User.Role.OWNER,
                                ollamaModelService = appComponents.ollamaModelService,
                                coroutineScope = coroutineScope,
                                onOpenTab = createNewSessionInCurrentProject,
                                onOpenTabWithMessage = createNewSessionWithMessage,

                                contentMode = mode,
                                onCloseThread = closeThread.takeIf { mode == SettingsPanelContentMode.Quick },
                            )
                        }
                        val sidePanelContent: @Composable () -> Unit = {
                            val tabViewModel = currentTab
                            val conversationId = tabViewModel?.conversationId
                            val visuals = conversationId?.let(visualPanelState::visuals).orEmpty()
                            val selected = sidePanelTab.takeUnless {
                                it == SidebarSection.VOICE_AND_TRANSLATION && panelConversation?.externalChannel != null
                            } ?: SidebarSection.RUNTIME
                            ConversationSidePanel(
                                selected = selected,
                                onSelect = { runtimeInspectionRequest = null; openSidePanel(it) },
                                conversationAvailable = tabViewModel != null,
                                visuals = visuals,
                                dirtyVisualIds = conversationId?.let(visualPanelState::dirtyVisualIds).orEmpty(),
                                highlightedVisualIds = conversationId?.let(visualPanelState::highlightedVisualIds).orEmpty(),
                                onCloseVisual = { visualPanelState.close(it, appComponents.visualService, coroutineScope, localization.text("visuals.closeFailed")) },
                                onClearVisualHighlights = visualPanelState::clearHighlights,
                                voiceAndTranslationAvailable = panelConversation != null && panelConversation.externalChannel == null,
                                toggleEndInset = sidePanelToggleEndInset,
                            ) {
                                when (selected) {
                                    SidebarSection.SETTINGS -> settingsContent(SettingsPanelContentMode.Quick)
                                    SidebarSection.VOICE_AND_TRANSLATION -> ConversationPanelFrame(
                                        localization.text(SidebarSection.VOICE_AND_TRANSLATION.titleKey),
                                    ) {
                                        if (panelConversation == null) {
                                            Text(localization.text("chat.activity.stateLoading"))
                                        } else {
                                            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                                                ThreadVoiceControl(
                                                    conversation = panelConversation,
                                                    conversationTitle = checkNotNull(tabViewModel).conversationDisplayName,
                                                    candidates = threadVoiceAgents,
                                                    selectedAgentId = threadVoiceAgentId,
                                                    onSelectAgent = { threadVoiceAgentId = it },
                                                    state = threadVoiceState,
                                                    actionError = threadVoiceError.takeIf { sidePanelCoversComposer },
                                                    selectedAudioInputId = currentSettings.userDeviceSettings.voiceInputSettings.audioInputId,
                                                    onSelectAudioInput = { inputId ->
                                                        appComponents.settingsService.saveSettings { withThreadVoiceAudioInput(inputId) }
                                                    },
                                                    onStart = { target ->
                                                        launchThreadVoiceAction {
                                                            threadVoiceController.start(
                                                                target,
                                                                listOf(localization.languageCode.lowercase(), "en", "he", "ru").distinct(),
                                                            )
                                                        }
                                                    },
                                                )
                                                HorizontalDivider(Modifier.padding(vertical = GromozekaTheme.spacing.panelPadding))
                                                MessageTranslationControl(
                                                    settings = currentSettings.userDeviceSettings.messageTranslationSettings,
                                                    threadId = panelConversation.currentThread.value,
                                                    interfaceLanguage = localization.languageCode,
                                                    onChange = { updated ->
                                                        appComponents.settingsService.saveSettings { withMessageTranslationSettings(updated) }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    SidebarSection.PINS -> {
                                        checkNotNull(tabViewModel)
                                        ConversationPinsPanel(
                                            isVisible = true,
                                            conversationId = tabViewModel.conversationId,
                                            service = appComponents.conversationPinService,
                                            state = pinsPanelState,
                                            modifier = Modifier.testTag("conversation-pins-panel"),

                                        )
                                    }
                                    SidebarSection.PARTICIPANTS -> {
                                        checkNotNull(tabViewModel)
                                        val conversation = conversations[tabViewModel.conversationId]
                                        if (conversation == null) Text(localization.text("chat.activity.stateLoading"))
                                        else Box(Modifier.testTag(UiTestTag.ParticipantsPanel.value)) {
                                            ConversationParticipantsPanel(
                                                isVisible = true,
                                                initialConversation = conversation,
                                                currentUserId = appComponents.authenticatedUser.id,
                                                conversationService = appComponents.conversationService,
                                                agentService = appComponents.agentService,
                                                projectMembershipService = appComponents.projectMembershipService,
                                                userDirectoryService = appComponents.userDirectoryService,
                                                onConversationUpdated = {
                                                    appComponents.appViewModel.mergeConversationSnapshots(listOf(it))
                                                },
                                                onCurrentUserDisconnected = leaveDisconnectedConversation,

                                            )
                                        }
                                    }
                                    SidebarSection.THREAD -> {
                                        checkNotNull(tabViewModel)
                                        ConversationThreadPanel(
                                            viewModel = tabViewModel,
                                            coroutineScope = coroutineScope,
                                            onNewSession = { createSession(tabViewModel.projectId, null, null) },
                                            onForkSession = {
                                                coroutineScope.launch {
                                                    runCatching {
                                                        val forked = appComponents.conversationService.fork(tabViewModel.conversationId)
                                                        val index = appComponents.appViewModel.createTab(projectId = forked.projectId,
                                                            conversationId = forked.id, initiator = ConversationInitiator.User)
                                                        appComponents.appViewModel.selectTab(index)
                                                    }.onFailure { error -> log.warn(error) { "Failed to fork conversation: ${error.message}" } }
                                                }
                                            },
                                            pinMessageEnabled = !pinsPanelState.hasDraft(tabViewModel.conversationId) && tabViewModel.conversationId !in pinSourceLoads,
                                            onPinMessage = { messageId ->
                                                val owner = tabViewModel.conversationId
                                                openSidePanel(SidebarSection.PINS)
                                                if (!pinsPanelState.hasDraft(owner) && owner !in pinSourceLoads) {
                                                    pinSourceLoads = pinSourceLoads + owner
                                                    coroutineScope.launch {
                                                        try {
                                                            val text = tabViewModel.loadPinMessageText(messageId)
                                                            if (text == null) {
                                                                if (!pinsPanelState.hasDraft(owner)) pinsPanelState.sourceLoadFailed(owner)
                                                            } else {
                                                                pinsPanelState.beginCreate(owner, text,
                                                                    com.gromozeka.domain.model.ConversationPinSource(owner, messageId))
                                                            }
                                                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                            throw cancelled
                                                        } catch (_: Exception) {
                                                            if (!pinsPanelState.hasDraft(owner)) pinsPanelState.sourceLoadFailed(owner)
                                                        } finally {
                                                            pinSourceLoads = pinSourceLoads - owner
                                                        }
                                                    }
                                                }
                                            },
                                        )
                                    }
                                    SidebarSection.SLOTS -> SlotInventoryPanel(slotInventory, appComponents.slotService) { id ->
                                        hideSidePanel()
                                        coroutineScope.launch {
                                            val target = appComponents.conversationService.findById(id) ?: return@launch
                                            val index = appComponents.appViewModel.createTab(projectId = target.projectId,
                                                conversationId = target.id, initiator = ConversationInitiator.User)
                                            appComponents.appViewModel.selectTab(index)
                                        }
                                    }
                                    SidebarSection.MEMORY -> {
                                        checkNotNull(tabViewModel)
                                        val refreshKey by tabViewModel.memoryActionItemsRefreshKey.collectAsState()
                                        MemoryActionItemsPanel(true, tabViewModel.conversationId, refreshKey,
                                            appComponents.memoryActionItemService, coroutineScope,
                                            Modifier.testTag(UiTestTag.MemoryActionItemsPanel.value), )
                                    }
                                    SidebarSection.RUNTIME, SidebarSection.TASKS -> {
                                        checkNotNull(tabViewModel)
                                        key(tabViewModel.conversationId) {
                                            val tokenStats by tabViewModel.tokenStats.collectAsState()
                                            val waiting by tabViewModel.isWaitingForResponse.collectAsState()
                                            val pending by tabViewModel.pendingMessages.collectAsState()
                                            val runtime by tabViewModel.runtimeSnapshot.collectAsState()
                                            ConversationRuntimePanel(
                                                view = if (selected == SidebarSection.TASKS) RuntimePanelView.TASKS else RuntimePanelView.RUNTIME,
                                                conversationId = tabViewModel.conversationId,
                                                participants = conversations[tabViewModel.conversationId]?.participants,
                                                tabSelection = runtimeAgentTabSelection,
                                                replyRoutingContent = { RuntimeReplyRouting(tabViewModel) },
                                                agentService = appComponents.agentService,
                                                aiConfigurationProvider = appComponents.aiConfigurationService,
                                                aiSubscriptionQuotaService = appComponents.aiSubscriptionQuotaService,
                                                tokenStats = tokenStats, isWaitingForResponse = waiting, pendingMessages = pending, runtimeSnapshot = runtime,
                                                inspectionRequest = runtimeInspectionRequest,
                                                onCancelCommandTask = tabViewModel::cancelCommandTask,
                                                onCancelCommandMonitor = tabViewModel::cancelCommandMonitor,
                                                onSendInCurrentTurn = tabViewModel::sendPendingMessageInCurrentTurn,
                                                onEditPendingMessage = tabViewModel::editPendingMessage,
                                                onCancelPendingMessage = tabViewModel::cancelPendingMessage,
                                                modifier = Modifier.testTag(UiTestTag.RuntimePanel.value),
                                            )
                                        }
                                    }
                                    is ConversationSidePanelTab.VisualPanel -> {
                                        val visual = visuals.single { it.id == selected.id }
                                        ConversationVisualPanel(visual, visualPanelState.loadError) {
                                            VisualContent(it, visualPanelState.draft(it), appComponents.visualService,
                                                highlightedIds = visualPanelState.highlightedIds(it), onClearHighlights = { visualPanelState.clearHighlights(it.id) })
                                        }
                                    }
                                }
                            }
                        }

                        val selectAdjacentConversation: (Int) -> Unit = { direction ->
                            val index = currentTabIndex
                            if (cornerControlsActive && index != null && index >= 0 && tabs.size > 1 &&
                                pttState == com.gromozeka.presentation.services.PttState.IDLE) {
                                val target = ((index + direction) % tabs.size + tabs.size) % tabs.size
                                coroutineScope.launch { appComponents.appViewModel.selectTab(target) }
                            }
                        }
                        val cornerTabArm: @Composable (ConversationCornerControlSide) -> Unit = { side ->
                            if (cornerControlsActive) {
                                ConversationCornerTabArm(
                                    side = side,
                                    canNavigateTabs = tabs.size > 1 &&
                                        pttState == com.gromozeka.presentation.services.PttState.IDLE,
                                    onPreviousTab = { selectAdjacentConversation(-1) },
                                    onNextTab = { selectAdjacentConversation(1) },
                                )
                            }
                        }
                        val cornerRail: @Composable (ConversationCornerControlSide) -> Unit = { side ->
                            if (cornerRailsVisible) {
                                val tab = checkNotNull(currentTab)
                                val uiState = checkNotNull(cornerTabUiState)
                                val delivery = checkNotNull(cornerMessageDelivery)
                                ConversationCornerControlRail(
                                    side = side,
                                    pttEventHandler = appComponents.pttEventRouter,
                                    coroutineScope = coroutineScope,
                                    pttState = pttState,
                                    pttAvailable = cornerPttAvailable,
                                    pttUnavailableReason = pttUnavailableReason?.resolve(localization),
                                    threadVoiceRecording = threadVoiceRecording,
                                    voiceAutoSend = uiState.voiceAutoSend
                                        ?: currentSettings.userDeviceSettings.voiceInputSettings.autoSend,
                                    onVoiceAutoSendChange = tab::setVoiceAutoSend,
                                    permissionGroup = cornerPermissionGroup,
                                    activeInstructionIds = uiState.activeMessageInstructionIds,
                                    onSelectInstruction = tab::selectMessageInstruction,
                                    canSubmit = (uiState.userInput.isNotBlank() || uiState.composerArtifacts.isNotEmpty()) &&
                                        !uiState.composerArtifactUploadInProgress,
                                    isSubmittingMessage = cornerSubmitting,
                                    pendingMessagesCount = cornerPendingMessages.size,
                                    messageDeliveryMode = delivery,
                                    onSendMessage = { submitConversationDraft(tab) },
                                )
                            }
                        }

                        Row(modifier = Modifier.fillMaxSize()) {
                            Column(modifier = Modifier.weight(1f)) {
                                val selectedTabIndex = when (val currentIndex = currentTabIndex) {
                                    null -> 0
                                    -1 -> 1
                                    -2 -> 2
                                    else -> currentIndex + 3
                                }

                                val tabRowComponent = @Composable {
                                    CustomTabRow(
                                        selectedTabIndex = selectedTabIndex,
                                        showTabsAtBottom = currentUiSettings.showTabsAtBottom,
                                        isCompactLayout = isCompactLayout,
                                        utilityTabsVisible = utilityTabsVisible,
                                        onToggleUtilityTabs = { utilityTabsVisible = !utilityTabsVisible },
                                        tabs = tabs,
                                        conversations = conversations,
                                        activities = conversationActivities,
                                        pinnedOperatorConversationId = remoteClientSettings.pinnedOperatorConversationId,
                                        hoveredTabIndex = hoveredTabIndex,
                                        onTabSelect = { tabIndex ->
                                            coroutineScope.launch {
                                                appComponents.appViewModel.selectTab(tabIndex)
                                            }
                                        },
                                        onTabMove = appComponents.appViewModel::moveTab,
                                        onTabHover = { index -> hoveredTabIndex = index },
                                        onTabHoverExit = { hoveredTabIndex = -1 },
                                        onRenameConversation = { conversationId, newName ->
                                            appComponents.appViewModel.renameConversation(conversationId, newName)
                                        },
                                        trailingContent = {
                                            if (threadVoiceRecording != null && !composerVoiceControlVisible && !cornerRailsVisible) {
                                                ThreadVoiceGlobalIndicator(threadVoiceRecording)
                                            }
                                            androidx.compose.material3.BadgedBox(badge = {
                                                val unread = notificationState.summary?.unreadCount ?: 0
                                                if (notificationState.summaryFailed || unread > 0) androidx.compose.material3.Badge {
                                                    Text(if (notificationState.summaryFailed) "!" else if (unread > 99) "99+" else unread.toString())
                                                }
                                            }) {
                                                NavigationAction(
                                                    onClick = { coroutineScope.launch { notificationState.open(appComponents.userNotificationService) } },
                                                    modifier = Modifier.size(NavigationControlDefaults.size).testTag("notifications-open"),
                                                ) {
                                                    com.gromozeka.presentation.ui.icons.Icon(
                                                        com.gromozeka.presentation.ui.icons.Icons.Default.Inventory2,
                                                        localization.text("notifications.title"),
                                                        Modifier.size(NavigationControlDefaults.iconSize),
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }

                                val tabRowWithCorners: @Composable () -> Unit = {
                                    Row(Modifier.fillMaxWidth()) {
                                        if (cornerPlacement.showsLeft && cornerControlsActive) {
                                            cornerTabArm(ConversationCornerControlSide.LEFT)
                                        }
                                        Box(Modifier.weight(1f)) { tabRowComponent() }
                                        if (cornerPlacement.showsRight && cornerControlsActive) {
                                            cornerTabArm(ConversationCornerControlSide.RIGHT)
                                        }
                                    }
                                }

                                if (!currentUiSettings.showTabsAtBottom) {
                                    tabRowWithCorners()
                                }
                                if (liveVoiceController != null && liveVoiceState != null &&
                                    (openOperator != null || liveVoiceTarget != null || liveVoiceState.phase != null || liveVoiceState.error != null)
                                ) {
                                    LiveVoiceBar(
                                        state = liveVoiceState,
                                        voice = remoteClientSettings.liveVoiceName,
                                        onOpenOperator = openOperator?.takeIf { liveVoiceTarget == null },
                                        openingOperator = openingOperator,
                                        operatorOpenError = operatorOpenError,
                                        onVoiceChange = { name -> coroutineScope.launch {
                                            val settings = appComponents.remoteClientSettingsService
                                            settings.saveSettings(settings.settingsFlow.value.copy(liveVoiceName = name))
                                        } },
                                        onStart = liveVoiceTarget?.let { target ->
                                            {
                                                liveVoiceController.start(target.id, remoteClientSettings.liveVoiceName)
                                                if (remoteClientSettings.pinnedOperatorConversationId != target.id) coroutineScope.launch {
                                                    val settingsService = appComponents.remoteClientSettingsService
                                                    settingsService.saveSettings(settingsService.settingsFlow.value.copy(pinnedOperatorConversationId = target.id))
                                                    appComponents.appViewModel.moveTab(target.id, 0)
                                                }
                                            }
                                        },
                                        onStop = liveVoiceController::stop,
                                        onToggleScreen = liveVoiceController::toggleScreen,
                                    )
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Row(modifier = Modifier.weight(1f)) {
                                        Column(modifier = Modifier.weight(1f).padding(if ((currentTabIndex ?: -1) < 0) contentPadding else 0.dp)) {
                                            Box(modifier = Modifier.weight(1f)) {
                                                if (currentTab != null) {
                                                    val tabViewModel = currentTab
                                                    SessionScreen(
                                                        viewModel = tabViewModel,
                                                        onSendMessage = { submitConversationDraft(tabViewModel) },
                                                        activityPresentation = conversationActivities.getValue(tabViewModel.conversationId),
                                                        conversationSidePanelVisible = !isCompactLayout && sidePanelVisible,
                                                        messageSelectionEnabled = sidePanel.messageSelectionEnabled,
                                                        conversationSidePanelContent = sidePanelContent,
                                                        sidePanelResize = sidePanelResize,
                                                        slotInventory = slotInventory,
                                                        onOpenSlots = { openSidePanel(SidebarSection.SLOTS) },
                                                        contentPadding = contentPadding,
                                                        coroutineScope = coroutineScope,
                                                        openAiSiwcSignInService = appComponents.openAiSiwcSignInService,
                                                        aiConfigurationProvider = appComponents.aiConfigurationService,
                                                        pttEventHandler = appComponents.pttEventRouter,
                                                        pttState = pttState,
                                                        pttStatusMessage = pttStatusMessage?.resolve(localization),
                                                        pttUnavailableReason = pttUnavailableReason?.resolve(localization),
                                                        pttTarget = pttTarget,
                                                        voiceTranscriptions = voiceTranscriptions,
                                                        threadVoiceRecording = threadVoiceRecording,
                                                        threadVoiceError = threadVoiceError,
                                                        messageTranslations = messageTranslations,
                                                        onRequestMessageTranslation = messageTranslationController::present,
                                                        remoteConnectionState = remoteConnectionState,
                                                        settings = currentSettings,
                                                        onInspectRuntime = { section ->
                                                            runtimeInspectionRequest = RuntimeInspectionRequest(
                                                                tabViewModel.conversationId, section, (runtimeInspectionRequest?.sequence ?: 0) + 1,
                                                            )
                                                            openSidePanel(if (section == RuntimeInspectionSection.OVERVIEW) SidebarSection.RUNTIME else SidebarSection.TASKS)
                                                        },
                                                        onInsertCurrentLocation = if (appComponents.deviceLocationService.isSupported) {
                                                            {
                                                                coroutineScope.launch {
                                                                    val locationText = appComponents.deviceLocationService
                                                                        .getCurrentLocation()
                                                                        .toInputText(localization)
                                                                    val currentInput = tabViewModel.userInput.trimEnd()
                                                                    tabViewModel.updateUserInput(
                                                                        if (currentInput.isBlank()) {
                                                                            locationText
                                                                        } else {
                                                                            "$currentInput\n\n$locationText"
                                                                        }
                                                                    )
                                                                }
                                                            }
                                                        } else {
                                                            null
                                                        },
                                                        isDev = appComponents.settingsService.mode == AppMode.DEV,
                                                        isCompactLayout = isCompactLayout,
                                                        clientPlatform = clientPlatform,
                                                    )
                                                } else {
                                                    Box(modifier = Modifier.padding(contentPadding)) {
                                                        when (selectedTabIndex) {
                                                            1 -> {
                                                                AgentConstructorScreen(
                                                                    projectId = tabs.firstOrNull()?.projectId,
                                                                    projectService = appComponents.projectService,
                                                                    agentService = appComponents.agentService,
                                                                    agentSkillService = appComponents.agentSkillService,
                                                                    promptService = appComponents.promptService,
                                                                    aiConfigurationService = appComponents.aiConfigurationService,
                                                                    runtimeCatalogTemplateService = appComponents.runtimeCatalogTemplateService,
                                                                    coroutineScope = coroutineScope,
                                                                )
                                                            }

                                                            2 -> {
                                                                settingsContent(SettingsPanelContentMode.Full)
                                                            }

                                                            else -> when (projectArea) {
                                                                ProjectArea.CONVERSATIONS -> SessionListScreen(
                                                                    onConversationSelected = { _, _ -> refreshTrigger++ },
                                                                    coroutineScope = coroutineScope,
                                                                    onNewSession = createNewSessionForProject,
                                                                    projectService = appComponents.projectService,
                                                                    conversationTreeService = appComponents.conversationService,
                                                                    appViewModel = appComponents.appViewModel,
                                                                    searchViewModel = appComponents.conversationSearchViewModel,
                                                                    showSettingsPanel = sidePanelVisible && sidePanelTab == SidebarSection.SETTINGS,
                                                                    onShowSettingsPanelChange = { if (it) openSidePanel(SidebarSection.SETTINGS) else hideSidePanel() },
                                                                    onManageProjects = { projectArea = ProjectArea.PROJECTS },
                                                                    onManageWorkspaces = {
                                                                        workspaceManagerProjectId = null
                                                                        projectArea = ProjectArea.WORKSPACES
                                                                    },
                                                                    refreshTrigger = refreshTrigger,
                                                                )

                                                                ProjectArea.PROJECTS -> ProjectManagerScreen(
                                                                    projectService = appComponents.projectService,
                                                                    projectMembershipService = appComponents.projectMembershipService,
                                                                    userDirectoryService = appComponents.userDirectoryService,
                                                                    onBack = { projectArea = ProjectArea.CONVERSATIONS },
                                                                    onManageWorkspaces = { projectId ->
                                                                        workspaceManagerProjectId = projectId
                                                                        projectArea = ProjectArea.WORKSPACES
                                                                    },
                                                                    onChanged = { refreshTrigger++ },
                                                                )

                                                                ProjectArea.WORKSPACES -> WorkspaceManagerScreen(
                                                                    initialProjectId = workspaceManagerProjectId,
                                                                    projectService = appComponents.projectService,
                                                                    workspaceCatalogService = appComponents.workspaceCatalogService,
                                                                    workspaceManagementService = appComponents.workspaceManagementService,
                                                                    workerCatalogService = appComponents.workerCatalogService,
                                                                    onBack = { projectArea = ProjectArea.CONVERSATIONS },
                                                                    onManageProjects = { projectArea = ProjectArea.PROJECTS },
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                if (currentUiSettings.showTabsAtBottom) {
                                    tabRowWithCorners()
                                }
                            }

                            if (!isCompactLayout && sidePanelVisible && currentTab == null &&
                                sidePanelTab == SidebarSection.SETTINGS && currentTabIndex != -2) {
                                Box(Modifier.width(sidePanelResize.width(availableWidth)).fillMaxHeight()) {
                                    sidePanelContent()
                                    if (resizable) SidePanelResizeHandle(
                                        Modifier.align(Alignment.CenterStart).offset(x = -sidePanelResizeHandleWidth / 2)
                                            .width(sidePanelResizeHandleWidth).fillMaxHeight(),
                                        onReset = sidePanelResize::reset,
                                    ) { delta -> sidePanelResize.dragBy(availableWidth, with(scaledDensity) { delta.toDp() }) }
                                }
                            }
                        }

                        if (cornerControlsActive && cornerPlacement.showsLeft) {
                            Box(
                                Modifier.align(Alignment.TopStart).padding(top = NavigationControlDefaults.size).zIndex(5f),
                            ) { cornerRail(ConversationCornerControlSide.LEFT) }
                        }
                        if (cornerControlsActive && cornerPlacement.showsRight) {
                            Box(
                                Modifier.align(Alignment.TopEnd).padding(top = NavigationControlDefaults.size).zIndex(5f),
                            ) { cornerRail(ConversationCornerControlSide.RIGHT) }
                        }

                        if (currentTab != null || (sidePanelVisible && currentTabIndex != -2)) {
                            Box(
                                Modifier.align(Alignment.TopEnd)
                                    .padding(
                                        top = if (currentUiSettings.showTabsAtBottom) 0.dp else NavigationControlDefaults.size,
                                        end = sidePanelToggleEndInset,
                                    )
                                    .size(NavigationControlDefaults.size)
                                    .zIndex(4f)
                                    .testTag("side-panel-toggle-floating"),
                                contentAlignment = Alignment.Center,
                            ) {
                                SidePanelToggle(sidePanelVisible, sidePanel::toggle)
                            }
                        }

                        if (isCompactLayout && sidePanelVisible &&
                            (currentTab != null || (sidePanelTab == SidebarSection.SETTINGS && currentTabIndex != -2))) {
                            Box(Modifier.fillMaxSize().padding(
                                top = if (currentUiSettings.showTabsAtBottom) 0.dp else NavigationControlDefaults.size,
                                bottom = if (currentUiSettings.showTabsAtBottom) NavigationControlDefaults.size else 0.dp,
                            ).zIndex(3f)) { sidePanelContent() }
                        }
                    }
                }
            }
            if (tabSwitcher != null && tabSwitcherSelection != null) {
                ConversationTabSwitcherDialog(
                    tabSwitcherSelection, conversations, conversationActivities,
                    onSelect = { id ->
                        tabSwitcher.choose(id, appComponents.appViewModel.tabState.value, selectConversation)
                    },
                    onCancel = tabSwitcher::cancel,
                    onPreviewKey = embeddedSwitcherPreview,
                )
            }
        }
    }
}

private fun Settings.withThreadVoiceAudioInput(inputId: com.gromozeka.domain.model.AudioInput.Id): Settings = copy(
    userDeviceSettings = when (val device = userDeviceSettings) {
        is UserDeviceSettings.Desktop -> device.copy(voiceInputSettings = device.voiceInputSettings.copy(audioInputId = inputId))
        is UserDeviceSettings.Android -> device.copy(voiceInputSettings = device.voiceInputSettings.copy(audioInputId = inputId))
        is UserDeviceSettings.Ios -> device.copy(voiceInputSettings = device.voiceInputSettings.copy(audioInputId = inputId))
        is UserDeviceSettings.Web -> device.copy(voiceInputSettings = device.voiceInputSettings.copy(audioInputId = inputId))
    },
)

private fun Settings.withMessageTranslationSettings(
    updated: UserDeviceSettings.MessageTranslationSettings,
): Settings = copy(
    userDeviceSettings = when (val device = userDeviceSettings) {
        is UserDeviceSettings.Desktop -> device.copy(messageTranslationSettings = updated)
        is UserDeviceSettings.Android -> device.copy(messageTranslationSettings = updated)
        is UserDeviceSettings.Ios -> device.copy(messageTranslationSettings = updated)
        is UserDeviceSettings.Web -> device.copy(messageTranslationSettings = updated)
    },
)

private const val ERROR_HAPTIC_GAP_MILLIS = 120L

private enum class ProjectArea {
    CONVERSATIONS,
    PROJECTS,
    WORKSPACES,
}

private fun DeviceLocationResult.toInputText(localization: Translation): String = when (this) {
    is DeviceLocationResult.Available -> snapshot.toInputText(localization)
    is DeviceLocationResult.Unavailable -> {
        val reasonText = localization.text(when (reason) {
            com.gromozeka.device.telemetry.DeviceLocationUnavailableReason.UNSUPPORTED -> "chat.location.reason.unsupported"
            com.gromozeka.device.telemetry.DeviceLocationUnavailableReason.PERMISSION_DENIED -> "chat.location.reason.permissionDenied"
            com.gromozeka.device.telemetry.DeviceLocationUnavailableReason.LOCATION_DISABLED -> "chat.location.reason.disabled"
            com.gromozeka.device.telemetry.DeviceLocationUnavailableReason.TIMEOUT -> "chat.location.reason.timeout"
            com.gromozeka.device.telemetry.DeviceLocationUnavailableReason.ERROR -> "chat.location.reason.error"
        })
        message?.takeIf(String::isNotBlank)?.let {
            localization.text("chat.location.unavailableWithMessage", "reason" to reasonText, "message" to it)
        } ?: localization.text("chat.location.unavailable", "reason" to reasonText)
    }
}

private fun DeviceLocationSnapshot.toInputText(localization: Translation): String =
    localization.text("chat.location.current", "details" to buildString {
        append("latitude=$latitude, longitude=$longitude")
        accuracyMeters?.let { append(", accuracyMeters=$it") }
        altitudeMeters?.let { append(", altitudeMeters=$it") }
        provider?.let { append(", provider=$it") }
        append(", capturedAt=$capturedAt")
    })

/** Draft routing is observed here, so typing does not recompose the application shell. */
@Composable
private fun RuntimeReplyRouting(viewModel: TabViewModel) {
    val state by viewModel.uiState.collectAsState()
    val candidates by viewModel.agentMentionCandidates.collectAsState()
    val externalChannel by viewModel.externalChannel.collectAsState()
    if (externalChannel != null) return
    Text(
        text = agentResponseHint(state.userInput, candidates, LocalTranslation.current),
        modifier = Modifier.testTag(UiTestTag.AgentResponseHint.value),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

package com.gromozeka.presentation

import com.gromozeka.client.GromozekaRemoteServices
import com.gromozeka.client.InMemoryRemoteClientSettingsStore
import com.gromozeka.client.RemoteClientSettingsStore
import com.gromozeka.device.telemetry.DeviceLocationService
import com.gromozeka.device.telemetry.NoOpDeviceLocationService
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.MessageInputContext
import com.gromozeka.presentation.services.AssistantAudioPresentationService
import com.gromozeka.presentation.services.ClientAudioPlayer
import com.gromozeka.presentation.services.ClientAudioRecorder
import com.gromozeka.presentation.services.ClientSideSpeechToTextService
import com.gromozeka.presentation.services.ClientStreamingDictationService
import com.gromozeka.presentation.services.ClientFeedbackService
import com.gromozeka.presentation.services.GlobalHotkeyController
import com.gromozeka.presentation.services.LiveVoiceInputController
import com.gromozeka.presentation.services.NoOpGlobalHotkeyController
import com.gromozeka.presentation.services.NoOpClientAudioPlayer
import com.gromozeka.presentation.services.NoOpClientAudioRecorder
import com.gromozeka.presentation.services.NoOpClientSideSpeechToTextService
import com.gromozeka.presentation.services.NoOpSystemAudioMuteService
import com.gromozeka.presentation.services.NoOpQuickTextActionRunner
import com.gromozeka.presentation.services.OllamaModelService
import com.gromozeka.presentation.services.OpenAiSiwcSignInService
import com.gromozeka.presentation.services.RemoteOpenAiSiwcSignInService
import com.gromozeka.presentation.services.RemotePttController
import com.gromozeka.presentation.services.QuickTextActionRunner
import com.gromozeka.presentation.services.ResourceSoundNotificationPlayer
import com.gromozeka.presentation.services.RemoteTtsQueue
import com.gromozeka.presentation.services.SequencedPcmAudioStreamer
import com.gromozeka.presentation.services.AttachmentAcquisitionController
import com.gromozeka.presentation.services.NoOpAttachmentAcquisitionController
import com.gromozeka.presentation.services.TabPromptService
import com.gromozeka.presentation.services.UIStateService
import com.gromozeka.presentation.services.UIStateStore
import com.gromozeka.presentation.services.UiFeedbackController
import com.gromozeka.presentation.services.VoiceInputDelivery
import com.gromozeka.presentation.services.VoiceTranscriptionQueue
import com.gromozeka.presentation.services.InMemoryUIStateStore
import com.gromozeka.presentation.services.SystemAudioMuteService
import com.gromozeka.presentation.services.NoOpTurnCompletionNotificationSink
import com.gromozeka.presentation.services.TurnCompletionNotificationService
import com.gromozeka.presentation.services.TurnCompletionNotificationSink
import com.gromozeka.presentation.services.theming.AIThemeGenerator
import com.gromozeka.presentation.services.theming.ThemeService
import com.gromozeka.presentation.services.translation.TranslationService
import com.gromozeka.presentation.services.translation.data.Translation
import com.gromozeka.presentation.ui.viewmodel.AppViewModel
import com.gromozeka.presentation.ui.viewmodel.ConversationSearchViewModel
import com.gromozeka.presentation.ui.viewmodel.LoadingViewModel
import com.gromozeka.presentation.ui.ClientPlatform
import com.gromozeka.remote.protocol.AuthenticatedUserView
import com.gromozeka.remote.protocol.RemoteClientPlatform
import com.gromozeka.domain.service.SettingsService
import com.gromozeka.domain.service.QuickTextActionService
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

suspend fun createRemoteAppComponents(
    remoteUrl: String,
    authenticatedUser: AuthenticatedUserView,
    scope: CoroutineScope,
    clientHomeDirectory: String,
    clientPlatform: ClientPlatform,
    uiStateStore: UIStateStore = InMemoryUIStateStore(),
    remoteClientSettingsStore: RemoteClientSettingsStore = InMemoryRemoteClientSettingsStore(),
    audioRecorder: ClientAudioRecorder = NoOpClientAudioRecorder,
    audioPlayer: ClientAudioPlayer = NoOpClientAudioPlayer,
    systemAudioMuteService: SystemAudioMuteService = NoOpSystemAudioMuteService,
    clientSideSpeechToTextServiceFactory: (SettingsService) -> ClientSideSpeechToTextService = {
        NoOpClientSideSpeechToTextService
    },
    deviceLocationService: DeviceLocationService = NoOpDeviceLocationService,
    attachmentAcquisitionControllerFactory: (() -> Translation) -> AttachmentAcquisitionController = { NoOpAttachmentAcquisitionController },
    globalHotkeyController: GlobalHotkeyController = NoOpGlobalHotkeyController,
    quickTextActionRunnerFactory: (QuickTextActionService, UiFeedbackController, () -> Translation) -> QuickTextActionRunner = { _, _, _ ->
        NoOpQuickTextActionRunner
    },
    turnCompletionNotificationSinkFactory: (() -> Translation) -> TurnCompletionNotificationSink = { NoOpTurnCompletionNotificationSink },
    userNotificationSink: com.gromozeka.presentation.services.UserNotificationSink = com.gromozeka.presentation.services.NoOpUserNotificationSink,
    openAiSiwcSignInServiceFactory: (com.gromozeka.client.RemoteOpenAiSiwcClient) -> OpenAiSiwcSignInService =
        ::RemoteOpenAiSiwcSignInService,
    httpClient: HttpClient? = null,
): RemoteAppComponents {
    val remoteServices = GromozekaRemoteServices(
        url = remoteUrl,
        scope = scope,
        clientHomeDirectory = clientHomeDirectory,
        clientPlatform = clientPlatform.toRemoteClientPlatform(),
        clientSettingsStore = remoteClientSettingsStore,
        httpClient = httpClient,
        authenticatedUserId = authenticatedUser.id,
        authenticatedUserRole = authenticatedUser.role,
    )

    try {
        remoteServices.initialize()
    } catch (error: Throwable) {
        remoteServices.close()
        throw error
    }

    val translationService = TranslationService(
        remoteServices.translationService, remoteServices.clientSettingsService, remoteUrl, authenticatedUser.id, scope,
    )
    val attachmentAcquisitionController = attachmentAcquisitionControllerFactory { translationService.currentTranslation.value }
    val uiFeedbackController = UiFeedbackController()
    val quickTextActionRunner = quickTextActionRunnerFactory(
        remoteServices.quickTextActionService,
        uiFeedbackController,
        { translationService.currentTranslation.value },
    )
    val ttsQueue = RemoteTtsQueue(remoteServices.speechSynthesisService, audioPlayer)
    val soundNotificationPlayer = ResourceSoundNotificationPlayer(
        audioPlayer = audioPlayer,
        settingsService = remoteServices.settingsService,
        isTtsPlaying = { ttsQueue.isPlaying.value },
    )
    val messageInputClientPlatform = clientPlatform.toMessageInputClientPlatform()
    val turnCompletionNotificationService = TurnCompletionNotificationService(
        settingsService = remoteServices.settingsService,
        sink = turnCompletionNotificationSinkFactory { translationService.currentTranslation.value },
    )

    val appViewModel = AppViewModel(
        currentTranslation = { translationService.currentTranslation.value },
        messageDeliveryMode = remoteServices.messageDeliveryPreferenceService.mode,
        currentUserAuthor = Conversation.Message.Author.User(
            userId = authenticatedUser.id,
            displayName = authenticatedUser.displayName,
        ),
        agentService = remoteServices.agentService,
        conversationRuntimeService = remoteServices.conversationRuntimeService,
        conversationService = remoteServices.conversationService,
        conversationHistoryService = remoteServices.conversationHistoryService,
        settingsService = remoteServices.settingsService,
        scope = scope,
        attachmentAcquisitionController = attachmentAcquisitionController,
        artifactTransferService = remoteServices.artifactTransferService,
        defaultAgentProvider = remoteServices.defaultAgentProvider,
        tokenStatsService = remoteServices.conversationTokenStatsService,
        conversationTabLayoutService = remoteServices.conversationTabLayoutService,
        conversationUnreadStateService = remoteServices.conversationUnreadStateService,
        messageInputClientPlatform = messageInputClientPlatform,
        turnCompletionNotificationService = turnCompletionNotificationService,
    )
    val uiStateService = UIStateService(scope, remoteServices.conversationTabLayoutService, uiStateStore)
    uiStateService.initialize(appViewModel)

    val themeService = ThemeService().also { it.init(remoteServices.settingsService) }
    val clientSideSpeechToTextService = clientSideSpeechToTextServiceFactory(remoteServices.settingsService)
    val voiceInputDelivery = VoiceInputDelivery(appViewModel, remoteServices.settingsService, messageInputClientPlatform)
    val voiceTranscriptionQueue = VoiceTranscriptionQueue(
        transcriptionService = remoteServices.audioTranscriptionService,
        delivery = voiceInputDelivery,
        settingsService = remoteServices.settingsService,
        uiFeedbackController = uiFeedbackController,
        scope = scope,
    )
    val pcmAudioStreamer = SequencedPcmAudioStreamer(audioRecorder) {
        remoteServices.settingsService.userDeviceSettings.voiceInputSettings.audioInputId
    }
    val streamingDictationService = ClientStreamingDictationService(
        client = remoteServices.realtimeTranscriptionService,
        audioStreamer = pcmAudioStreamer,
    )
    val pttController = RemotePttController(
        appViewModel = appViewModel,
        streamingDictationService = streamingDictationService,
        audioTranscriptionService = remoteServices.audioTranscriptionService,
        transcriptionQueue = voiceTranscriptionQueue,
        ttsQueue = ttsQueue,
        systemAudioMuteService = systemAudioMuteService,
        settingsService = remoteServices.settingsService,
        uiFeedbackController = uiFeedbackController,
        voiceInputDelivery = voiceInputDelivery,
        scope = scope
    )
    val liveVoiceInputController = LiveVoiceInputController(
        voiceInputDelivery = voiceInputDelivery,
        audioRecorder = audioRecorder,
        audioTranscriptionService = remoteServices.audioTranscriptionService,
        liveVoiceProviderVadService = remoteServices.liveVoiceProviderVadService,
        clientSideSpeechToTextService = clientSideSpeechToTextService,
        ttsQueue = ttsQueue,
        settingsService = remoteServices.settingsService,
        scope = scope,
    )
    val assistantAudioPresentationService = AssistantAudioPresentationService(
        clientPresentationService = remoteServices.clientPresentationService,
        ttsQueueService = ttsQueue,
        settingsService = remoteServices.settingsService,
        soundNotificationPlayer = soundNotificationPlayer,
        pttState = pttController.state,
        scope = scope,
    )
    assistantAudioPresentationService.start()
    val clientFeedbackService = ClientFeedbackService(
        clientPresentationService = remoteServices.clientPresentationService,
        soundNotificationPlayer = soundNotificationPlayer,
        uiFeedbackController = uiFeedbackController,
        activeConversationId = { appViewModel.tabState.value.currentTab?.conversationId },
        scope = scope,
    )
    clientFeedbackService.start()

    return RemoteAppComponents(
        components = AppComponents(
            authenticatedUser = authenticatedUser,
            appViewModel = appViewModel,
            ttsQueueService = ttsQueue,
            settingsService = remoteServices.settingsService,
            messageDeliveryPreferenceService = remoteServices.messageDeliveryPreferenceService,
            aiConfigurationService = remoteServices.aiConfigurationService,
            aiRequestActivityService = remoteServices.aiRequestActivityService,
            aiSubscriptionQuotaService = remoteServices.aiSubscriptionQuotaService,
            aiUsageReportService = remoteServices.aiUsageReportService,
            runtimeCatalogTemplateService = remoteServices.runtimeCatalogTemplateService,
            remoteClientSettingsService = remoteServices.clientSettingsService,
            remoteConnectionState = remoteServices.connectionState,
            clientPresentationService = remoteServices.clientPresentationService,
            distributionService = remoteServices.distributionService,
            deviceConnectionService = remoteServices.deviceConnectionService,
            openAiSiwcSignInService = openAiSiwcSignInServiceFactory(remoteServices.openAiSiwcClient),
            memoryActionItemService = remoteServices.memoryActionItemService,
            mcpServerService = remoteServices.mcpServerService,
            personalAccessTokenService = remoteServices.personalAccessTokenService,
            aiUserCredentialService = remoteServices.aiUserCredentialService,
            namedSecretService = remoteServices.namedSecretService,
            userAdministrationService = remoteServices.userAdministrationService,
            telegramService = remoteServices.telegramService,
            securityAuditService = remoteServices.securityAuditService,
            userDirectoryService = remoteServices.userDirectoryService,
            projectMembershipService = remoteServices.projectMembershipService,
            realtimeTranscriptionService = remoteServices.realtimeTranscriptionService,
            liveTranslationService = remoteServices.liveTranslationService,
            clientSideSpeechToTextService = clientSideSpeechToTextService,
            pcmAudioStreamer = pcmAudioStreamer,
            globalHotkeyController = globalHotkeyController,
            pttEventRouter = pttController,
            pttService = pttController,
            voiceInputDelivery = voiceInputDelivery,
            liveVoiceInputService = liveVoiceInputController,
            uiFeedbackController = uiFeedbackController,
            uiStateService = uiStateService,
            translationService = translationService,
            themeService = themeService,
            aiThemeGenerator = AIThemeGenerator(),
            ollamaModelService = OllamaModelService(),
            projectService = remoteServices.projectService,
            workspaceCatalogService = remoteServices.workspaceCatalogService,
            workspaceManagementService = remoteServices.workspaceManagementService,
            workerCatalogService = remoteServices.workerCatalogService,
            conversationService = remoteServices.conversationService,
            conversationHistoryService = remoteServices.conversationHistoryService,
            visualService = remoteServices.visualService,
            conversationPinService = remoteServices.conversationPinService,
            slotService = remoteServices.slotService,
            quickTextActionService = remoteServices.quickTextActionService,
            quickTextActionRunner = quickTextActionRunner,
            conversationSearchViewModel = ConversationSearchViewModel(remoteServices.conversationSearchService, scope),
            loadingViewModel = LoadingViewModel(),
            tabPromptService = TabPromptService(remoteServices.promptService),
            agentService = remoteServices.agentService,
            agentSkillService = remoteServices.agentSkillService,
            promptService = remoteServices.promptService,
            deviceLocationService = deviceLocationService,
            userNotificationService = remoteServices.userNotificationService,
            userNotificationSink = userNotificationSink,
            turnCompletionNotificationService = turnCompletionNotificationService,
        ),
        remoteServices = remoteServices,
        assistantAudioPresentationService = assistantAudioPresentationService,
        clientFeedbackService = clientFeedbackService,
        attachmentAcquisitionController = attachmentAcquisitionController,
    )
}

private fun ClientPlatform.toRemoteClientPlatform(): RemoteClientPlatform =
    when (this) {
        ClientPlatform.DESKTOP -> RemoteClientPlatform.DESKTOP
        ClientPlatform.ANDROID -> RemoteClientPlatform.ANDROID
        ClientPlatform.IOS -> RemoteClientPlatform.IOS
        ClientPlatform.WEB_DESKTOP -> RemoteClientPlatform.WEB_DESKTOP
        ClientPlatform.WEB_TOUCH -> RemoteClientPlatform.WEB_TOUCH
    }

private fun ClientPlatform.toMessageInputClientPlatform(): MessageInputContext.ClientPlatform =
    when (this) {
        ClientPlatform.DESKTOP -> MessageInputContext.ClientPlatform.DESKTOP
        ClientPlatform.ANDROID -> MessageInputContext.ClientPlatform.ANDROID
        ClientPlatform.IOS -> MessageInputContext.ClientPlatform.IOS
        ClientPlatform.WEB_DESKTOP -> MessageInputContext.ClientPlatform.WEB_DESKTOP
        ClientPlatform.WEB_TOUCH -> MessageInputContext.ClientPlatform.WEB_TOUCH
    }

class RemoteAppComponents(
    val components: AppComponents,
    private val remoteServices: GromozekaRemoteServices,
    private val assistantAudioPresentationService: AssistantAudioPresentationService,
    private val clientFeedbackService: ClientFeedbackService,
    private val attachmentAcquisitionController: AttachmentAcquisitionController,
) : AutoCloseable {
    override fun close() {
        runCatching { attachmentAcquisitionController.close() }
        runCatching { components.uiStateService.forceSave() }
        runCatching { components.uiStateService.disableAutoSave() }
        runCatching { components.globalHotkeyController.cleanup() }
        runCatching { components.liveVoiceInputService.shutdown() }
        runCatching { assistantAudioPresentationService.shutdown() }
        runCatching { clientFeedbackService.shutdown() }
        runCatching { components.ttsQueueService.shutdown() }
        runCatching { remoteServices.close() }
    }
}

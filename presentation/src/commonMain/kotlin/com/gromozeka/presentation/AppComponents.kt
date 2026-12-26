package com.gromozeka.presentation

import com.gromozeka.client.RemoteClientSettingsService
import com.gromozeka.client.RemoteConnectionState
import com.gromozeka.client.RemoteClientPresentationService
import com.gromozeka.client.RemoteDistributionService
import com.gromozeka.client.RemoteDeviceConnectionClient
import com.gromozeka.client.RemoteTextTranslationService
import com.gromozeka.client.RemoteRealtimeTranscriptionService
import com.gromozeka.client.RemoteMemoryActionItemService
import com.gromozeka.client.RemoteMcpServerService
import com.gromozeka.client.RemotePersonalAccessTokenService
import com.gromozeka.client.RemoteUserAdministrationService
import com.gromozeka.client.RemoteUserDirectoryService
import com.gromozeka.client.RemoteProjectMembershipService
import com.gromozeka.client.RemoteSecurityAuditService
import com.gromozeka.device.telemetry.DeviceLocationService
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.AgentSkillDomainService
import com.gromozeka.domain.service.AiConfigurationService
import com.gromozeka.domain.service.AiSubscriptionQuotaService
import com.gromozeka.domain.service.AiUsageReportService
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.CurrentUserAiCredentialService
import com.gromozeka.domain.service.ProjectDomainService
import com.gromozeka.domain.service.PromptDomainService
import com.gromozeka.domain.service.QuickTextActionService
import com.gromozeka.domain.service.RuntimeCatalogTemplateService
import com.gromozeka.domain.service.WorkspaceCatalogService
import com.gromozeka.domain.service.WorkspaceManagementService
import com.gromozeka.domain.service.WorkerCatalogService
import com.gromozeka.presentation.services.GlobalHotkeyController
import com.gromozeka.presentation.services.ClientPcmAudioStreamer
import com.gromozeka.presentation.services.ClientSideSpeechToTextService
import com.gromozeka.presentation.services.OllamaModelService
import com.gromozeka.presentation.services.OpenAiSiwcSignInService
import com.gromozeka.presentation.services.PttEventHandler
import com.gromozeka.presentation.services.PttRecordingService
import com.gromozeka.presentation.services.QuickTextActionRunner
import com.gromozeka.presentation.services.TabPromptService
import com.gromozeka.presentation.services.TtsQueue
import com.gromozeka.presentation.services.TurnCompletionNotificationService
import com.gromozeka.presentation.services.UIStateService
import com.gromozeka.presentation.services.UiFeedbackController
import com.gromozeka.presentation.services.theming.AIThemeGenerator
import com.gromozeka.presentation.services.theming.ThemeService
import com.gromozeka.presentation.services.translation.TranslationService
import com.gromozeka.presentation.ui.viewmodel.AppViewModel
import com.gromozeka.presentation.ui.viewmodel.ConversationSearchViewModel
import com.gromozeka.presentation.ui.viewmodel.LoadingViewModel
import com.gromozeka.remote.protocol.AuthenticatedUserView
import kotlinx.coroutines.flow.StateFlow

data class AppComponents(
    val authenticatedUser: AuthenticatedUserView,
    val appViewModel: AppViewModel,
    val ttsQueueService: TtsQueue,
    val settingsService: com.gromozeka.domain.service.SettingsService,
    val aiConfigurationService: AiConfigurationService,
    val aiRequestActivityService: com.gromozeka.domain.service.AiRequestActivityService,
    val aiSubscriptionQuotaService: AiSubscriptionQuotaService,
    val aiUsageReportService: AiUsageReportService,
    val runtimeCatalogTemplateService: RuntimeCatalogTemplateService,
    val remoteClientSettingsService: RemoteClientSettingsService,
    val remoteConnectionState: StateFlow<RemoteConnectionState>,
    val clientPresentationService: RemoteClientPresentationService,
    val distributionService: RemoteDistributionService,
    val deviceConnectionService: RemoteDeviceConnectionClient,
    val openAiSiwcSignInService: OpenAiSiwcSignInService,
    val memoryActionItemService: RemoteMemoryActionItemService,
    val mcpServerService: RemoteMcpServerService,
    val personalAccessTokenService: RemotePersonalAccessTokenService,
    val aiUserCredentialService: CurrentUserAiCredentialService,
    val namedSecretService: com.gromozeka.domain.service.CurrentUserNamedSecretService,
    val userAdministrationService: RemoteUserAdministrationService,
    val telegramService: com.gromozeka.client.RemoteTelegramService,
    val securityAuditService: RemoteSecurityAuditService,
    val userDirectoryService: RemoteUserDirectoryService,
    val projectMembershipService: RemoteProjectMembershipService,
    val realtimeTranscriptionService: RemoteRealtimeTranscriptionService,
    val textTranslationService: RemoteTextTranslationService,
    val threadVoiceService: com.gromozeka.client.ThreadVoiceClient,
    val liveVoiceService: com.gromozeka.client.RemoteLiveVoiceService,
    val clientSideSpeechToTextService: ClientSideSpeechToTextService,
    val pcmAudioStreamer: ClientPcmAudioStreamer,
    val globalHotkeyController: GlobalHotkeyController,
    val pttEventRouter: PttEventHandler,
    val pttService: PttRecordingService,
    val voiceInputDelivery: com.gromozeka.presentation.services.VoiceInputDelivery,
    val uiFeedbackController: UiFeedbackController,
    val uiStateService: UIStateService,
    val translationService: TranslationService,
    val themeService: ThemeService,
    val aiThemeGenerator: AIThemeGenerator,
    val ollamaModelService: OllamaModelService,
    val projectService: ProjectDomainService,
    val workspaceCatalogService: WorkspaceCatalogService,
    val workspaceManagementService: WorkspaceManagementService,
    val workerCatalogService: WorkerCatalogService,
    val conversationService: ConversationDomainService,
    val conversationHistoryService: com.gromozeka.domain.service.ConversationHistoryService,
    val visualService: com.gromozeka.domain.visual.VisualService,
    val conversationPinService: com.gromozeka.domain.service.ConversationPinService,
    val slotService: com.gromozeka.domain.slot.SlotService,
    val messageDeliveryPreferenceService: com.gromozeka.domain.service.CurrentUserMessageDeliveryPreferenceService? = null,
    val quickTextActionService: QuickTextActionService,
    val quickTextActionRunner: QuickTextActionRunner,
    val conversationSearchViewModel: ConversationSearchViewModel,
    val loadingViewModel: LoadingViewModel,
    val tabPromptService: TabPromptService,
    val agentService: AgentDomainService,
    val agentSkillService: AgentSkillDomainService,
    val promptService: PromptDomainService,
    val deviceLocationService: DeviceLocationService,
    val userNotificationService: com.gromozeka.domain.service.UserNotificationService,
    val userNotificationSink: com.gromozeka.presentation.services.UserNotificationSink,
    val turnCompletionNotificationService: TurnCompletionNotificationService,
)

package com.gromozeka.server

import com.gromozeka.domain.model.SpeechAvailabilityException

import com.gromozeka.application.service.AiUserCredentialApplicationService
import com.gromozeka.application.service.AiSubscriptionQuotaApplicationService
import com.gromozeka.application.service.ConversationRuntimeDispatcher
import com.gromozeka.application.service.ConversationHistoryRuntimeApplicationService
import com.gromozeka.application.service.McpServerManagementService
import com.gromozeka.application.service.NamedSecretApplicationService
import com.gromozeka.domain.model.MemoryAction
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationTabLayout
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.mcp.McpServer
import com.gromozeka.domain.model.mcp.McpServerTransport
import com.gromozeka.domain.model.mcp.McpTransportValueRemovals
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.MemoryRun
import com.gromozeka.domain.model.memory.MemoryStore
import com.gromozeka.domain.model.memory.MemoryActionItem
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.AgentSkillDomainService
import com.gromozeka.domain.service.ActiveGenerationStateSyncService
import com.gromozeka.domain.service.AiRequestActivityStateSyncService
import com.gromozeka.domain.service.AiConfigurationService
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.application.service.ConversationSearchApplicationService
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.domain.service.ConversationRuntimeSnapshot
import com.gromozeka.domain.service.ConversationRuntimeStateSyncService
import com.gromozeka.domain.service.ConversationTabLayoutStateSyncService
import com.gromozeka.domain.service.ConversationRuntimeToolExecution
import com.gromozeka.domain.service.CommandMonitor
import com.gromozeka.domain.service.CommandTask
import com.gromozeka.domain.service.ConversationRuntimeIngressService
import com.gromozeka.domain.service.ConversationRuntimeService
import com.gromozeka.domain.service.ConversationTokenStatsService
import com.gromozeka.domain.service.DefaultAgentProvider
import com.gromozeka.domain.service.DeclarativeStateKey
import com.gromozeka.domain.service.DeclarativeStateResource
import com.gromozeka.domain.service.DeclarativeStateSyncService
import com.gromozeka.domain.service.PromptDomainService
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.QuickTextActionService
import com.gromozeka.domain.service.RuntimeCatalogTemplateService
import com.gromozeka.domain.service.SecurityAuditService
import com.gromozeka.domain.service.SettingsService
import com.gromozeka.domain.service.UserConversationTabLayoutService
import com.gromozeka.domain.service.UserConversationUnreadStateService
import com.gromozeka.domain.service.UserAdministrationService
import com.gromozeka.domain.service.UserDirectoryService
import com.gromozeka.domain.service.WorkspaceCatalogService
import com.gromozeka.domain.service.WorkspaceManagementService
import com.gromozeka.domain.service.WorkerCatalogService
import com.gromozeka.domain.service.WorkerAccessService
import com.gromozeka.domain.service.AuthenticationService
import com.gromozeka.domain.service.PersonalAccessTokenService
import com.gromozeka.infrastructure.ai.speech.SpeechTranscriptionService
import com.gromozeka.infrastructure.ai.openai.TtsService
import com.gromozeka.remote.protocol.*
import klog.KLoggers
import com.gromozeka.shared.uuid.uuid7
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import com.gromozeka.statesync.StateSyncCursor
import com.gromozeka.statesync.StateSyncSubscription
import kotlin.time.Clock
import org.springframework.stereotype.Service
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.days

@Service
class GromozekaRemoteServer(
    private val userTranslationService: com.gromozeka.domain.service.UserTranslationService,
    private val userMessageDeliveryPreferenceService: com.gromozeka.domain.service.UserMessageDeliveryPreferenceService,
    private val settingsService: SettingsService,
    private val aiConfigurationService: AiConfigurationService,
    private val aiSubscriptionQuotaApplicationService: AiSubscriptionQuotaApplicationService,
    private val mcpServerManagementService: McpServerManagementService,
    private val runtimeCatalogTemplateService: RuntimeCatalogTemplateService,
    private val defaultAgentProvider: DefaultAgentProvider,
    private val agentDomainService: AgentDomainService,
    private val agentSkillDomainService: AgentSkillDomainService,
    private val promptDomainService: PromptDomainService,
    private val conversationDomainService: ConversationDomainService,
    private val conversationHistoryReadService: com.gromozeka.application.service.ConversationHistoryReadService,
    private val conversationHistoryRuntimeService: ConversationHistoryRuntimeApplicationService,
    private val conversationTabLayoutService: UserConversationTabLayoutService,
    private val conversationUnreadStateService: UserConversationUnreadStateService,
    private val projectAccessService: ProjectAccessService,
    private val workspaceCatalogService: WorkspaceCatalogService,
    private val workspaceManagementService: WorkspaceManagementService,
    private val workerCatalogService: WorkerCatalogService,
    private val workerAccessService: WorkerAccessService,
    private val conversationRuntimeService: ConversationRuntimeService,
    private val visualService: com.gromozeka.application.service.VisualApplicationService,
    private val conversationPinService: com.gromozeka.application.service.ConversationPinApplicationService,
    private val userNotificationService: com.gromozeka.application.service.UserNotificationApplicationService,
    private val slotService: com.gromozeka.application.service.SlotApplicationService,
    private val conversationRuntimeDispatcher: ConversationRuntimeDispatcher,
    private val conversationRuntimeStateSyncService: ConversationRuntimeStateSyncService,
    private val activeGenerationStateSyncService: ActiveGenerationStateSyncService,
    private val aiRequestActivityStateSyncService: AiRequestActivityStateSyncService,
    private val conversationTabLayoutStateSyncService: ConversationTabLayoutStateSyncService,
    private val declarativeStateSyncService: DeclarativeStateSyncService,
    private val conversationRuntimeIngressService: ConversationRuntimeIngressService,
    private val conversationTokenStatsService: ConversationTokenStatsService,
    private val aiUsageReportService: com.gromozeka.domain.service.AiUsageReportService,
    private val quickTextActionService: QuickTextActionService,
    private val conversationSearchService: ConversationSearchApplicationService,
    private val sttService: SpeechTranscriptionService,
    private val ttsService: TtsService,
    private val memoryStore: MemoryStore,
    private val realtimeTranscriptionApplicationService: RealtimeTranscriptionApplicationService,
    private val threadVoiceSessionApplicationService: ThreadVoiceSessionApplicationService,
    private val liveVoiceApplicationService: LiveVoiceApplicationService,
    private val textTranslationApplicationService: TextTranslationApplicationService,
    private val speechCaptureApplicationService: SpeechCaptureApplicationService,
    private val clientPresentationRegistry: ClientPresentationRegistry,
    private val authenticationService: AuthenticationService,
    private val personalAccessTokenService: PersonalAccessTokenService,
    private val aiUserCredentialService: AiUserCredentialApplicationService,
    private val namedSecretService: NamedSecretApplicationService,
    private val userAdministrationService: UserAdministrationService,
    private val telegramManagementService: com.gromozeka.domain.service.TelegramManagementService,
    private val securityAuditService: SecurityAuditService,
    private val userDirectoryService: UserDirectoryService,
    private val remoteAuthorization: GromozekaRemoteAuthorization,
) {
    private val log = KLoggers.logger(this)
    private val sessionAccessGuard = RemoteSessionAccessGuard(authenticationService, remoteAuthorization)
    private val memoryActionItemRevisionJson = Json {
        encodeDefaults = true
        classDiscriminator = "memoryType"
    }

    internal suspend fun handle(
        session: ServerSocketConnection,
        authenticatedSession: AuthenticatedRemoteSession,
    ) {
        val connectionId = uuid7()
        val sender = RemoteSessionSender(session)
        val conversationSubscriptions = mutableMapOf<String, Job>()
        val stateSubscriptions = mutableMapOf<String, Job>()
        val realtimeTranscriptionOwner = RealtimeTranscriptionSessionOwner(
            userId = authenticatedSession.principal.user.id,
            connectionId = connectionId,
        )
        val threadVoiceSessionOwner = ThreadVoiceSessionOwner(
            userId = authenticatedSession.principal.user.id,
            connectionId = connectionId,
        )
        val speechCaptureOwner = SpeechCaptureSessionOwner(
            userId = authenticatedSession.principal.user.id,
            connectionId = connectionId,
        )
        coroutineScope {
            val concurrentRequests = mutableListOf<Job>()
            val authenticationMonitor = launch {
                while (isActive) {
                    delay(AUTHENTICATION_RECHECK_INTERVAL_MILLIS)
                    if (authenticationService.authenticate(authenticatedSession.token) == null) {
                        session.close(1008, "Authentication session is no longer active")
                        break
                    }
                }
            }
            try {
                while (true) {
                    val frame = session.receive() ?: break
                    val currentUser = sessionAccessGuard.requireUser(authenticatedSession)
                    val decoded = when (frame) {
                        is ServerSocketMessage.Binary -> RemoteProtocolEncoding.CBOR to RemoteProtocolCodec.decodeClientBinary(frame.bytes)
                        is ServerSocketMessage.Text -> RemoteProtocolEncoding.JSON to RemoteProtocolCodec.decodeClientText(frame.text)
                        else -> null
                    }
                    if (decoded != null) {
                        val (encoding, envelope) = decoded
                        if (envelope.payload !is RegisterClientSessionCommand) {
                            clientPresentationRegistry.requireRegistered(connectionId)
                            clientPresentationRegistry.updateEncoding(connectionId, encoding)
                        }
                        when (val payload = envelope.payload) {
                            is RegisterClientSessionCommand -> clientPresentationRegistry.register(
                                userId = currentUser.id,
                                connectionId = connectionId,
                                command = payload,
                                encoding = encoding,
                                send = { presentationPayload, presentationEncoding ->
                                    sender.send(uuid7(), presentationPayload, presentationEncoding)
                                },
                            )
                            is ReportClientActivityCommand ->
                                clientPresentationRegistry.activate(connectionId, payload.kind)
                            is ClientRequest -> {
                                if (payload is SubmitMessageRequest) {
                                    clientPresentationRegistry.activate(
                                        connectionId,
                                        ClientActivityKind.USER_INTERACTION,
                                    )
                                }
                                val handle = suspend {
                                    handleRequest(
                                        connectionId = connectionId,
                                        sender = sender,
                                        requestId = envelope.id,
                                        request = payload,
                                        encoding = encoding,
                                        user = currentUser,
                                        realtimeTranscriptionOwner = realtimeTranscriptionOwner,
                                        threadVoiceSessionOwner = threadVoiceSessionOwner,
                                        speechCaptureOwner = speechCaptureOwner,
                                    )
                                }
                                if (payload.isConcurrentRequest()) {
                                    concurrentRequests.removeAll(Job::isCompleted)
                                    concurrentRequests += launch { handle() }
                                } else {
                                    handle()
                                }
                            }
                            is ObserveConversationCommand -> {
                                conversationSubscriptions[payload.subscriptionId]?.cancel()
                                conversationSubscriptions[payload.subscriptionId] = launch {
                                    observeConversation(
                                        sender,
                                        payload,
                                        encoding,
                                        authenticatedSession,
                                    )
                                }
                            }
                            is StopObserveConversationCommand -> conversationSubscriptions.remove(payload.subscriptionId)?.cancel()
                            is ObserveStateSyncCommand -> {
                                stateSubscriptions[payload.subscriptionId]?.cancel()
                                stateSubscriptions[payload.subscriptionId] = launch {
                                    observeStateSync(
                                        sender = sender,
                                        command = payload,
                                        encoding = encoding,
                                        authenticatedSession = authenticatedSession,
                                    )
                                }
                            }
                            is StopObserveStateSyncCommand ->
                                stateSubscriptions.remove(payload.subscriptionId)?.cancel()
                            is SynthesizeSpeechStreamCommand -> launch {
                                handleSynthesizeSpeechStream(sender, envelope.id, payload, encoding)
                            }
                            is RealtimeTranscriptionAudioChunkCommand ->
                                realtimeTranscriptionApplicationService.append(realtimeTranscriptionOwner, currentUser, payload)
                            is StopRealtimeTranscriptionCommand ->
                                realtimeTranscriptionApplicationService.stop(realtimeTranscriptionOwner, payload)
                            is CancelRealtimeTranscriptionCommand ->
                                realtimeTranscriptionApplicationService.cancel(realtimeTranscriptionOwner, payload)
                            is ThreadVoiceSessionAudioChunkCommand ->
                                threadVoiceSessionApplicationService.append(
                                    threadVoiceSessionOwner,
                                    currentUser,
                                    payload.sessionId,
                                    payload.chunk,
                                )
                            is StopThreadVoiceSessionCommand ->
                                threadVoiceSessionApplicationService.stop(threadVoiceSessionOwner, payload.sessionId)
                            is CancelThreadVoiceSessionCommand ->
                                threadVoiceSessionApplicationService.cancel(threadVoiceSessionOwner, payload.sessionId)
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.error(error) { "Remote WebSocket session failed: ${error.message}" }
                throw error
            } finally {
                authenticationMonitor.cancel()
                concurrentRequests.forEach(Job::cancel)
                conversationSubscriptions.values.forEach { it.cancel() }
                conversationSubscriptions.clear()
                stateSubscriptions.values.forEach { it.cancel() }
                stateSubscriptions.clear()
                withContext(NonCancellable) {
                    cleanUpSessionResource(connectionId, "client presentation") {
                        clientPresentationRegistry.disconnect(connectionId)
                    }
                    cleanUpSessionResource(connectionId, "concurrent requests") {
                        withTimeout(SESSION_CLEANUP_TIMEOUT_MILLIS) { concurrentRequests.joinAll() }
                    }
                    cleanUpSessionResource(connectionId, "live interpreter") {
                        withTimeout(SESSION_CLEANUP_TIMEOUT_MILLIS) {
                            realtimeTranscriptionApplicationService.stopOwnedBy(realtimeTranscriptionOwner)
                        }
                    }
                    liveVoiceApplicationService.disconnect(connectionId)
                    cleanUpSessionResource(connectionId, "thread voice session") {
                        withTimeout(SESSION_CLEANUP_TIMEOUT_MILLIS) {
                            threadVoiceSessionApplicationService.stopOwnedBy(threadVoiceSessionOwner)
                        }
                    }
                    cleanUpSessionResource(connectionId, "speech capture") {
                        withTimeout(SESSION_CLEANUP_TIMEOUT_MILLIS) {
                            speechCaptureApplicationService.stopOwnedBy(speechCaptureOwner)
                        }
                    }
                }
            }
        }
    }

    private suspend fun cleanUpSessionResource(connectionId: String, resource: String, cleanup: suspend () -> Unit) {
        try {
            cleanup()
        } catch (error: Exception) {
            log.error(error) { "Remote WebSocket cleanup failed: connection=$connectionId resource=$resource" }
        }
    }

    private fun ClientRequest.isConcurrentRequest(): Boolean =
        isUserNotificationOperation() || this is CreateVisualRequest || this is UpdateVisualRequest || this is VisualActionRequest || this is CloseVisualRequest ||
            this is ListConversationPinsRequest || this is GetConversationPinRequest ||
            this is CreateConversationPinRequest || this is UpdateConversationPinRequest || this is DeleteConversationPinRequest ||
            this is GetSpeechCaptureAvailabilityRequest ||
            this is StartSpeechCaptureRequest ||
            this is StartThreadVoiceSessionRequest ||
            this is StopSpeechCaptureRequest ||
            this is CancelSpeechCaptureRequest ||
            this is TranslateConversationMessageRequest ||
            this is EditMessageRequest ||
            this is DeleteMessagesRequest ||
            this is CompactMessagesRequest

    private suspend fun handleRequest(
        connectionId: String,
        sender: RemoteSessionSender,
        requestId: String,
        request: ClientRequest,
        encoding: RemoteProtocolEncoding,
        user: User,
        realtimeTranscriptionOwner: RealtimeTranscriptionSessionOwner,
        threadVoiceSessionOwner: ThreadVoiceSessionOwner,
        speechCaptureOwner: SpeechCaptureSessionOwner,
    ) {
        val response = try {
            remoteAuthorization.authorize(user, request)
            when (request) {
                GetTelegramSettingsRequest -> TelegramSettingsResponse(telegramManagementService.snapshot(user))
                is ProbeTelegramBotRequest -> TelegramProfileResponse(telegramManagementService.probe(user, request.tokenSecretName))
                is SaveTelegramConnectionRequest -> TelegramConnectionResponse(telegramManagementService.save(user, request.connection, request.expectedRevision))
                is GetTelegramProfileRequest -> TelegramProfileResponse(telegramManagementService.profile(user, request.connectionId))
                is UpdateTelegramProfileRequest -> TelegramProfileResponse(telegramManagementService.updateProfile(user, request.connectionId, request.update))
                GetTranslationsRequest -> TranslationsResponse(
                    userTranslationService.snapshot(user.id, clientPresentationRegistry.requireIdentity(user.id, connectionId).clientInstanceId.value)
                )
                is GetTranslationPackageRequest -> TranslationPackageResponse(
                    userTranslationService.getPackage(user.id, request.selectionId)
                )
                is SaveTranslationPackageRequest -> TranslationSavedResponse(
                    userTranslationService.savePackage(
                        userId = user.id,
                        translation = com.gromozeka.shared.localization.TranslationJson.decode(request.json),
                        expectedRevision = request.expectedRevision,
                        packageId = request.packageId,
                        clientInstanceId = clientPresentationRegistry.requireIdentity(user.id, connectionId).clientInstanceId.value,
                    )
                )
                is DeleteTranslationPackageRequest -> TranslationsResponse(
                    userTranslationService.deletePackage(
                        user.id, request.selectionId, request.expectedRevision,
                        clientPresentationRegistry.requireIdentity(user.id, connectionId).clientInstanceId.value,
                    )
                )
                is SelectTranslationRequest -> TranslationsResponse(
                    userTranslationService.select(
                        user.id, request.selectionId, request.expectedRevision,
                        clientPresentationRegistry.requireIdentity(user.id, connectionId).clientInstanceId.value,
                    )
                )
                is SynchronizeTranslationsRequest -> TranslationsResponse(
                    userTranslationService.setSynchronizeClients(
                        user.id, request.synchronizeClients, request.expectedRevision,
                        clientPresentationRegistry.requireIdentity(user.id, connectionId).clientInstanceId.value,
                    )
                )
                GetMessageDeliveryModeRequest -> MessageDeliveryModeResponse(userMessageDeliveryPreferenceService.get(user.id))
                is SetMessageDeliveryModeRequest -> MessageDeliveryModeResponse(userMessageDeliveryPreferenceService.set(user.id, request.mode))
                GetSettingsRequest -> SettingsResponse(settingsService.settings)
                is SaveSettingsRequest -> {
                    settingsService.saveSettings(request.settings)
                    SavedResponse
                }
                GetAiCatalogRequest -> AiCatalogResponse(
                    RemoteAiCatalogSnapshot.from(aiConfigurationService.snapshot)
                )
                is GetAiSubscriptionQuotaRequest -> AiSubscriptionQuotaResponse(
                    aiSubscriptionQuotaApplicationService.read(
                        userId = user.id,
                        modelConfigurationId = request.modelConfigurationId,
                        forceRefresh = request.forceRefresh,
                    )
                )
                is SaveAiCatalogRequest -> AiCatalogResponse(
                    RemoteAiCatalogSnapshot.from(
                        aiConfigurationService.replaceCatalog(
                            request.catalog,
                            request.expectedRevision,
                            request.secretMutations,
                        )
                    )
                )
                ListMcpServersRequest -> McpServersResponse(
                    mcpServerManagementService.list().map(McpServer::toRemoteView)
                )
                is CreateMcpServerRequest -> McpServerResponse(
                    mcpServerManagementService.create(request.config).toRemoteView()
                )
                is UpdateMcpServerRequest -> McpServerResponse(
                    mcpServerManagementService.update(
                        config = request.config,
                        expectedRevision = request.expectedRevision,
                        transportValueRemovals = McpTransportValueRemovals(
                            environmentVariables = request.removeEnvironmentVariables,
                            httpHeaders = request.removeHttpHeaders,
                        ),
                    ).toRemoteView()
                )
                is RefreshMcpServerRequest -> McpServerResponse(
                    mcpServerManagementService.refresh(
                        serverId = request.serverId,
                        expectedRevision = request.expectedRevision,
                    ).toRemoteView()
                )
                is TestBrowserUseRequest -> mcpServerManagementService
                    .testBrowserUse(request.serverId)
                    .let { result ->
                        BrowserUseProbeResponse(
                            screenshot = result.screenshot,
                            mediaType = result.mediaType,
                            fileName = result.fileName,
                        )
                    }
                is DeleteMcpServerRequest -> {
                    mcpServerManagementService.delete(
                        serverId = request.serverId,
                        expectedRevision = request.expectedRevision,
                    )
                    SavedResponse
                }
                ListPersonalAccessTokensRequest -> PersonalAccessTokensResponse(
                    personalAccessTokenService.list(user.id)
                        .map { it.toPersonalAccessTokenView() }
                )
                is CreatePersonalAccessTokenRequest -> {
                    val expiresAt = request.expiresInDays?.let { lifetimeDays ->
                        require(lifetimeDays in 1..MAX_PERSONAL_ACCESS_TOKEN_LIFETIME_DAYS) {
                            "Personal access token lifetime must be between 1 and " +
                                "$MAX_PERSONAL_ACCESS_TOKEN_LIFETIME_DAYS days"
                        }
                        Clock.System.now() + lifetimeDays.days
                    }
                    val issued = personalAccessTokenService.issue(
                        userId = user.id,
                        name = request.name,
                        scopes = request.scopes,
                        expiresAt = expiresAt,
                    )
                    IssuedPersonalAccessTokenResponse(
                        token = issued.token.toPersonalAccessTokenView(),
                        rawToken = issued.rawToken,
                    )
                }
                is RevokePersonalAccessTokenRequest -> PersonalAccessTokenRevokedResponse(
                    personalAccessTokenService.revoke(
                        userId = user.id,
                        tokenId = request.tokenId,
                    )
                )
                is GetAiUserCredentialStatusRequest -> AiUserCredentialStatusResponse(
                    aiUserCredentialService.status(user.id, request.connectionId)
                )
                is ConfigureAiUserCredentialRequest -> AiUserCredentialStatusResponse(
                    aiUserCredentialService.configure(user.id, request.connectionId, request.secret)
                )
                is RemoveAiUserCredentialRequest -> AiUserCredentialStatusResponse(
                    aiUserCredentialService.remove(user.id, request.connectionId)
                )
                ListNamedSecretsRequest -> NamedSecretsResponse(namedSecretService.list(user.id))
                is SaveNamedSecretRequest -> NamedSecretResponse(
                    namedSecretService.save(user.id, request.name, request.description, request.value)
                )
                is DeleteNamedSecretRequest -> NamedSecretDeletedResponse(
                    namedSecretService.delete(user.id, request.secretId)
                )
                ListUsersRequest -> UsersResponse(
                    userAdministrationService.list(user)
                )
                is ListSecurityAuditEventsRequest -> SecurityAuditEventsResponse(
                    securityAuditService.listRecent(user, request.limit)
                )
                is CreateUserRequest -> UserResponse(
                    request.password.usePasswordChars { password ->
                        userAdministrationService.create(
                            actor = user,
                            username = request.username,
                            displayName = request.displayName,
                            password = password,
                            role = request.role,
                        )
                    }
                )
                is UpdateUserRequest -> UserResponse(
                    userAdministrationService.update(
                        actor = user,
                        userId = request.userId,
                        displayName = request.displayName,
                        status = request.status,
                        role = request.role,
                        loginAllowed = request.loginAllowed,
                        aiAllowed = request.aiAllowed,
                    )
                )
                is ResetUserPasswordRequest -> {
                    request.password.usePasswordChars { password ->
                        userAdministrationService.resetPassword(
                            actor = user,
                            userId = request.userId,
                            password = password,
                        )
                    }
                    UserPasswordResetResponse
                }
                ListUserDirectoryRequest -> UserDirectoryResponse(
                    userDirectoryService.listActive().map {
                        UserDirectoryEntry(
                            id = it.id,
                            username = it.username,
                            displayName = it.displayName,
                        )
                    }
                )
                is ListProjectMembershipsRequest -> ProjectMembershipsResponse(
                    projectAccessService.listMemberships(user.id, request.projectId)
                )
                is SetProjectMembershipRequest -> ProjectMembershipResponse(
                    projectAccessService.setMembership(
                        actorUserId = user.id,
                        projectId = request.projectId,
                        userId = request.userId,
                        role = request.role,
                    )
                )
                is RemoveProjectMembershipRequest -> ProjectMembershipRemovedResponse(
                    projectAccessService.removeMembership(
                        actorUserId = user.id,
                        projectId = request.projectId,
                        userId = request.userId,
                    )
                )
                GetRuntimeCatalogTemplatesRequest -> RuntimeCatalogTemplatesResponse(
                    runtimeCatalogTemplateService.getTemplates()
                )

                GetDefaultAgentRequest -> DefaultAgentResponse(defaultAgentProvider.getDefault())
                is FindAgentRequest -> AgentResponse(agentDomainService.findById(request.agentId))
                is GetAgentToolCatalogRequest -> AgentToolCatalogResponse(agentDomainService.toolCatalog(request.projectId))
                is FindAgentsRequest -> {
                    val readableProjectIds = remoteAuthorization.readableProjectIds(user)
                    AgentsResponse(
                        request.projectId?.let { agentDomainService.findByProject(it) }
                            ?: agentDomainService.findAll().filter {
                                it.projectId == null || it.projectId in readableProjectIds
                            }
                    )
                }
                is CreateAgentRequest -> AgentResponse(
                    agentDomainService.createAgent(
                        request.projectId,
                        request.name,
                        request.prompts,
                        request.runtimeSelection,
                        request.runtimeOverrides,
                        request.tools,
                        request.description,
                        request.skills,
                        request.toolAccess,
                    )
                )
                is DuplicateAgentRequest -> AgentResponse(
                    agentDomainService.duplicateAgent(
                        request.projectId,
                        request.sourceAgentId,
                        request.name,
                    )
                )
                is UpdateAgentRequest -> AgentResponse(
                    agentDomainService.update(
                        request.agentId,
                        request.name,
                        request.prompts,
                        request.description,
                        request.skills,
                        request.runtimeSelection,
                        request.runtimeOverrides,
                        request.tools,
                        request.toolAccess,
                    )
                )
                is DeleteAgentRequest -> {
                    agentDomainService.delete(request.agentId)
                    SavedResponse
                }
                CountAgentsRequest -> {
                    val readableProjectIds = remoteAuthorization.readableProjectIds(user)
                    CountResponse(
                        agentDomainService.findAll().count {
                            it.projectId == null || it.projectId in readableProjectIds
                        }
                    )
                }
                is FindAgentSkillsRequest -> AgentSkillsResponse(
                    agentSkillDomainService.findByProject(request.projectId)
                )
                is FindAgentSkillRequest -> AgentSkillResponse(
                    agentSkillDomainService.findById(request.skillId)
                )
                is ImportAgentSkillRequest -> AgentSkillResponse(
                    agentSkillDomainService.importPackage(request.projectId, request.source, user.id)
                )
                is ExportAgentSkillRequest -> AgentSkillPackageResponse(
                    agentSkillDomainService.exportPackage(request.skillId)
                )
                is ReanalyzeAgentSkillMaterializationRequest -> AgentSkillResponse(
                    agentSkillDomainService.reanalyzeMaterialization(request.skillId, user.id)
                )
                is SetAgentSkillMaterializationPlanRequest -> AgentSkillResponse(
                    agentSkillDomainService.setMaterializationPlan(
                        request.skillId,
                        request.policy,
                        request.reason,
                    )
                )
                is DeleteAgentSkillRequest -> {
                    agentSkillDomainService.delete(request.skillId)
                    SavedResponse
                }
                is FindPromptRequest -> PromptResponse(promptDomainService.findById(request.promptId))
                is FindPromptsRequest -> {
                    val readableProjectIds = remoteAuthorization.readableProjectIds(user)
                    PromptsResponse(
                        request.projectId?.let { promptDomainService.findByProject(it) }
                            ?: promptDomainService.findAll().filter {
                                it.projectId == null || it.projectId in readableProjectIds
                            }
                    )
                }
                is CreatePromptRequest -> PromptResponse(
                    promptDomainService.createPrompt(request.projectId, request.name, request.content)
                )
                is UpdatePromptRequest -> PromptResponse(
                    promptDomainService.updatePrompt(request.promptId, request.name, request.content)
                )
                is DeletePromptRequest -> {
                    promptDomainService.deletePrompt(request.promptId)
                    SavedResponse
                }
                is CreateProjectRequest -> ProjectResponse(
                    projectAccessService.create(user.id, request.name, request.description)
                )
                is UpdateProjectRequest -> ProjectResponse(
                    projectAccessService.update(
                        user.id,
                        request.projectId,
                        request.name,
                        request.description,
                    )
                )
                is DeleteProjectRequest -> {
                    projectAccessService.delete(user.id, request.projectId)
                    SavedResponse
                }
                is FindProjectByIdRequest -> NullableProjectResponse(
                    projectAccessService.findById(user.id, request.projectId)
                )
                is UpdateProjectLastUsedRequest -> NullableProjectResponse(
                    projectAccessService.updateLastUsed(user.id, request.projectId)
                )
                is PullStateSyncRequest -> stateSyncSnapshot(user, request.query)
                is CreateConversationRequest -> ConversationResponse(
                    conversationDomainService.create(
                        projectId = request.projectId,
                        participants = request.participants + Conversation.Participant.User(user.id),
                        displayName = request.displayName,
                    )
                )

                is CreateConversationWithCopiedPinsRequest -> ConversationResponse(
                    conversationDomainService.createWithCopiedPins(
                        projectId = request.projectId,
                        participants = request.participants + Conversation.Participant.User(user.id),
                        sourceConversationId = request.sourceConversationId,
                        displayName = request.displayName,
                    )
                )
                is FindConversationRequest -> ConversationResponse(conversationDomainService.findById(request.conversationId))
                is GetProjectRequest -> ProjectResponse(conversationDomainService.getProject(request.conversationId))
                is FindRecentProjectsRequest -> ProjectsResponse(
                    projectAccessService.findRecent(user.id, request.limit)
                )
                FindProjectsRequest -> ProjectsResponse(projectAccessService.findAll(user.id))
                is FindConversationsByProjectRequest -> ConversationsResponse(
                    conversationDomainService.findByProject(request.projectId)
                        .filter { Conversation.Participant.User(user.id) in it.participants }
                )
                GetConversationUnreadStateRequest -> ConversationUnreadStateResponse(
                    conversationUnreadStateService.snapshot(user.id)
                )
                is MarkConversationReadRequest -> ConversationUnreadStateResponse(
                    conversationUnreadStateService.markRead(user.id, request.conversationId)
                )
                GetConversationTabLayoutRequest -> ConversationTabLayoutResponse(
                    filterConversationTabLayout(user, conversationTabLayoutService.snapshot(user.id))
                )
                is OpenConversationTabRequest -> ConversationTabLayoutResponse(
                    filterConversationTabLayout(
                        user,
                        conversationTabLayoutService.open(user.id, request.conversationId),
                    )
                )
                is CloseConversationTabRequest -> ConversationTabLayoutResponse(
                    filterConversationTabLayout(
                        user,
                        conversationTabLayoutService.close(user.id, request.conversationId),
                    )
                )
                is MoveConversationTabRequest -> ConversationTabLayoutResponse(
                    filterConversationTabLayout(
                        user,
                        conversationTabLayoutService.move(user.id, request.conversationId, request.targetIndex),
                    )
                )
                is FindWorkspaceRequest -> WorkspaceResponse(workspaceCatalogService.findById(request.workspaceId))
                is FindWorkspacesByProjectRequest -> WorkspacesResponse(
                    workspaceCatalogService.findByProject(request.projectId)
                )
                is FindWorkspaceMountsRequest -> WorkspaceMountsResponse(
                    workspaceCatalogService.findMounts(request.workspaceId)
                )
                ListWorkersRequest -> {
                    val accessibleWorkerIds = workerAccessService.listAccessible(user)
                        .mapTo(mutableSetOf()) { it.id }
                    WorkersResponse(
                        workerCatalogService.listWorkers()
                            .filter { it.workerId in accessibleWorkerIds }
                    )
                }
                is CreateFilesystemWorkspaceRequest -> WorkspaceResponse(
                    workspaceManagementService.create(request.projectId, request.name)
                )
                is UpdateWorkspaceRequest -> WorkspaceResponse(
                    workspaceManagementService.update(request.workspaceId, request.name)
                )
                is DeleteWorkspaceRequest -> {
                    workspaceManagementService.delete(request.workspaceId)
                    SavedResponse
                }
                is DeleteWorkspaceMountRequest -> {
                    workspaceManagementService.deleteMount(request.mountId)
                    SavedResponse
                }
                is DeleteConversationRequest -> {
                    conversationDomainService.delete(request.conversationId)
                    SavedResponse
                }
                is UpdateConversationDisplayNameRequest -> ConversationResponse(
                    conversationDomainService.updateDisplayName(request.conversationId, request.displayName)
                )
                is UpdateConversationAutoRespondersRequest -> ConversationResponse(
                    conversationDomainService.updateAutoRespondAgentIds(
                        request.conversationId,
                        request.agentDefinitionIds,
                    )
                )
                is UpdateConversationParticipantsRequest -> ConversationResponse(
                    conversationDomainService.updateParticipants(
                        request.conversationId,
                        request.participants,
                    )
                )
                is ForkConversationRequest -> ConversationResponse(conversationDomainService.fork(request.conversationId))
                is RegenerateSuggestedRepliesRequest -> SuggestedRepliesResponse(
                    sourceMessageId = request.sourceMessageId,
                    replies = conversationDomainService.regenerateSuggestedReplies(
                        conversationId = request.conversationId,
                        sourceMessageId = request.sourceMessageId,
                        actorUserId = user.id,
                    ),
                )
                is GetTokenStatsRequest -> TokenStatsResponse(conversationTokenStatsService.getTokenStats(request.conversationId))
                is GetAiUsageReportRequest -> {
                    require(user.role == User.Role.OWNER) { "Only Runtime Owners can inspect installation AI usage" }
                    AiUsageReportResponse(aiUsageReportService.getReport(request.query))
                }
                is EditMessageRequest -> {
                    conversationHistoryRuntimeService.editMessage(
                        actorUser = user,
                        taskId = request.taskId,
                        conversationId = request.conversationId,
                        messageId = request.messageId,
                        newContent = request.newContent,
                    )
                    ConversationResponse(conversationDomainService.findById(request.conversationId))
                }
                is DeleteMessagesRequest -> {
                    conversationHistoryRuntimeService.deleteMessages(
                        actorUser = user,
                        taskId = request.taskId,
                        conversationId = request.conversationId,
                        messageIds = request.messageIds,
                    )
                    ConversationResponse(conversationDomainService.findById(request.conversationId))
                }
                is CompactMessagesRequest -> {
                    conversationHistoryRuntimeService.compactMessages(
                        actorUser = user,
                        taskId = request.taskId,
                        conversationId = request.conversationId,
                        messageIds = request.messageIds,
                        fullSelection = request.fullSelection,
                        strategy = request.strategy,
                    )
                    ConversationResponse(conversationDomainService.findById(request.conversationId))
                }

                ListQuickTextActionsRequest -> QuickTextActionsResponse(
                    quickTextActionService.listActions()
                )

                is RunQuickTextActionRequest -> QuickTextActionResultResponse(
                    quickTextActionService.runAction(request.actionId, request.text, request.interfaceLanguage)
                )

                is SearchConversationsRequest -> {
                    ConversationSearchPageResponse(
                        conversationSearchService.search(user.id, request.search)
                    )
                }

                is MemoryActionRequest -> {
                    runMemoryAction(request.conversationId, request.action)
                    MemoryActionAcceptedResponse()
                }
                is StartLiveVoiceRequest -> liveVoiceApplicationService.start(connectionId, user, request)
                is SubmitLiveVoiceTextRequest -> OperationResultResponse(liveVoiceApplicationService.submit(connectionId, user, request))
                is CloseLiveVoiceRequest -> OperationResultResponse(liveVoiceApplicationService.close(connectionId, user, request.sessionId))
                is SubmitLiveScreenRequest -> OperationResultResponse(liveVoiceApplicationService.submitScreen(connectionId, user, request))
                is SubmitMessageRequest -> OperationResultResponse(
                    conversationRuntimeIngressService.submitMessage(
                        user,
                        request.conversationId,
                        request.message,
                        request.agentDefinitionId,
                        request.delivery,
                    )
                )
                is CancelQueuedMessageRequest -> OperationResultResponse(
                    conversationRuntimeService.cancelQueuedMessage(request.conversationId, request.messageId)
                )
                is ControlConversationRuntimeRequest -> OperationResultResponse(
                    conversationRuntimeService.controlExecution(request.conversationId, request.action)
                )
                is CancelCommandTaskRequest -> OperationResultResponse(
                    conversationRuntimeService.cancelCommandTask(request.conversationId, request.taskId)
                )
                is CancelCommandMonitorRequest -> OperationResultResponse(
                    conversationRuntimeService.cancelCommandMonitor(request.conversationId, request.monitorId)
                )

                ListSlotsRequest -> slotService.catalog(user).let { SlotsResponse(it.slots, it.automaticRequests, it.conversationTitles) }
                is PrepareSlotReclaimRequest -> SlotLeaseResponse(slotService.prepareReclaim(user, request.leaseId))
                is ConfirmSlotReclaimRequest -> SlotLeaseResponse(slotService.confirmReclaim(user, request.leaseId, request.confirmationId))
                is CancelSlotRequest -> SlotRequestResponse(slotService.cancel(user, null, request.requestId))

                GetUserNotificationSummaryRequest -> UserNotificationSummaryResponse(userNotificationService.summary(user.id))
                is ListUserNotificationsRequest -> UserNotificationsResponse(
                    userNotificationService.list(user.id, request.before, request.limit, request.unreadOnly)
                )
                is SetUserNotificationReadRequest -> UserNotificationResponse(userNotificationService.setRead(user.id, request.id, request.read))
                MarkAllUserNotificationsReadRequest -> {
                    userNotificationService.markAllRead(user.id)
                    OperationResultResponse(true)
                }
                is DeleteUserNotificationRequest -> {
                    userNotificationService.delete(user.id, request.id)
                    OperationResultResponse(true)
                }

                is ListConversationPinsRequest -> ConversationPinsResponse(conversationPinService.list(user.id, request.conversationId))
                is GetConversationPinRequest -> ConversationPinResponse(conversationPinService.get(user.id, request.conversationId, request.pinId))
                is CreateConversationPinRequest -> ConversationPinResponse(
                    conversationPinService.create(user.id, request.conversationId, request.text, request.source, request.creationKey)
                )
                is UpdateConversationPinRequest -> ConversationPinResponse(
                    conversationPinService.update(user.id, request.conversationId, request.pinId, request.expectedRevision, request.text)
                )
                is DeleteConversationPinRequest -> {
                    conversationPinService.delete(user.id, request.conversationId, request.pinId, request.expectedRevision)
                    OperationResultResponse(true)
                }
                is ListVisualsRequest -> VisualsResponse(visualService.list(user, request.conversationId))
                is CreateVisualRequest -> VisualResponse(visualService.create(user, request.conversationId, request.visual))
                is UpdateVisualRequest -> VisualResponse(visualService.update(user, request.conversationId, request.visualId, request.update))
                is CloseVisualRequest -> {
                    visualService.close(user, request.conversationId, request.visualId)
                    OperationResultResponse(true)
                }
                is VisualActionRequest -> VisualActionResponse(visualService.act(user, request.conversationId, request.action))

                is GetMemoryActionItemsRequest -> loadMemoryActionItems(request)

                is TranscribeAudioRequest -> transcribeAudio(user, request.recording)
                GetSpeechCaptureAvailabilityRequest ->
                    speechCaptureApplicationService.availability(user)
                is StartSpeechCaptureRequest ->
                    speechCaptureApplicationService.start(speechCaptureOwner, user, request)
                is StopSpeechCaptureRequest ->
                    speechCaptureApplicationService.stop(speechCaptureOwner, request.sessionId)
                is CancelSpeechCaptureRequest -> OperationResultResponse(
                    speechCaptureApplicationService.cancel(speechCaptureOwner, request.sessionId)
                )
                is SynthesizeSpeechRequest -> synthesizeSpeech(request)
                GetRealtimeTranscriptionAvailabilityRequest ->
                    realtimeTranscriptionApplicationService.availability(user)
                GetThreadVoiceSessionAvailabilityRequest ->
                    threadVoiceSessionApplicationService.availability(user)
                is StartThreadVoiceSessionRequest ->
                    threadVoiceSessionApplicationService.start(threadVoiceSessionOwner, user, request) { payload ->
                        sender.send(uuid7(), payload, encoding)
                    }
                is StartRealtimeTranscriptionRequest ->
                    realtimeTranscriptionApplicationService.start(realtimeTranscriptionOwner, user, request) { payload ->
                        sender.send(uuid7(), payload, encoding)
                    }
                is TranslateConversationMessageRequest -> textTranslationApplicationService.translate(user, request)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (request.isUserNotificationOperation()) {
                userNotificationErrorResponse(error)
            } else if (request.isConversationPinOperation()) {
                conversationPinErrorResponse(error)
            } else {
                log.warn(error) { "Remote request failed: ${request::class.simpleName}: ${error.message}" }
                ErrorResponse(
                    error.message ?: "Unknown server error",
                    error::class.simpleName,
                    (error as? SpeechAvailabilityException)?.failure,
                )
            }
        }

        sender.send(requestId, response, encoding)
    }

    private suspend fun observeConversation(
        sender: RemoteSessionSender,
        command: ObserveConversationCommand,
        encoding: RemoteProtocolEncoding,
        authenticatedSession: AuthenticatedRemoteSession,
    ) {
        try {
            sessionAccessGuard.requireConversationRead(authenticatedSession, command.conversationId)
            var liveEventsStarted = false
            val checkpoint = conversationHistoryReadService.eventCheckpoint(command.conversationId)
            val historyReset = command.afterEventSequence?.let { checkpoint - it > 100 || checkpoint < it } == true
            val replayAfter = if (historyReset || command.afterEventSequence == null) checkpoint else command.afterEventSequence
            if (historyReset) sender.send(command.subscriptionId, ConversationReplayCompletedEvent(
                subscriptionId = command.subscriptionId,
                conversationId = command.conversationId,
                cursorSequence = checkpoint,
                historyReset = true,
            ), encoding)
            conversationRuntimeDispatcher.observeConversation(command.conversationId, replayAfter)
                .collect { event ->
                    val currentUser = sessionAccessGuard.requireConversationRead(
                        authenticatedSession,
                        command.conversationId,
                    )
                    when (event) {
                        is ConversationRuntimeEvent.SnapshotUpdated -> Unit
                        is ConversationRuntimeEvent.ReplayCompleted -> {
                            liveEventsStarted = true
                            sender.send(
                                command.subscriptionId,
                                ConversationReplayCompletedEvent(
                                    historyReset = event.historyReset,
                                    subscriptionId = command.subscriptionId,
                                    conversationId = event.conversationId,
                                    cursorSequence = event.cursorSequence,
                                ),
                                encoding,
                            )
                        }
                        is ConversationRuntimeEvent.MessageEmitted -> {
                            val view = conversationHistoryReadService.eventMessage(command.conversationId, event.message) ?: return@collect
                            sender.send(
                                command.subscriptionId,
                                MessageUpsertedEvent(
                                    subscriptionId = command.subscriptionId,
                                    conversationId = event.conversationId,
                                    taskId = event.taskId,
                                    turnId = event.turnId,
                                    message = view.second.message,
                                    historyThreadId = view.first,
                                    historyPosition = view.second.position,
                                    hasMoreContent = event.hasMoreContent || view.second.hasMoreContent,
                                    cursorSequence = event.cursorSequence,
                                ),
                                encoding,
                            )
                            if (liveEventsStarted) {
                                if (event.message.containsUserVisibleError()) {
                                    clientPresentationRegistry.presentError(
                                        userId = currentUser.id,
                                        conversationId = event.conversationId,
                                        eventKey = "message:${event.message.id.value}",
                                    )
                                } else if ((event.message.author as? Conversation.Message.Author.Agent)?.agentDefinitionId !=
                                    com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults.operatorAgentId ||
                                    !liveVoiceApplicationService.hasActiveCall(currentUser.id, event.conversationId)
                                ) {
                                    clientPresentationRegistry.present(currentUser.id, event.message)
                                }
                            }
                        }
                        is ConversationRuntimeEvent.CompactionWaitChanged -> if (liveEventsStarted &&
                            liveVoiceApplicationService.hasActiveCall(currentUser.id, event.conversationId)
                        ) sender.send(command.subscriptionId, ConversationCompactionWaitChangedEvent(
                            command.subscriptionId, event.conversationId, event.taskId, event.waiting,
                        ), encoding)
                        is ConversationRuntimeEvent.HistoryChanged -> sender.send(
                            command.subscriptionId,
                            ConversationHistoryChangedEvent(
                                subscriptionId = command.subscriptionId,
                                conversationId = event.conversationId,
                                taskId = event.taskId,
                                kind = event.kind,
                                cursorSequence = event.cursorSequence,
                            ),
                            encoding,
                        )
                        is ConversationRuntimeEvent.ExecutionCompleted -> sender.send(
                            command.subscriptionId,
                            ConversationExecutionCompletedEvent(
                                subscriptionId = command.subscriptionId,
                                conversationId = event.conversationId,
                                shouldNotifyUser = event.shouldNotifyUser,
                                cursorSequence = event.cursorSequence,
                            ),
                            encoding,
                        )
                        is ConversationRuntimeEvent.AgentResponseCompleted -> if (
                            liveVoiceApplicationService.hasActiveCall(currentUser.id, event.conversationId)
                        ) sender.send(command.subscriptionId, ConversationAgentResponseCompletedEvent(
                            command.subscriptionId, event.conversationId, event.turnId, event.taskId, event.cursorSequence,
                        ), encoding)
                        is ConversationRuntimeEvent.AgentTurnFailed -> if (
                            liveVoiceApplicationService.hasActiveCall(currentUser.id, event.conversationId)
                        ) sender.send(command.subscriptionId, ConversationAgentTurnFailedEvent(
                            command.subscriptionId, event.conversationId, event.turnId, event.taskId, event.reason, event.cursorSequence,
                        ), encoding)
                        is ConversationRuntimeEvent.ExecutionFailed -> {
                            sender.send(
                                command.subscriptionId,
                                ConversationExecutionFailedEvent(
                                    subscriptionId = command.subscriptionId,
                                    conversationId = event.conversationId,
                                    message = event.message,
                                    type = event.failureType,
                                    cursorSequence = event.cursorSequence,
                                ),
                                encoding,
                            )
                            if (liveEventsStarted) {
                                clientPresentationRegistry.presentError(
                                    userId = currentUser.id,
                                    conversationId = event.conversationId,
                                    eventKey = event.cursorSequence
                                        ?.let { "execution:$it" }
                                        ?: timeBucketedPresentationKey(
                                            "execution",
                                            event.failureType.toString(),
                                            event.message,
                                        ),
                                )
                            }
                        }
                    }
                }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.warn(error) { "Remote conversation observation failed: conversation=${command.conversationId.value} error=${error.message}" }
            sender.send(
                command.subscriptionId,
                ConversationExecutionFailedEvent(
                    subscriptionId = command.subscriptionId,
                    conversationId = command.conversationId,
                    message = error.message ?: "Unknown conversation observation error",
                    type = error::class.simpleName,
                    cursorSequence = null,
                ),
                encoding,
            )
            clientPresentationRegistry.presentError(
                userId = authenticatedSession.principal.user.id,
                conversationId = command.conversationId,
                eventKey = timeBucketedPresentationKey(
                    "observation",
                    error::class.simpleName.orEmpty(),
                    error.message.orEmpty(),
                ),
            )
        }
    }

    private suspend fun observeStateSync(
        sender: RemoteSessionSender,
        command: ObserveStateSyncCommand,
        encoding: RemoteProtocolEncoding,
        authenticatedSession: AuthenticatedRemoteSession,
    ) {
        try {
            val user = sessionAccessGuard.requireUser(authenticatedSession)
            remoteAuthorization.authorizeStateQuery(user, command.query)
            when (val query = command.query) {
                is ConversationRuntimeStateQuery -> observeConversationStateSyncSubscription(
                    sender = sender,
                    command = command,
                    encoding = encoding,
                    authenticatedSession = authenticatedSession,
                    subscription = conversationRuntimeStateSyncService.subscribe(query.conversationId),
                )
                SlotsStateQuery -> observeStateSyncSubscription(
                    sender = sender, command = command, encoding = encoding,
                    authenticatedSession = authenticatedSession,
                    subscription = slotService.subscribe(user.id),
                )
                is VisualsStateQuery -> observeStateSyncSubscription(
                    sender = sender, command = command, encoding = encoding,
                    authenticatedSession = authenticatedSession,
                    subscription = visualService.subscribe(query.conversationId),
                )
                is ActiveGenerationStateQuery -> observeStateSyncSubscription(
                    sender = sender,
                    command = command,
                    encoding = encoding,
                    authenticatedSession = authenticatedSession,
                    subscription = activeGenerationStateSyncService.subscribe(query.conversationId),
                )
                is AiRequestActivityStateQuery -> observeStateSyncSubscription(
                    sender = sender, command = command, encoding = encoding,
                    authenticatedSession = authenticatedSession,
                    subscription = aiRequestActivityStateSyncService.subscribe(query.conversationId),
                )
                ConversationTabLayoutStateQuery -> observeStateSyncSubscription(
                    sender = sender,
                    command = command,
                    encoding = encoding,
                    authenticatedSession = authenticatedSession,
                    subscription = conversationTabLayoutStateSyncService.subscribe(user.id),
                )
                is DeclarativeStateRevisionQuery -> observeStateSyncSubscription(
                    sender = sender,
                    command = command,
                    encoding = encoding,
                    authenticatedSession = authenticatedSession,
                    subscription = declarativeStateSyncService.subscribe(query.toDomainKey()),
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.warn(error) { "Remote state observation failed: query=${command.query} error=${error.message}" }
            sender.send(
                command.subscriptionId,
                StateSyncObservationFailedEvent(
                    subscriptionId = command.subscriptionId,
                    query = command.query,
                    message = error.message ?: "Unknown state observation error",
                    type = error::class.simpleName,
                ),
                encoding,
            )
        }
    }

    private suspend fun observeConversationStateSyncSubscription(
        sender: RemoteSessionSender,
        command: ObserveStateSyncCommand,
        encoding: RemoteProtocolEncoding,
        authenticatedSession: AuthenticatedRemoteSession,
        subscription: StateSyncSubscription<Conversation.Id, ConversationRuntimeSnapshot>,
    ) {
        var initial = true
        var lastActivitySignature: RuntimeActivitySignature? = null
        try {
            subscription.invalidations.collect { invalidation ->
                val user = sessionAccessGuard.requireUser(authenticatedSession)
                remoteAuthorization.authorizeStateQuery(user, command.query)
                sender.send(
                    command.subscriptionId,
                    StateSyncInvalidatedEvent(
                        subscriptionId = command.subscriptionId,
                        query = command.query,
                        cursor = invalidation.cursor.toRemote(),
                    ),
                    encoding,
                )
                val snapshot = subscription.snapshot().value
                val activitySignature = snapshot.presentationActivitySignature()
                if (!initial && activitySignature != lastActivitySignature && snapshot.hasPresentableActivity()) {
                    clientPresentationRegistry.presentActivity(
                        userId = user.id,
                        conversationId = snapshot.conversationId,
                        eventKey = "${snapshot.conversationId.value}:${snapshot.revision}",
                    )
                }
                initial = false
                lastActivitySignature = activitySignature
            }
        } finally {
            subscription.close()
        }
    }

    private suspend fun <K : Any, V> observeStateSyncSubscription(
        sender: RemoteSessionSender,
        command: ObserveStateSyncCommand,
        encoding: RemoteProtocolEncoding,
        authenticatedSession: AuthenticatedRemoteSession,
        subscription: StateSyncSubscription<K, V>,
    ) {
        try {
            subscription.invalidations.collect { invalidation ->
                val user = sessionAccessGuard.requireUser(authenticatedSession)
                remoteAuthorization.authorizeStateQuery(user, command.query)
                sender.send(
                    command.subscriptionId,
                    StateSyncInvalidatedEvent(
                        subscriptionId = command.subscriptionId,
                        query = command.query,
                        cursor = invalidation.cursor.toRemote(),
                    ),
                    encoding,
                )
            }
        } finally {
            subscription.close()
        }
    }

    private suspend fun stateSyncSnapshot(
        user: User,
        query: RemoteStateSyncQuery,
    ): StateSyncSnapshotResponse =
        when (query) {
            is ConversationRuntimeStateQuery -> conversationRuntimeStateSyncService.snapshot(query.conversationId).let {
                StateSyncSnapshotResponse(
                    query = query,
                    cursor = it.cursor.toRemote(),
                    state = ConversationRuntimeStatePayload(it.value.projectForRemoteClient()),
                )
            }
            SlotsStateQuery -> slotService.snapshot(user.id).let {
                StateSyncSnapshotResponse(query = query, cursor = it.cursor.toRemote(), state = SlotsStatePayload(it.value.slots, it.value.automaticRequests, it.value.conversationTitles))
            }
            is VisualsStateQuery -> visualService.snapshot(query.conversationId).let {
                StateSyncSnapshotResponse(query = query, cursor = it.cursor.toRemote(), state = VisualsStatePayload(it.value))
            }
            is ActiveGenerationStateQuery -> activeGenerationStateSyncService.snapshot(query.conversationId).let {
                StateSyncSnapshotResponse(
                    query = query,
                    cursor = it.cursor.toRemote(),
                    state = ActiveGenerationStatePayload(it.value),
                )
            }
            is AiRequestActivityStateQuery -> aiRequestActivityStateSyncService.snapshot(query.conversationId).let {
                StateSyncSnapshotResponse(query = query, cursor = it.cursor.toRemote(), state = AiRequestActivityStatePayload(it.value))
            }
            ConversationTabLayoutStateQuery -> conversationTabLayoutStateSyncService.snapshot(user.id).let {
                StateSyncSnapshotResponse(
                    query = query,
                    cursor = it.cursor.toRemote(),
                    state = ConversationTabLayoutStatePayload(
                        filterConversationTabLayout(user, it.value),
                    ),
                )
            }
            is DeclarativeStateRevisionQuery -> declarativeStateSyncService.snapshot(query.toDomainKey()).let {
                StateSyncSnapshotResponse(
                    query = query,
                    cursor = it.cursor.toRemote(),
                    state = DeclarativeStateRevisionPayload,
                )
            }
        }

    private suspend fun filterConversationTabLayout(
        user: User,
        layout: ConversationTabLayout,
    ): ConversationTabLayout {
        val readableProjectIds = remoteAuthorization.readableProjectIds(user)
        return layout.copy(
            conversationIds = layout.conversationIds.filter { conversationId ->
                val conversation = conversationDomainService.findById(conversationId)
                conversation != null &&
                    conversation.projectId in readableProjectIds &&
                    Conversation.Participant.User(user.id) in conversation.participants
            }
        )
    }

    private suspend fun handleSynthesizeSpeechStream(
        sender: RemoteSessionSender,
        requestId: String,
        command: SynthesizeSpeechStreamCommand,
        encoding: RemoteProtocolEncoding,
    ) {
        try {
            log.info {
                "Remote speech synthesis stream requested: stream=${command.streamId} " +
                    "textChars=${command.text.length} tone=${command.tone}"
            }
            sender.send(
                requestId,
                SpeechSynthesisStartedEvent(
                    streamId = command.streamId,
                    mediaType = "audio/pcm",
                    fileExtension = "pcm",
                    sampleRate = OPENAI_TTS_PCM_SAMPLE_RATE,
                    channels = OPENAI_TTS_PCM_CHANNELS,
                    bitsPerSample = OPENAI_TTS_PCM_BITS_PER_SAMPLE,
                ),
                encoding,
            )

            var sequenceNumber = 0
            ttsService.streamSpeechPcm(command.text, command.tone).collect { chunk ->
                sender.send(
                    requestId,
                    SpeechSynthesisChunkEvent(command.streamId, sequenceNumber++, chunk.data),
                    encoding,
                )
            }

            log.info {
                "Remote speech synthesis stream completed: stream=${command.streamId} chunks=$sequenceNumber"
            }
            sender.send(requestId, SpeechSynthesisCompletedEvent(command.streamId), encoding)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.warn(error) { "Remote speech synthesis stream failed: stream=${command.streamId} error=${error.message}" }
            sender.send(requestId, SpeechSynthesisFailedEvent(command.streamId, error.message ?: "Unknown TTS error"), encoding)
        }
    }

    private suspend fun transcribeAudio(
        user: User,
        recording: RemoteAudioRecording,
    ): AudioTranscriptionResponse {
        speechCaptureApplicationService.requireTranscriptionRoute(user)
        require(recording.chunks.isNotEmpty()) { "Audio recording has no chunks" }

        val audioBytes = ByteArrayOutputStream().use { output ->
            recording.chunks
                .sortedBy { it.sequenceNumber }
                .forEach { chunk ->
                    output.write(chunk.data)
                }
            output.toByteArray()
        }

        log.info {
            "Remote audio transcription requested: session=${recording.sessionId} " +
                "chunks=${recording.chunks.size} bytes=${audioBytes.size} format=${recording.format}"
        }

        val text = sttService.transcribe(
            audioData = audioBytes,
            format = recording.format,
        ).trim()

        log.info {
            "Remote audio transcription completed: session=${recording.sessionId} textChars=${text.length}"
        }

        return AudioTranscriptionResponse(text)
    }

    private suspend fun synthesizeSpeech(request: SynthesizeSpeechRequest): SpeechSynthesisResponse {
        log.info {
            "Remote speech synthesis requested: textChars=${request.text.length} tone=${request.tone}"
        }
        val audioFile = ttsService.generateSpeech(request.text, request.tone)
            ?: return SpeechSynthesisResponse(ByteArray(0), "audio/wav", "wav")
        return try {
            val audioData = audioFile.readBytes()
            log.info {
                "Remote speech synthesis completed: textChars=${request.text.length} bytes=${audioData.size}"
            }
            SpeechSynthesisResponse(audioData, "audio/wav", "wav")
        } finally {
            audioFile.delete()
        }
    }

    private suspend fun runMemoryAction(
        conversationId: com.gromozeka.domain.model.Conversation.Id,
        action: MemoryAction,
    ) {
        when (action) {
            MemoryAction.REMEMBER_THREAD -> conversationRuntimeService.rememberCurrentThread(conversationId)
            MemoryAction.CONSOLIDATE -> conversationRuntimeService.consolidateCurrentMemory(conversationId)
            MemoryAction.REPAIR -> conversationRuntimeService.repairCurrentMemory(conversationId)
            MemoryAction.MAINTAIN_ENTITIES -> conversationRuntimeService.maintainMemoryEntities(conversationId)
            MemoryAction.APPLY_RETENTION -> conversationRuntimeService.applyCurrentMemoryRetention(conversationId)
        }
    }

    private suspend fun loadMemoryActionItems(request: GetMemoryActionItemsRequest): MemoryActionItemsResponse {
        val conversation = conversationDomainService.findById(request.conversationId)
            ?: error("Conversation not found: ${request.conversationId.value}")
        val namespace = MemoryNamespace.forProject(conversation.projectId)
        val snapshot = memoryStore.loadNamespaceSnapshot(namespace)
        val nonArchivedActionItems = snapshot.actionItems.filter { it.archivedAt == null }
        val visibleActionItems = nonArchivedActionItems
            .filter { request.includeClosed || it.status !in closedMemoryActionItemStatuses }
            .sortedWith(
                compareBy<MemoryActionItem> { it.status.memoryActionItemStatusRank() }
                    .thenBy { it.priority.memoryActionItemPriorityRank() }
                    .thenByDescending { it.updatedAt }
                    .thenBy { it.title.lowercase() }
            )

        log.info {
            "Remote memory actionItems loaded: conversation=${request.conversationId.value} namespace=${namespace.value} " +
                "includeClosed=${request.includeClosed} visible=${visibleActionItems.size} total=${nonArchivedActionItems.size}"
        }

        return MemoryActionItemsResponse(
            revision = visibleActionItems.memoryActionItemRevision(),
            counts = MemoryActionItemCounts(
                open = nonArchivedActionItems.count { it.status == MemoryActionItem.Status.OPEN },
                inProgress = nonArchivedActionItems.count { it.status == MemoryActionItem.Status.IN_PROGRESS },
                blocked = nonArchivedActionItems.count { it.status == MemoryActionItem.Status.BLOCKED },
                done = nonArchivedActionItems.count { it.status == MemoryActionItem.Status.DONE },
                cancelled = nonArchivedActionItems.count { it.status == MemoryActionItem.Status.CANCELLED },
            ),
            actionItems = visibleActionItems,
        )
    }

    private fun List<MemoryActionItem>.memoryActionItemRevision(): String {
        val json = memoryActionItemRevisionJson.encodeToString(ListSerializer(MemoryActionItem.serializer()), this)
        val digest = MessageDigest.getInstance("SHA-256").digest(json.encodeToByteArray())
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    private companion object {
        const val SESSION_CLEANUP_TIMEOUT_MILLIS = 30_000L
        const val AUTHENTICATION_RECHECK_INTERVAL_MILLIS = 30_000L
        const val MAX_PERSONAL_ACCESS_TOKEN_LIFETIME_DAYS = 3_650
        val closedMemoryActionItemStatuses = setOf(MemoryActionItem.Status.DONE, MemoryActionItem.Status.CANCELLED)
        const val OPENAI_TTS_PCM_SAMPLE_RATE = 24_000
        const val OPENAI_TTS_PCM_CHANNELS = 1
        const val OPENAI_TTS_PCM_BITS_PER_SAMPLE = 16
    }
}

private fun DeclarativeStateRevisionQuery.toDomainKey(): DeclarativeStateKey =
    DeclarativeStateKey(
        resource = DeclarativeStateResource.valueOf(resource.name),
        scopeId = scopeId,
    )

private fun McpServer.toRemoteView(): RemoteMcpServerView {
    val environmentVariables = when (val transport = config.transport) {
        is McpServerTransport.Stdio -> transport.environment.keys
        is McpServerTransport.BundledStdio -> transport.environment.keys
        is McpServerTransport.StreamableHttp -> emptySet()
    }
    val httpHeaders = (config.transport as? McpServerTransport.StreamableHttp)
        ?.headers
        ?.keys
        .orEmpty()
    val redactedTransport = when (val transport = config.transport) {
        is McpServerTransport.Stdio -> transport.copy(environment = emptyMap())
        is McpServerTransport.BundledStdio -> transport.copy(environment = emptyMap())
        is McpServerTransport.StreamableHttp -> transport.copy(headers = emptyMap())
    }
    return RemoteMcpServerView(
        server = copy(config = config.copy(transport = redactedTransport)),
        configuredEnvironmentVariables = environmentVariables,
        configuredHttpHeaders = httpHeaders,
    )
}

private data class RuntimeActivitySignature(
    val activeTaskId: String?,
    val toolExecutions: List<String>,
    val memoryOperations: List<String>,
    val commandTasks: List<String>,
    val commandMonitors: List<String>,
    val lastTraceSequence: Long?,
)

private fun ConversationRuntimeSnapshot.presentationActivitySignature(): RuntimeActivitySignature =
    RuntimeActivitySignature(
        activeTaskId = activeTask?.id?.value,
        toolExecutions = toolExecutions.map {
            "${it.toolCallId.value}:${it.status}:${it.isError}"
        },
        memoryOperations = memoryOperations.map {
            val progress = it.progress
            "${it.runId.value}:${it.status}:${progress?.completedUnits}:${progress?.failedUnits}:${progress?.currentUnitLabel}"
        },
        commandTasks = commandTasks.map {
            "${it.id.value}:${it.status}:${it.outputBytes}:${it.exitCode}"
        },
        commandMonitors = commandMonitors.map {
            "${it.id.value}:${it.status}:${it.outputBytes}:${it.eventCount}:${it.exitCode}"
        },
        lastTraceSequence = trace.lastOrNull()?.sequence,
    )

private fun ConversationRuntimeSnapshot.hasPresentableActivity(): Boolean =
    state != null ||
        activeTask != null ||
        toolExecutions.any { it.status == ConversationRuntimeToolExecution.Status.RUNNING } ||
        memoryOperations.any { it.status == MemoryRun.Status.QUEUED || it.status == MemoryRun.Status.RUNNING } ||
        commandTasks.any { it.status == CommandTask.Status.WORKING } ||
        commandMonitors.any { it.status == CommandMonitor.Status.WORKING }

private fun Conversation.Message.containsUserVisibleError(): Boolean =
    error != null || content.any { item ->
        when (item) {
            is Conversation.Message.ContentItem.System ->
                item.level == Conversation.Message.ContentItem.System.SystemLevel.ERROR
            is Conversation.Message.ContentItem.ToolResult -> item.isError
            else -> false
        }
    }

private fun timeBucketedPresentationKey(vararg parts: String): String =
    parts.joinToString(":") + ":${Clock.System.now().toEpochMilliseconds() / PRESENTATION_ERROR_BUCKET_MILLIS}"

private const val PRESENTATION_ERROR_BUCKET_MILLIS = 5_000L

private fun StateSyncCursor.toRemote(): RemoteStateSyncCursor = RemoteStateSyncCursor(
    sourceEpoch = sourceEpoch,
    streamEpoch = streamEpoch,
    generation = generation,
)

private fun com.gromozeka.domain.model.PersonalAccessToken.toPersonalAccessTokenView() =
    PersonalAccessTokenView(
        id = id,
        name = name,
        tokenPrefix = tokenPrefix,
        scopes = scopes,
        createdAt = createdAt,
        expiresAt = expiresAt,
        lastUsedAt = lastUsedAt,
        revokedAt = revokedAt,
    )

internal suspend fun <T> String.usePasswordChars(block: suspend (CharArray) -> T): T {
    val password = toCharArray()
    return try {
        block(password)
    } finally {
        password.fill('\u0000')
    }
}

private class RemoteSessionSender(
    private val session: ServerSocketConnection,
) {
    private val mutex = Mutex()

    suspend fun send(
        id: String,
        payload: ServerPayload,
        encoding: RemoteProtocolEncoding,
    ) {
        val envelope = GromozekaServerEnvelope(id, payload)
        mutex.withLock {
            when (encoding) {
                RemoteProtocolEncoding.CBOR -> session.send(ServerSocketMessage.Binary(RemoteProtocolCodec.encodeServerBinary(envelope)))
                RemoteProtocolEncoding.JSON -> session.send(ServerSocketMessage.Text(RemoteProtocolCodec.encodeServerText(envelope)))
            }
        }
    }
}

private fun MemoryActionItem.Status.memoryActionItemStatusRank(): Int =
    when (this) {
        MemoryActionItem.Status.BLOCKED -> 0
        MemoryActionItem.Status.IN_PROGRESS -> 1
        MemoryActionItem.Status.OPEN -> 2
        MemoryActionItem.Status.DONE -> 3
        MemoryActionItem.Status.CANCELLED -> 4
    }

private fun MemoryActionItem.Priority.memoryActionItemPriorityRank(): Int =
    when (this) {
        MemoryActionItem.Priority.HIGH -> 0
        MemoryActionItem.Priority.NORMAL -> 1
        MemoryActionItem.Priority.LOW -> 2
    }

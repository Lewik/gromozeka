package com.gromozeka.server

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AgentSkill
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.Prompt
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.Workspace
import com.gromozeka.domain.model.WorkspaceMount
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.AgentSkillDomainService
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.ProjectAccessDeniedException
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.PromptDomainService
import com.gromozeka.domain.service.WorkspaceDomainService
import com.gromozeka.remote.protocol.*
import org.springframework.stereotype.Service

@Service
class GromozekaRemoteAuthorization(
    private val projectAccessService: ProjectAccessService,
    private val conversationService: ConversationDomainService,
    private val agentService: AgentDomainService,
    private val promptService: PromptDomainService,
    private val skillService: AgentSkillDomainService,
    private val workspaceService: WorkspaceDomainService,
) {
    suspend fun authorize(
        user: User,
        request: ClientRequest,
    ) {
        when (request) {
            GetTelegramSettingsRequest,
            is ProbeTelegramBotRequest,
            is SaveTelegramConnectionRequest,
            is GetTelegramProfileRequest,
            is UpdateTelegramProfileRequest,
            GetSettingsRequest,
            is SaveSettingsRequest,
            is SaveAiCatalogRequest,
            is GetAiUsageReportRequest,
            ListMcpServersRequest,
            is CreateMcpServerRequest,
            is UpdateMcpServerRequest,
            is RefreshMcpServerRequest,
            is TestBrowserUseRequest,
            is DeleteMcpServerRequest,
            ListUsersRequest,
            is ListSecurityAuditEventsRequest,
            is CreateUserRequest,
            is UpdateUserRequest,
            is ResetUserPasswordRequest,
            -> requireServerOwner(user)

            ListPersonalAccessTokensRequest,
            GetMessageDeliveryModeRequest,
            is SetMessageDeliveryModeRequest,
            GetTranslationsRequest,
            is GetTranslationPackageRequest,
            is SaveTranslationPackageRequest,
            is DeleteTranslationPackageRequest,
            is SelectTranslationRequest,
            is SynchronizeTranslationsRequest,
            is CreatePersonalAccessTokenRequest,
            is RevokePersonalAccessTokenRequest,
            is GetAiUserCredentialStatusRequest,
            is ConfigureAiUserCredentialRequest,
            is RemoveAiUserCredentialRequest,
            ListNamedSecretsRequest,
            is SaveNamedSecretRequest,
            is DeleteNamedSecretRequest,
            GetAiCatalogRequest,
            is GetAiSubscriptionQuotaRequest,
            ListUserDirectoryRequest,
            GetRuntimeCatalogTemplatesRequest,
            GetDefaultAgentRequest,
            CountAgentsRequest,
            is FindRecentProjectsRequest,
            FindProjectsRequest,
            GetConversationTabLayoutRequest,
            GetConversationUnreadStateRequest,
            is SearchConversationsRequest,
            ListQuickTextActionsRequest,
            is RunQuickTextActionRequest,
            is TranscribeAudioRequest,
            GetSpeechCaptureAvailabilityRequest,
            is StartSpeechCaptureRequest,
            is StopSpeechCaptureRequest,
            is CancelSpeechCaptureRequest,
            is SynthesizeSpeechRequest,
            GetRealtimeTranscriptionAvailabilityRequest,
            GetThreadVoiceSessionAvailabilityRequest,
            is SubmitLiveVoiceTextRequest,
            is CloseLiveVoiceRequest,
            is SubmitLiveScreenRequest,
            is StartRealtimeTranscriptionRequest,
            is CreateProjectRequest,
            ListWorkersRequest,
            -> Unit

            is FindAgentRequest ->
                requireAgent(user, request.agentId, ProjectPermission.READ)

            is GetAgentToolCatalogRequest -> {
                if (request.projectId == null) requireServerOwner(user)
                else requireScope(user, request.projectId, ProjectPermission.READ)
            }

            is FindAgentsRequest ->
                request.projectId?.let {
                    projectAccessService.requirePermission(user.id, it, ProjectPermission.READ)
                }

            is CreateAgentRequest ->
                requireScope(user, request.projectId, ProjectPermission.WRITE)

            is DuplicateAgentRequest -> {
                requireAgent(user, request.sourceAgentId, ProjectPermission.READ)
                requireScope(user, request.projectId, ProjectPermission.WRITE)
            }

            is UpdateAgentRequest ->
                requireAgent(user, request.agentId, ProjectPermission.WRITE)

            is DeleteAgentRequest ->
                requireAgent(user, request.agentId, ProjectPermission.WRITE)

            is FindAgentSkillsRequest ->
                projectAccessService.requirePermission(
                    user.id,
                    request.projectId,
                    ProjectPermission.READ,
                )

            is FindAgentSkillRequest ->
                requireSkill(user, request.skillId, ProjectPermission.READ)

            is ImportAgentSkillRequest ->
                projectAccessService.requirePermission(
                    user.id,
                    request.projectId,
                    ProjectPermission.WRITE,
                )

            is ExportAgentSkillRequest ->
                requireSkill(user, request.skillId, ProjectPermission.READ)

            is ReanalyzeAgentSkillMaterializationRequest ->
                requireSkill(user, request.skillId, ProjectPermission.WRITE)

            is SetAgentSkillMaterializationPlanRequest ->
                requireSkill(user, request.skillId, ProjectPermission.WRITE)

            is DeleteAgentSkillRequest ->
                requireSkill(user, request.skillId, ProjectPermission.WRITE)

            is FindPromptRequest ->
                requirePrompt(user, request.promptId, ProjectPermission.READ)

            is FindPromptsRequest ->
                request.projectId?.let {
                    projectAccessService.requirePermission(user.id, it, ProjectPermission.READ)
                }

            is CreatePromptRequest ->
                requireScope(user, request.projectId, ProjectPermission.WRITE)

            is UpdatePromptRequest ->
                requirePrompt(user, request.promptId, ProjectPermission.WRITE)

            is DeletePromptRequest ->
                requirePrompt(user, request.promptId, ProjectPermission.WRITE)

            is UpdateProjectRequest ->
                projectAccessService.requirePermission(
                    user.id,
                    request.projectId,
                    ProjectPermission.WRITE,
                )

            is DeleteProjectRequest ->
                projectAccessService.requirePermission(
                    user.id,
                    request.projectId,
                    ProjectPermission.ADMIN,
                )

            is ListProjectMembershipsRequest ->
                projectAccessService.requirePermission(
                    user.id,
                    request.projectId,
                    ProjectPermission.READ,
                )

            is SetProjectMembershipRequest,
            is RemoveProjectMembershipRequest,
            -> {
                val projectId = when (request) {
                    is SetProjectMembershipRequest -> request.projectId
                    is RemoveProjectMembershipRequest -> request.projectId
                    else -> error("Unreachable project membership request")
                }
                projectAccessService.requirePermission(
                    user.id,
                    projectId,
                    ProjectPermission.ADMIN,
                )
            }

            is FindProjectByIdRequest,
            is UpdateProjectLastUsedRequest,
            -> {
                val projectId = when (request) {
                    is FindProjectByIdRequest -> request.projectId
                    is UpdateProjectLastUsedRequest -> request.projectId
                    else -> error("Unreachable project request")
                }
                projectAccessService.requirePermission(user.id, projectId, ProjectPermission.READ)
            }

            // Personal slot ownership is checked again by the application service using this actor.
            ListSlotsRequest, is PrepareSlotReclaimRequest, is ConfirmSlotReclaimRequest, is CancelSlotRequest -> Unit
            is PullStateSyncRequest -> authorizeStateQuery(user, request.query)

            is CreateConversationWithCopiedPinsRequest -> {
                val source = requireConversation(user, request.sourceConversationId, ProjectPermission.READ)
                if (source.projectId != request.projectId) throw ProjectAccessDeniedException()
                projectAccessService.requirePermission(user.id, request.projectId, ProjectPermission.WRITE)
            }

            is CreateConversationRequest,
            is FindConversationsByProjectRequest,
            is FindWorkspacesByProjectRequest,
            -> {
                val projectId = when (request) {
                    is CreateConversationRequest -> request.projectId
                    is FindConversationsByProjectRequest -> request.projectId
                    is FindWorkspacesByProjectRequest -> request.projectId
                    else -> error("Unreachable project resource request")
                }
                val permission = if (request is CreateConversationRequest) {
                    ProjectPermission.WRITE
                } else {
                    ProjectPermission.READ
                }
                projectAccessService.requirePermission(user.id, projectId, permission)
            }

            is CreateFilesystemWorkspaceRequest ->
                projectAccessService.requirePermission(
                    user.id,
                    request.projectId,
                    ProjectPermission.WRITE,
                )

            GetUserNotificationSummaryRequest,
            is ListUserNotificationsRequest,
            is SetUserNotificationReadRequest,
            MarkAllUserNotificationsReadRequest,
            is DeleteUserNotificationRequest,
            -> Unit

            is FindConversationRequest,
            is GetProjectRequest,
            is OpenConversationTabRequest,
            is CloseConversationTabRequest,
            is MoveConversationTabRequest,
            is MarkConversationReadRequest,
            is GetTokenStatsRequest,
            is GetMemoryActionItemsRequest,
            is ListVisualsRequest,
            is ListConversationPinsRequest,
            is GetConversationPinRequest,
            is TranslateConversationMessageRequest,
            -> requireConversation(
                user,
                request.conversationId(),
                ProjectPermission.READ,
            )

            is EditMessageRequest -> requireConversation(user, request.conversationId(), ProjectPermission.WRITE).also {
                require(it.externalChannel == null) { "Manage messages through the connected external channel; detach it before editing history" }
            }

            is DeleteConversationRequest,
            is UpdateConversationAutoRespondersRequest,
            is RegenerateSuggestedRepliesRequest,
            is DeleteMessagesRequest,
            is CompactMessagesRequest,
            is MemoryActionRequest,
            -> requireConversation(user, request.conversationId(), ProjectPermission.WRITE).also {
                require(it.externalChannel == null) { "Manage messages through the connected external channel; detach it before editing history" }
            }

            is UpdateConversationDisplayNameRequest,
            is UpdateConversationParticipantsRequest,
            is ForkConversationRequest,
            is SubmitMessageRequest,
            is StartThreadVoiceSessionRequest,
            is StartLiveVoiceRequest,
            is CancelQueuedMessageRequest,
            is ControlConversationRuntimeRequest,
            is CancelCommandTaskRequest,
            is CancelCommandMonitorRequest,
            is CreateVisualRequest,
            is UpdateVisualRequest,
            is CloseVisualRequest,
            is VisualActionRequest,
            is CreateConversationPinRequest,
            is UpdateConversationPinRequest,
            is DeleteConversationPinRequest,
            -> requireConversation(
                user,
                request.conversationId(),
                ProjectPermission.WRITE,
            )

            is FindWorkspaceRequest,
            is FindWorkspaceMountsRequest,
            -> requireWorkspace(
                user,
                request.workspaceId(),
                ProjectPermission.READ,
            )

            is UpdateWorkspaceRequest ->
                requireWorkspace(user, request.workspaceId, ProjectPermission.WRITE)

            is DeleteWorkspaceRequest ->
                requireWorkspace(user, request.workspaceId, ProjectPermission.ADMIN)

            is DeleteWorkspaceMountRequest -> {
                requireMount(user, request.mountId, ProjectPermission.ADMIN)
            }
        }
    }

    suspend fun requireConversation(
        user: User,
        conversationId: Conversation.Id,
        permission: ProjectPermission,
    ): Conversation {
        val conversation = conversationService.findById(conversationId)
            ?: throw ProjectAccessDeniedException()
        projectAccessService.requirePermission(user.id, conversation.projectId, permission)
        if (Conversation.Participant.User(user.id) !in conversation.participants) {
            throw ProjectAccessDeniedException()
        }
        return conversation
    }

    suspend fun readableProjectIds(user: User): Set<Project.Id> =
        projectAccessService.findAll(user.id).mapTo(mutableSetOf(), Project::id)

    suspend fun authorizeStateQuery(
        user: User,
        query: RemoteStateSyncQuery,
    ) {
        when (query) {
            ConversationTabLayoutStateQuery, SlotsStateQuery -> Unit
            is ConversationRuntimeStateQuery ->
                requireConversation(user, query.conversationId, ProjectPermission.READ)
            is VisualsStateQuery ->
                requireConversation(user, query.conversationId, ProjectPermission.READ)
            is ActiveGenerationStateQuery ->
                requireConversation(user, query.conversationId, ProjectPermission.READ)
            is AiRequestActivityStateQuery ->
                requireConversation(user, query.conversationId, ProjectPermission.READ)
            is DeclarativeStateRevisionQuery -> authorizeDeclarativeStateQuery(user, query)
        }
    }

    private suspend fun authorizeDeclarativeStateQuery(
        user: User,
        query: DeclarativeStateRevisionQuery,
    ) {
        when (query.resource) {
            RemoteDeclarativeStateResource.SETTINGS,
            RemoteDeclarativeStateResource.MCP_SERVERS,
            RemoteDeclarativeStateResource.USERS,
            -> requireServerOwner(user)

            RemoteDeclarativeStateResource.PROJECT_CONVERSATIONS,
            RemoteDeclarativeStateResource.PROJECT_WORKSPACES,
            RemoteDeclarativeStateResource.PROJECT_AGENT_SKILLS,
            RemoteDeclarativeStateResource.PROJECT_MEMBERSHIPS,
            -> projectAccessService.requirePermission(
                user.id,
                Project.Id(requireNotNull(query.scopeId)),
                ProjectPermission.READ,
            )

            RemoteDeclarativeStateResource.CONVERSATION_UNREAD_STATE,
            RemoteDeclarativeStateResource.USER_NOTIFICATIONS,
            RemoteDeclarativeStateResource.TRANSLATIONS,
            RemoteDeclarativeStateResource.MESSAGE_DELIVERY_PREFERENCE,
            ->
                if (query.scopeId != user.id.value) throw ProjectAccessDeniedException()

            RemoteDeclarativeStateResource.CONVERSATION_PINS -> requireConversation(
                user,
                Conversation.Id(query.scopeId?.takeIf { it.isNotBlank() } ?: throw ProjectAccessDeniedException()),
                ProjectPermission.READ,
            )

            RemoteDeclarativeStateResource.WORKSPACE_MOUNTS -> requireWorkspace(
                user,
                Workspace.Id(requireNotNull(query.scopeId)),
                ProjectPermission.READ,
            )

            RemoteDeclarativeStateResource.PROJECTS,
            RemoteDeclarativeStateResource.AGENTS,
            RemoteDeclarativeStateResource.PROMPTS,
            RemoteDeclarativeStateResource.AI_CATALOG,
            RemoteDeclarativeStateResource.WORKERS,
            RemoteDeclarativeStateResource.USER_DIRECTORY,
            RemoteDeclarativeStateResource.QUICK_TEXT_ACTIONS,
            -> Unit
        }
    }

    private suspend fun requireAgent(
        user: User,
        agentId: AgentDefinition.Id,
        permission: ProjectPermission,
    ) {
        val agent = agentService.findById(agentId) ?: throw ProjectAccessDeniedException()
        requireScope(user, agent.projectId, permission)
    }

    private suspend fun requirePrompt(
        user: User,
        promptId: Prompt.Id,
        permission: ProjectPermission,
    ) {
        val prompt = promptService.findById(promptId) ?: throw ProjectAccessDeniedException()
        requireScope(user, prompt.projectId, permission)
    }

    private suspend fun requireSkill(
        user: User,
        skillId: AgentSkill.Id,
        permission: ProjectPermission,
    ) {
        val skill = skillService.findById(skillId) ?: throw ProjectAccessDeniedException()
        projectAccessService.requirePermission(user.id, skill.projectId, permission)
    }

    private suspend fun requireWorkspace(
        user: User,
        workspaceId: Workspace.Id,
        permission: ProjectPermission,
    ) {
        val workspace = workspaceService.findById(workspaceId) ?: throw ProjectAccessDeniedException()
        projectAccessService.requirePermission(user.id, workspace.projectId, permission)
    }

    private suspend fun requireMount(
        user: User,
        mountId: WorkspaceMount.Id,
        permission: ProjectPermission,
    ) {
        val mount = workspaceService.findMount(mountId) ?: throw ProjectAccessDeniedException()
        requireWorkspace(user, mount.workspaceId, permission)
    }

    private suspend fun requireScope(
        user: User,
        projectId: Project.Id?,
        permission: ProjectPermission,
    ) {
        if (projectId == null) {
            if (permission != ProjectPermission.READ) {
                requireServerOwner(user)
            }
        } else {
            projectAccessService.requirePermission(user.id, projectId, permission)
        }
    }

    private fun requireServerOwner(user: User) {
        if (user.role != User.Role.OWNER) {
            throw ProjectAccessDeniedException()
        }
    }
}

private fun ClientRequest.conversationId(): Conversation.Id = when (this) {
    is FindConversationRequest -> conversationId
    is GetProjectRequest -> conversationId
    is OpenConversationTabRequest -> conversationId
    is CloseConversationTabRequest -> conversationId
    is MoveConversationTabRequest -> conversationId
    is MarkConversationReadRequest -> conversationId
    is DeleteConversationRequest -> conversationId
    is UpdateConversationDisplayNameRequest -> conversationId
    is UpdateConversationParticipantsRequest -> conversationId
    is UpdateConversationAutoRespondersRequest -> conversationId
    is ForkConversationRequest -> conversationId
    is RegenerateSuggestedRepliesRequest -> conversationId
    is GetTokenStatsRequest -> conversationId
    is EditMessageRequest -> conversationId
    is DeleteMessagesRequest -> conversationId
    is CompactMessagesRequest -> conversationId
    is MemoryActionRequest -> conversationId
    is GetMemoryActionItemsRequest -> conversationId
    is SubmitMessageRequest -> conversationId
    is StartThreadVoiceSessionRequest -> conversationId
    is StartLiveVoiceRequest -> conversationId
    is TranslateConversationMessageRequest -> conversationId
    is CancelQueuedMessageRequest -> conversationId
    is ControlConversationRuntimeRequest -> conversationId
    is CancelCommandTaskRequest -> conversationId
    is CancelCommandMonitorRequest -> conversationId
    is ListConversationPinsRequest -> conversationId
    is GetConversationPinRequest -> conversationId
    is CreateConversationPinRequest -> conversationId
    is UpdateConversationPinRequest -> conversationId
    is DeleteConversationPinRequest -> conversationId
    is ListVisualsRequest -> conversationId
    is CreateVisualRequest -> conversationId
    is UpdateVisualRequest -> conversationId
    is CloseVisualRequest -> conversationId
    is VisualActionRequest -> conversationId
    else -> error("Request does not address a conversation: ${this::class.simpleName}")
}

private fun ClientRequest.workspaceId(): Workspace.Id = when (this) {
    is FindWorkspaceRequest -> workspaceId
    is FindWorkspaceMountsRequest -> workspaceId
    else -> error("Request does not address a workspace: ${this::class.simpleName}")
}

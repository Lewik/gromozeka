package com.gromozeka.server

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectMembership
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.mcp.McpServerId
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.AgentSkillDomainService
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.ProjectAccessDeniedException
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.PromptDomainService
import com.gromozeka.domain.service.WorkspaceDomainService
import com.gromozeka.remote.protocol.FindConversationRequest
import com.gromozeka.remote.protocol.GetAiCatalogRequest
import com.gromozeka.remote.protocol.GetAiSubscriptionQuotaRequest
import com.gromozeka.remote.protocol.ListProjectMembershipsRequest
import com.gromozeka.remote.protocol.ListMcpServersRequest
import com.gromozeka.remote.protocol.ListSecurityAuditEventsRequest
import com.gromozeka.remote.protocol.ListUsersRequest
import com.gromozeka.remote.protocol.MoveConversationTabRequest
import com.gromozeka.remote.protocol.ConversationRuntimeStateQuery
import com.gromozeka.remote.protocol.ActiveGenerationStateQuery
import com.gromozeka.remote.protocol.ConversationTabLayoutStateQuery
import com.gromozeka.remote.protocol.DeclarativeStateRevisionQuery
import com.gromozeka.remote.protocol.RemoteDeclarativeStateResource
import com.gromozeka.remote.protocol.PullStateSyncRequest
import com.gromozeka.remote.protocol.RemoteStateSyncCursor
import com.gromozeka.remote.protocol.RemoveProjectMembershipRequest
import com.gromozeka.remote.protocol.SetProjectMembershipRequest
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.TestBrowserUseRequest
import com.gromozeka.remote.protocol.UpdateConversationDisplayNameRequest
import com.gromozeka.remote.protocol.UpdateProjectRequest
import kotlinx.coroutines.runBlocking
import kotlin.time.Instant
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertFailsWith

class GromozekaRemoteAuthorizationTest {
    @Test
    fun `AI activity requires conversation membership and project read access`() = runBlocking<Unit> {
        val user = testUser()
        val conversation = testConversation()
        val query = com.gromozeka.remote.protocol.AiRequestActivityStateQuery(conversation.id)
        val request = PullStateSyncRequest(query, RemoteStateSyncCursor("server", 1, 0))
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation)
        authorization.authorize(user, request)
        Mockito.verify(projectAccessService).requirePermission(user.id, conversation.projectId, ProjectPermission.READ)
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation.copy(
            participants = setOf(Conversation.Participant.User(User.Id("other")))))
        assertFailsWith<ProjectAccessDeniedException> { authorization.authorize(user, request) }
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(null)
        assertFailsWith<ProjectAccessDeniedException> { authorization.authorize(user, request) }
    }

    @Test
    fun `delivery preference is personal for both members and owners`() = runBlocking<Unit> {
        for (role in listOf(User.Role.MEMBER, User.Role.OWNER)) {
            val user = testUser(role)
            authorization.authorize(user, com.gromozeka.remote.protocol.GetMessageDeliveryModeRequest)
            authorization.authorize(user, com.gromozeka.remote.protocol.SetMessageDeliveryModeRequest(
                com.gromozeka.domain.model.MessageDelivery.QUEUE))
            val own = PullStateSyncRequest(DeclarativeStateRevisionQuery(
                RemoteDeclarativeStateResource.MESSAGE_DELIVERY_PREFERENCE, user.id.value),
                RemoteStateSyncCursor("server", streamEpoch = 1, generation = 2))
            authorization.authorize(user, own)
            assertFailsWith<ProjectAccessDeniedException> {
                authorization.authorize(user, own.copy(query = DeclarativeStateRevisionQuery(
                    RemoteDeclarativeStateResource.MESSAGE_DELIVERY_PREFERENCE, "another-user")))
            }
        }
    }

    @Test
    fun `tool contract catalog requires project read access or global owner access`() = runBlocking<Unit> {
        val user = testUser()
        val projectId = Project.Id("catalog-project")
        authorization.authorize(user, com.gromozeka.remote.protocol.GetAgentToolCatalogRequest(projectId))
        Mockito.verify(projectAccessService).requirePermission(user.id, projectId, ProjectPermission.READ)
        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(user, com.gromozeka.remote.protocol.GetAgentToolCatalogRequest())
        }
        authorization.authorize(testUser(User.Role.OWNER), com.gromozeka.remote.protocol.GetAgentToolCatalogRequest())
    }

    @Test
    fun `moving a saved tab requires conversation membership and project read access`() = runBlocking<Unit> {
        val user = testUser()
        val conversation = testConversation()
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation)

        authorization.authorize(user, MoveConversationTabRequest(conversation.id, targetIndex = 0))

        Mockito.verify(projectAccessService).requirePermission(user.id, conversation.projectId, ProjectPermission.READ)
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation.copy(
            participants = setOf(Conversation.Participant.User(User.Id("another-user"))),
        ))
        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(user, MoveConversationTabRequest(conversation.id, targetIndex = 0))
        }
    }

    @Test
    fun `automatic responder settings require conversation access and project write permission`() = runBlocking<Unit> {
        val user = testUser()
        val conversation = testConversation()
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation)
        authorization.authorize(user, com.gromozeka.remote.protocol.UpdateConversationAutoRespondersRequest(
            conversation.id, emptySet(),
        ))
        Mockito.verify(projectAccessService).requirePermission(user.id, conversation.projectId, ProjectPermission.WRITE)
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation.copy(
            participants = setOf(Conversation.Participant.User(User.Id("another-user"))),
        ))
        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(user, com.gromozeka.remote.protocol.UpdateConversationAutoRespondersRequest(
                conversation.id, emptySet(),
            ))
        }
    }

    @Test
    fun `thread voice start requires conversation membership and project write access`() = runBlocking<Unit> {
        val user = testUser()
        val conversation = testConversation()
        val request = StartThreadVoiceSessionRequest(
            sessionId = ThreadVoiceSession.Id("voice-1"),
            conversationId = conversation.id,
            threadId = conversation.currentThread,
            agentDefinitionId = conversation.participants.filterIsInstance<Conversation.Participant.Agent>().single().agentDefinitionId,
        )
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation)

        authorization.authorize(user, request)

        Mockito.verify(projectAccessService).requirePermission(user.id, conversation.projectId, ProjectPermission.WRITE)
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(
            conversation.copy(participants = setOf(Conversation.Participant.User(User.Id("another-user")))),
        )
        assertFailsWith<ProjectAccessDeniedException> { authorization.authorize(user, request) }
    }

    private val projectAccessService = mock<ProjectAccessService>()
    private val conversationService = mock<ConversationDomainService>()
    private val authorization = GromozekaRemoteAuthorization(
        projectAccessService = projectAccessService,
        conversationService = conversationService,
        agentService = mock<AgentDomainService>(),
        promptService = mock<PromptDomainService>(),
        skillService = mock<AgentSkillDomainService>(),
        workspaceService = mock<WorkspaceDomainService>(),
    )

    @Test
    fun `AI catalog reads are available to members`() = runBlocking<Unit> {
        authorization.authorize(testUser(User.Role.MEMBER), GetAiCatalogRequest)
        authorization.authorize(testUser(User.Role.OWNER), GetAiCatalogRequest)
        authorization.authorize(
            testUser(User.Role.MEMBER),
            GetAiSubscriptionQuotaRequest(AiModelConfiguration.Id("model")),
        )
    }

    @Test
    fun `global configuration requires server owner`() = runBlocking<Unit> {
        authorization.authorize(testUser(User.Role.OWNER), ListMcpServersRequest)
        authorization.authorize(
            testUser(User.Role.OWNER),
            TestBrowserUseRequest(McpServerId("browser_worker")),
        )

        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(testUser(User.Role.MEMBER), ListMcpServersRequest)
        }
        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(
                testUser(User.Role.MEMBER),
                TestBrowserUseRequest(McpServerId("browser_worker")),
            )
        }
    }

    @Test
    fun `user administration requires runtime owner`() = runBlocking<Unit> {
        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(testUser(User.Role.MEMBER), ListUsersRequest)
        }

        authorization.authorize(testUser(User.Role.OWNER), ListUsersRequest)
        authorization.authorize(testUser(User.Role.OWNER), ListSecurityAuditEventsRequest())

        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(testUser(User.Role.MEMBER), ListSecurityAuditEventsRequest())
        }
    }

    @Test
    fun `project mutation requires project write permission`() = runBlocking<Unit> {
        val user = testUser()
        val projectId = Project.Id("project")

        authorization.authorize(
            user,
            UpdateProjectRequest(projectId, "Updated"),
        )

        Mockito.verify(projectAccessService).requirePermission(
            user.id,
            projectId,
            ProjectPermission.WRITE,
        )
    }

    @Test
    fun `state pulls require read permission for their resource`() = runBlocking<Unit> {
        val user = testUser()
        val projectId = Project.Id("direct-project")
        val conversation = testConversation()
        val cursor = RemoteStateSyncCursor("server", streamEpoch = 1, generation = 2)
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation)

        authorization.authorize(
            user,
            PullStateSyncRequest(
                DeclarativeStateRevisionQuery(
                    RemoteDeclarativeStateResource.PROJECT_CONVERSATIONS,
                    projectId.value,
                ),
                cursor,
            ),
        )
        authorization.authorize(user, PullStateSyncRequest(ConversationRuntimeStateQuery(conversation.id), cursor))
        authorization.authorize(user, PullStateSyncRequest(ActiveGenerationStateQuery(conversation.id), cursor))
        authorization.authorize(user, PullStateSyncRequest(ConversationTabLayoutStateQuery, cursor))

        Mockito.verify(projectAccessService).requirePermission(user.id, projectId, ProjectPermission.READ)
        Mockito.verify(projectAccessService, Mockito.times(2))
            .requirePermission(user.id, conversation.projectId, ProjectPermission.READ)
    }

    @Test
    fun `declarative state authorization follows snapshot resource access`() = runBlocking<Unit> {
        val member = testUser(User.Role.MEMBER)
        val owner = testUser(User.Role.OWNER).copy(id = User.Id("remote-authorization-other-owner"))
        val projectId = Project.Id("project-state")
        val cursor = RemoteStateSyncCursor("server", streamEpoch = 1, generation = 2)

        authorization.authorize(
            member,
            PullStateSyncRequest(
                DeclarativeStateRevisionQuery(
                    RemoteDeclarativeStateResource.PROJECT_CONVERSATIONS,
                    projectId.value,
                ),
                cursor,
            ),
        )
        authorization.authorize(
            owner,
            PullStateSyncRequest(
                DeclarativeStateRevisionQuery(RemoteDeclarativeStateResource.MCP_SERVERS),
                cursor,
            ),
        )
        authorization.authorize(
            member,
            PullStateSyncRequest(
                DeclarativeStateRevisionQuery(
                    RemoteDeclarativeStateResource.CONVERSATION_UNREAD_STATE,
                    member.id.value,
                ),
                cursor,
            ),
        )

        Mockito.verify(projectAccessService).requirePermission(
            member.id,
            projectId,
            ProjectPermission.READ,
        )
        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(
                member,
                PullStateSyncRequest(
                    DeclarativeStateRevisionQuery(RemoteDeclarativeStateResource.MCP_SERVERS),
                    cursor,
                ),
            )
        }
        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(
                member,
                PullStateSyncRequest(
                    DeclarativeStateRevisionQuery(
                        RemoteDeclarativeStateResource.CONVERSATION_UNREAD_STATE,
                        owner.id.value,
                    ),
                    cursor,
                ),
            )
        }
    }

    @Test
    fun `conversation reads and writes use different permissions`() = runBlocking<Unit> {
        val user = testUser()
        val conversation = testConversation()
        Mockito.`when`(conversationService.findById(conversation.id))
            .thenReturn(conversation)

        authorization.authorize(user, FindConversationRequest(conversation.id))
        authorization.authorize(
            user,
            UpdateConversationDisplayNameRequest(conversation.id, "Updated"),
        )

        Mockito.verify(projectAccessService).requirePermission(
            user.id,
            conversation.projectId,
            ProjectPermission.READ,
        )
        Mockito.verify(projectAccessService).requirePermission(
            user.id,
            conversation.projectId,
            ProjectPermission.WRITE,
        )
    }

    @Test
    fun `project membership does not grant access to a disconnected conversation`() = runBlocking<Unit> {
        val user = testUser()
        val conversation = testConversation().copy(
            participants = setOf(
                Conversation.Participant.User(User.Id("another-user")),
                Conversation.Participant.Agent(AgentDefinition.Id("agent")),
            ),
        )
        Mockito.`when`(conversationService.findById(conversation.id)).thenReturn(conversation)

        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(user, FindConversationRequest(conversation.id))
        }
    }

    @Test
    fun `project membership reads and mutations use different permissions`() = runBlocking<Unit> {
        val user = testUser()
        val projectId = Project.Id("project")

        authorization.authorize(user, ListProjectMembershipsRequest(projectId))
        authorization.authorize(
            user,
            SetProjectMembershipRequest(
                projectId = projectId,
                userId = User.Id("member"),
                role = ProjectMembership.Role.EDITOR,
            ),
        )
        authorization.authorize(
            user,
            RemoveProjectMembershipRequest(
                projectId = projectId,
                userId = User.Id("member"),
            ),
        )

        Mockito.verify(projectAccessService).requirePermission(
            user.id,
            projectId,
            ProjectPermission.READ,
        )
        Mockito.verify(projectAccessService, Mockito.times(2)).requirePermission(
            user.id,
            projectId,
            ProjectPermission.ADMIN,
        )
    }

    @Test
    fun `missing resource fails closed`() = runBlocking<Unit> {
        val conversationId = Conversation.Id("missing")
        Mockito.`when`(conversationService.findById(conversationId))
            .thenReturn(null)

        assertFailsWith<ProjectAccessDeniedException> {
            authorization.authorize(testUser(), FindConversationRequest(conversationId))
        }
    }

    private inline fun <reified T> mock(): T = Mockito.mock(T::class.java)
}

private fun testUser(role: User.Role = User.Role.MEMBER): User =
    User(
        id = User.Id("remote-authorization-user"),
        identities = listOf(com.gromozeka.domain.model.UserIdentity.LocalLogin("remote-authorization-user")),
        displayName = "Remote Authorization User",
        status = User.Status.ACTIVE,
        role = role,
        createdAt = Instant.fromEpochMilliseconds(1),
        updatedAt = Instant.fromEpochMilliseconds(1),
    )

private fun testConversation(): Conversation =
    Conversation(
        id = Conversation.Id("conversation"),
        projectId = Project.Id("project"),
        participants = setOf(
            Conversation.Participant.User(User.Id("remote-authorization-user")),
            Conversation.Participant.Agent(AgentDefinition.Id("agent")),
        ),
        currentThread = Conversation.Thread.Id("thread"),
        createdAt = Instant.fromEpochMilliseconds(1),
        updatedAt = Instant.fromEpochMilliseconds(1),
    )

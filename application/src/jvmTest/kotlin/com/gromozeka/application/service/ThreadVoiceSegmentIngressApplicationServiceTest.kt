package com.gromozeka.application.service

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectMembership
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.IdentityRepository
import com.gromozeka.domain.repository.ThreadRepository
import com.gromozeka.domain.service.ArtifactReferenceValidator
import com.gromozeka.domain.service.ConversationRuntimeCoordinator
import com.gromozeka.domain.service.ConversationRuntimeStateSyncService
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.QueuedMessagePlacement
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ThreadVoiceSegmentIngressApplicationServiceTest {
    @Test
    fun `final segment becomes an attributed STEER task bound to the original thread`() = runBlocking<Unit> {
        val fixture = Fixture()

        assertTrue(fixture.service.submit(fixture.session, fixture.segment))

        assertEquals(ProjectPermission.WRITE, fixture.requiredPermission)
        assertEquals(UserIdentity.VoiceSpeaker(fixture.session.id.value, fixture.segment.speakerId), fixture.observedIdentity)
        assertEquals(MessageDelivery.STEER, fixture.coordinator.delivery)
        val task = assertNotNull(fixture.coordinator.submitted)
        assertEquals(fixture.owner.id, task.actorUserId)
        assertEquals(QueuedMessagePlacement.END_OF_TURN, task.placement)
        val invocation = assertIs<ConversationRuntimeTask.Payload.AgentInvocation>(task.payload)
        assertEquals(fixture.agentId, invocation.agentDefinitionId)
        assertEquals(fixture.thread.id, invocation.expectedThreadId)
        val message = invocation.userMessage
        assertEquals(fixture.conversation.id, message.conversationId)
        assertEquals(fixture.segment.text, message.content.single().let {
            assertIs<Conversation.Message.ContentItem.UserMessage>(it).text
        })
        val author = assertIs<Conversation.Message.Author.User>(message.author)
        assertEquals(fixture.speaker.id, author.userId)
        assertEquals(fixture.speaker.displayName, author.displayName)
        assertEquals(fixture.observedIdentity?.key, author.identityKey)
        assertEquals(fixture.session.id.value, message.providerMetadata.getValue("voiceSessionId").jsonPrimitive.content)
        assertEquals(fixture.segment.segmentId, message.providerMetadata.getValue("voiceSegmentId").jsonPrimitive.content)
        assertEquals(fixture.segment.speakerId, message.providerMetadata.getValue("voiceSpeakerId").jsonPrimitive.content)
        assertEquals(fixture.segment.sequenceNumber, message.providerMetadata.getValue("voiceSequenceNumber").jsonPrimitive.int)
        assertEquals(fixture.segment.language, message.providerMetadata.getValue("voiceLanguage").jsonPrimitive.content)
        assertEquals(fixture.segment.startMillis, message.providerMetadata.getValue("voiceStartMillis").jsonPrimitive.long)
        assertEquals(fixture.segment.endMillis, message.providerMetadata.getValue("voiceEndMillis").jsonPrimitive.long)
        assertEquals(fixture.session.messageIdFor(fixture.segment), message.id)
        assertEquals(Instant.parse("2026-12-21T12:00:01Z"), message.createdAt)
    }

    @Test
    fun `retry after a lost Runtime acknowledgement reuses one pending message`() = runBlocking<Unit> {
        val fixture = Fixture()
        fixture.coordinator.loseNextAcceptedAck = true

        assertFailsWith<LostRuntimeAcknowledgement> {
            fixture.service.submit(fixture.session, fixture.segment)
        }
        assertTrue(fixture.service.submit(fixture.session, fixture.segment))

        val pending = fixture.coordinator.listPending(fixture.conversation.id)
        assertEquals(1, pending.size)
        assertEquals(fixture.session.messageIdFor(fixture.segment), pending.single().userMessageIdOrNull())
        assertEquals(2, fixture.observationCount)
    }

    @Test
    fun `authorization and thread binding are checked before observing a speaker`() = runBlocking<Unit> {
        val fixture = Fixture()
        fixture.conversation = fixture.conversation.copy(currentThread = Conversation.Thread.Id("other-thread"))

        assertFailsWith<IllegalArgumentException> {
            fixture.service.submit(fixture.session, fixture.segment)
        }

        assertEquals(0, fixture.observationCount)
        assertEquals(null, fixture.coordinator.submitted)
    }

    @Test
    fun `revoked owner AI access rejects voice ingress before side effects`() = runBlocking<Unit> {
        val fixture = Fixture()
        fixture.owner = fixture.owner.copy(aiAllowed = false)

        assertFailsWith<IllegalArgumentException> {
            fixture.service.submit(fixture.session, fixture.segment)
        }

        assertEquals(0, fixture.observationCount)
        assertEquals(null, fixture.requiredPermission)
        assertEquals(null, fixture.coordinator.submitted)
    }

    @Test
    fun `runtime rejection is reported to the session boundary`() = runBlocking<Unit> {
        val fixture = Fixture()
        fixture.coordinator.accepted = false

        assertFalse(fixture.service.submit(fixture.session, fixture.segment))
        assertEquals(1, fixture.observationCount)
        assertNotNull(fixture.coordinator.submitted)
    }

    private class Fixture {
        val ownerId = User.Id("owner")
        val speakerIdentity = UserIdentity.VoiceSpeaker("voice-1", "2")
        var owner = user(ownerId, "Owner", aiAllowed = true)
        val speaker = user(User.Id("speaker"), "Speaker 2", aiAllowed = false, identities = listOf(speakerIdentity))
        val agentId = AgentDefinition.Id("agent")
        val projectId = Project.Id("project")
        var conversation = Conversation(
            id = Conversation.Id("conversation"),
            projectId = projectId,
            participants = setOf(
                Conversation.Participant.User(ownerId),
                Conversation.Participant.Agent(agentId),
            ),
            currentThread = Conversation.Thread.Id("thread"),
            createdAt = NOW,
            updatedAt = NOW,
        )
        val thread = Conversation.Thread(conversation.currentThread, conversation.id, createdAt = NOW, updatedAt = NOW)
        val session = ThreadVoiceSession(
            id = ThreadVoiceSession.Id("voice-1"),
            conversationId = conversation.id,
            threadId = thread.id,
            agentDefinitionId = agentId,
            ownerUserId = ownerId,
            status = ThreadVoiceSession.Status.ACTIVE,
            revision = 1,
            createdAt = NOW,
            updatedAt = NOW,
        )
        val segment = ThreadVoiceSession.Segment(
            sessionId = session.id,
            segmentId = "soniox-7",
            sequenceNumber = 7,
            speakerId = "2",
            text = "Hello from the meeting",
            language = "en",
            startMillis = 1_000,
            endMillis = 2_500,
        )
        var observationCount = 0
        var observedIdentity: UserIdentity.VoiceSpeaker? = null
        var requiredPermission: ProjectPermission? = null

        private val identityDelegate = Mockito.mock(IdentityRepository::class.java)
        private val identities = object : IdentityRepository by identityDelegate {
            override suspend fun findUserById(id: User.Id): User? = if (id == ownerId) owner else null
            override suspend fun observeVoiceSpeakerIdentity(identity: UserIdentity.VoiceSpeaker, now: Instant): User {
                observationCount += 1
                observedIdentity = identity
                return speaker
            }
        }
        private val conversationDelegate = Mockito.mock(ConversationRepository::class.java)
        private val conversations = object : ConversationRepository by conversationDelegate {
            override suspend fun findById(id: Conversation.Id): Conversation? = conversation.takeIf { it.id == id }
        }
        private val threadDelegate = Mockito.mock(ThreadRepository::class.java)
        private val threads = object : ThreadRepository by threadDelegate {
            override suspend fun findById(id: Conversation.Thread.Id): Conversation.Thread? = thread.takeIf { it.id == id }
        }
        private val accessDelegate = Mockito.mock(ProjectAccessService::class.java)
        private val projectAccess = object : ProjectAccessService by accessDelegate {
            override suspend fun requirePermission(
                actorUserId: User.Id,
                projectId: Project.Id,
                permission: ProjectPermission,
            ): ProjectMembership {
                assertEquals(ownerId, actorUserId)
                assertEquals(this@Fixture.projectId, projectId)
                requiredPermission = permission
                return ProjectMembership(projectId, actorUserId, ProjectMembership.Role.OWNER, NOW, actorUserId)
            }
        }
        val coordinator = RecordingCoordinator()
        private val dispatcher = ConversationRuntimeDispatcher(
            coordinator,
            InMemoryConversationRuntimeEventBus(),
            Mockito.mock(ConversationRuntimeStateSyncService::class.java),
            ArtifactReferenceValidator { _, _ -> },
        )
        val service = ThreadVoiceSegmentIngressApplicationService(
            identities,
            conversations,
            threads,
            projectAccess,
            dispatcher,
        )
    }

    private class RecordingCoordinator(
        private val delegate: InMemoryConversationRuntimeCoordinator = InMemoryConversationRuntimeCoordinator(),
    ) : ConversationRuntimeCoordinator by delegate {
        var submitted: ConversationRuntimeTask? = null
        var delivery: MessageDelivery? = null
        var accepted = true
        var loseNextAcceptedAck = false

        override suspend fun submit(
            task: ConversationRuntimeTask,
            acceptPreviouslySubmitted: Boolean,
        ): Boolean = accepted && delegate.submit(task, acceptPreviouslySubmitted)

        override suspend fun submitMessage(
            task: ConversationRuntimeTask,
            delivery: MessageDelivery,
        ): Boolean {
            submitted = task
            this.delivery = delivery
            val result = accepted && delegate.submitMessage(task, delivery)
            if (result && loseNextAcceptedAck) {
                loseNextAcceptedAck = false
                throw LostRuntimeAcknowledgement()
            }
            return result
        }
    }

    private class LostRuntimeAcknowledgement : RuntimeException("Simulated lost Runtime acknowledgement")

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-21T12:00:00Z")

        fun user(
            id: User.Id,
            displayName: String,
            aiAllowed: Boolean,
            identities: List<UserIdentity> = emptyList(),
        ) = User(
            id = id,
            identities = identities,
            displayName = displayName,
            status = User.Status.ACTIVE,
            createdAt = NOW,
            updatedAt = NOW,
            loginAllowed = false,
            aiAllowed = aiAllowed,
        )
    }
}

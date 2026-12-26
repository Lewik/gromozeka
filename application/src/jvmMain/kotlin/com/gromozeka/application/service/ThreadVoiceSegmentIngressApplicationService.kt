package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.model.requireVoiceConversationTarget
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.IdentityRepository
import com.gromozeka.domain.repository.ThreadRepository
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.ThreadVoiceSegmentIngressService
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.springframework.stereotype.Service

@Service
class ThreadVoiceSegmentIngressApplicationService(
    private val identities: IdentityRepository,
    private val conversations: ConversationRepository,
    private val threads: ThreadRepository,
    private val projectAccess: ProjectAccessService,
    private val dispatcher: ConversationRuntimeDispatcher,
) : ThreadVoiceSegmentIngressService {
    override suspend fun submit(
        session: ThreadVoiceSession,
        segment: ThreadVoiceSession.Segment,
    ): Boolean {
        require(segment.sessionId == session.id) { "Thread voice segment belongs to another session" }
        val owner = requireNotNull(identities.findUserById(session.ownerUserId)) {
            "Thread voice session owner is unavailable"
        }
        require(owner.canUseAi) { "AI access is not allowed for the thread voice session owner" }
        val conversation = requireNotNull(conversations.findById(session.conversationId)) {
            "Thread voice conversation is unavailable"
        }
        projectAccess.requirePermission(owner.id, conversation.projectId, ProjectPermission.WRITE)
        val thread = requireNotNull(threads.findById(session.threadId)) { "Thread voice thread is unavailable" }
        requireVoiceConversationTarget(
            conversation = conversation,
            thread = thread,
            userId = owner.id,
            agentDefinitionId = session.agentDefinitionId,
        )

        val now = Clock.System.now()
        val identity = UserIdentity.VoiceSpeaker(session.id.value, segment.speakerId)
        val speaker = identities.observeVoiceSpeakerIdentity(identity, now)
        require(speaker.status == User.Status.ACTIVE && identity in speaker.identities) {
            "Thread voice speaker identity is unavailable"
        }
        val messageCreatedAt = segment.startMillis?.let { session.createdAt + it.milliseconds } ?: session.createdAt
        val message = Conversation.Message(
            id = session.messageIdFor(segment),
            conversationId = conversation.id,
            role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage(segment.text)),
            providerMetadata = buildJsonObject {
                put(ThreadVoiceSession.METADATA_SESSION_ID, session.id.value)
                put(ThreadVoiceSession.METADATA_SEGMENT_ID, segment.segmentId)
                put(ThreadVoiceSession.METADATA_SPEAKER_ID, segment.speakerId)
                put(ThreadVoiceSession.METADATA_SEQUENCE_NUMBER, segment.sequenceNumber)
                segment.language?.let { put(ThreadVoiceSession.METADATA_LANGUAGE, it) }
                segment.startMillis?.let { put(ThreadVoiceSession.METADATA_START_MILLIS, it) }
                segment.endMillis?.let { put(ThreadVoiceSession.METADATA_END_MILLIS, it) }
            },
            createdAt = messageCreatedAt,
        ).attributeAuthenticatedSubmission(speaker).let { attributed ->
            attributed.copy(
                author = (attributed.author as Conversation.Message.Author.User).copy(identityKey = identity.key),
            )
        }
        return dispatcher.submitMessage(
            conversationId = conversation.id,
            message = message,
            agentDefinitionId = session.agentDefinitionId,
            delivery = MessageDelivery.STEER,
            actorUserId = owner.id,
            expectedThreadId = session.threadId,
            acceptPreviouslySubmitted = true,
        )
    }
}

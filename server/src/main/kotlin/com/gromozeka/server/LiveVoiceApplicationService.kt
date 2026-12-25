package com.gromozeka.server

import com.gromozeka.application.service.ConversationRuntimeDispatcher
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.Prompt
import com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.requireVoiceConversationTarget
import com.gromozeka.domain.repository.AgentRepository
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.PromptRepository
import com.gromozeka.domain.repository.ThreadRepository
import com.gromozeka.domain.service.AiConfigurationService
import com.gromozeka.domain.service.LiveVoiceProvider
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.remote.protocol.CaptureLiveScreenDirective
import com.gromozeka.remote.protocol.LiveVoiceStartedResponse
import com.gromozeka.remote.protocol.LiveVoiceTextKind
import com.gromozeka.remote.protocol.StartLiveVoiceRequest
import com.gromozeka.remote.protocol.MAX_LIVE_SCREEN_BASE64_CHARS
import com.gromozeka.remote.protocol.SubmitLiveScreenRequest
import com.gromozeka.remote.protocol.SubmitLiveVoiceTextRequest
import com.gromozeka.shared.uuid.uuid7
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import klog.KLoggers
import kotlin.time.Clock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.springframework.stereotype.Service

@Service
class LiveVoiceApplicationService(
    private val aiConfiguration: AiConfigurationService,
    private val provider: LiveVoiceProvider,
    private val conversations: ConversationRepository,
    private val threads: ThreadRepository,
    private val agents: AgentRepository,
    private val prompts: PromptRepository,
    private val projectAccess: ProjectAccessService,
    private val dispatcher: ConversationRuntimeDispatcher,
) {
    private data class Call(
        val id: String,
        val ownerId: User.Id,
        val conversationId: Conversation.Id,
        val threadId: Conversation.Thread.Id,
        val captures: ConcurrentHashMap<String, CompletableDeferred<ByteArray?>> = ConcurrentHashMap(),
    )

    private val calls = ConcurrentHashMap<String, Call>()
    private val log = KLoggers.logger(this)
    private val operatorId = RuntimeCatalogTemplateDefaults.operatorAgentId

    suspend fun start(connectionId: String, user: User, request: StartLiveVoiceRequest): LiveVoiceStartedResponse {
        require(!calls.containsKey(connectionId)) { "Close the current Live call first" }
        require(request.offerSdp.length <= 160_000 && request.offerSdp.startsWith("v=0") &&
            request.offerSdp.lineSequence().any { it.startsWith("m=audio ") }) { "Expected a WebRTC audio offer" }
        require(request.voice.matches(Regex("[a-z][a-z0-9_-]{0,63}"))) { "Invalid Live voice name" }
        requireTarget(user, request.conversationId, request.threadId)

        aiConfiguration.refreshIfChanged()
        val runtime = requireNotNull(aiConfiguration.resolveAiRuntimeIfAvailable(AiRuntimeAssignment.Purpose.LIVE_VOICE)) {
            "Configure an enabled OpenAI API model for Live voice"
        }
        val agent = requireNotNull(agents.findById(operatorId)) { "The Operator agent is unavailable" }
        val operator = requireNotNull(aiConfiguration.resolveAiRuntimeIfAvailable(agent.runtimeSelection)) {
            "Configure an enabled model for the Operator"
        }
        require(operator.modelSpec.capabilities.containsAll(setOf(AiModelCapability.IMAGE_INPUT, AiModelCapability.TOOL_CALLING))) {
            "The Operator model must support images and tool calls"
        }
        require(runtime.connection.executionTarget == AiExecutionTarget.Server) { "Live voice must run on the Server" }
        val prompt = requireNotNull(prompts.findById(Prompt.Id("global:live-voice.role.md"))) {
            "The Live voice role is unavailable"
        }
        val opened = provider.open(runtime, prompt.content, request.voice, request.offerSdp)
        val call = Call(opened.sessionId, user.id, request.conversationId, request.threadId)
        check(calls.putIfAbsent(connectionId, call) == null) { "A Live call is already bound to this client" }
        log.info { "LIVE_VOICE opened session=${call.id} conversation=${call.conversationId.value} voice=${request.voice}" }
        return LiveVoiceStartedResponse(opened.sessionId, opened.answerSdp)
    }

    suspend fun submit(connectionId: String, user: User, request: SubmitLiveVoiceTextRequest): Boolean {
        val call = requireCall(connectionId, user, request.sessionId)
        require(request.eventId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid Live event id" }
        require(request.text.isNotBlank() && request.text.length <= 32_000) { "Invalid Live text" }
        requireTarget(user, call.conversationId, call.threadId)
        val isLive = request.kind == LiveVoiceTextKind.LIVE_TRANSCRIPT
        val isDelegation = request.kind == LiveVoiceTextKind.DELEGATION
        request.screen?.let {
            require(isDelegation && it.mediaType == "image/jpeg") { "A screen JPEG belongs only to a Live delegation" }
        }
        val message = Conversation.Message(
            id = request.messageId,
            conversationId = call.conversationId,
            role = if (isLive) Conversation.Message.Role.ASSISTANT else Conversation.Message.Role.USER,
            author = if (isLive) Conversation.Message.Author.Runtime("Связной")
                else Conversation.Message.Author.User(user.id, user.displayName),
            content = buildList {
                if (isLive) add(Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText(request.text)))
                else add(Conversation.Message.ContentItem.UserMessage(request.text))
                request.screen?.let { add(Conversation.Message.ContentItem.ArtifactItem(it)) }
            },
            providerMetadata = buildJsonObject {
                put("live_voice_session_id", call.id)
                put("live_voice_text_kind", request.kind.name)
            },
            createdAt = Clock.System.now(),
        )
        val accepted = dispatcher.submitMessage(
            conversationId = call.conversationId,
            message = message,
            agentDefinitionId = operatorId.takeIf { isDelegation },
            delivery = if (isDelegation) MessageDelivery.STEER else MessageDelivery.QUEUE,
            actorUserId = call.ownerId,
            expectedThreadId = call.threadId,
            acceptPreviouslySubmitted = true,
        )
        if (isDelegation) log.info { "LIVE_VOICE delegated session=${call.id} event=${request.eventId} accepted=$accepted" }
        return accepted
    }

    fun deliversOperatorSpeech(userId: User.Id, conversationId: Conversation.Id, threadId: Conversation.Thread.Id): Boolean =
        calls.values.any { it.ownerId == userId && it.conversationId == conversationId && it.threadId == threadId }

    fun close(connectionId: String, user: User, sessionId: String): Boolean {
        val call = requireCall(connectionId, user, sessionId)
        return calls.remove(connectionId, call).also { if (it) release(call, "closed") }
    }

    fun disconnect(connectionId: String) {
        calls.remove(connectionId)?.let { release(it, "disconnected") }
    }

    private fun release(call: Call, reason: String) {
        call.captures.values.forEach { it.complete(null) }
        call.captures.clear()
        log.info { "LIVE_VOICE $reason session=${call.id}" }
    }

    suspend fun captureScreen(
        ownerId: User.Id,
        conversationId: Conversation.Id,
        threadId: Conversation.Thread.Id,
        send: suspend (String, CaptureLiveScreenDirective) -> Unit,
    ): ByteArray? {
        val (connectionId, call) = calls.entries.filter {
            val candidate = it.value
            candidate.ownerId == ownerId && candidate.conversationId == conversationId && candidate.threadId == threadId
        }.singleOrNull() ?: return null
        val captureId = uuid7()
        val response = CompletableDeferred<ByteArray?>()
        check(call.captures.putIfAbsent(captureId, response) == null)
        val start = System.nanoTime()
        try {
            if (calls[connectionId] !== call) return null
            val frame = withTimeoutOrNull(3_000) {
                send(connectionId, CaptureLiveScreenDirective(call.id, captureId))
                response.await()
            }
            if (calls[connectionId] !== call) return null
            log.info { "LIVE_VOICE screen session=${call.id} captureMs=${(System.nanoTime() - start) / 1_000_000} bytes=${frame?.size ?: 0}" }
            return frame
        } finally {
            call.captures.remove(captureId, response)
        }
    }

    fun submitScreen(connectionId: String, user: User, request: SubmitLiveScreenRequest): Boolean {
        val call = calls[connectionId]?.takeIf { it.ownerId == user.id && it.id == request.sessionId } ?: return false
        val response = call.captures.remove(request.captureId) ?: return false
        try {
            val frame = request.jpegBase64?.let { encoded ->
                require(encoded.length <= MAX_LIVE_SCREEN_BASE64_CHARS) { "The shared screen JPEG is too large" }
                Base64.getDecoder().decode(encoded).also {
                    require(it.size >= 4 && it[0] == 0xff.toByte() && it[1] == 0xd8.toByte() &&
                        it[it.lastIndex - 1] == 0xff.toByte() && it.last() == 0xd9.toByte()) { "Expected a shared screen JPEG" }
                }
            }
            return response.complete(frame)
        } catch (error: IllegalArgumentException) {
            response.completeExceptionally(error)
            throw error
        }
    }

    private fun requireCall(connectionId: String, user: User, sessionId: String): Call =
        requireNotNull(calls[connectionId]?.takeIf { it.id == sessionId && it.ownerId == user.id }) {
            "This client has no active Live call with that id"
        }

    private suspend fun requireTarget(user: User, conversationId: Conversation.Id, threadId: Conversation.Thread.Id) {
        require(user.canUseAi) { "AI access is not allowed for this user" }
        val conversation = requireNotNull(conversations.findById(conversationId)) { "The Operator conversation is unavailable" }
        projectAccess.requirePermission(user.id, conversation.projectId, ProjectPermission.WRITE)
        val thread = requireNotNull(threads.findById(threadId)) { "The Operator thread is unavailable" }
        requireVoiceConversationTarget(conversation, thread, user.id, operatorId)
    }
}

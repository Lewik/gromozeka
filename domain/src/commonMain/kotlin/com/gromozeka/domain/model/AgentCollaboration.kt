package com.gromozeka.domain.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlin.time.Instant

/** Stable routing identity, independent of the conversation's current history version. */
@Serializable
data class AgentAddress(
    val conversationId: Conversation.Id,
    val agentId: AgentDefinition.Id,
)

/** Captured history provenance. Context validity is checked separately from delivery authorization. */
@Serializable
data class AgentContextRef(
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val agentId: AgentDefinition.Id,
) {
    val address: AgentAddress get() = AgentAddress(conversationId, agentId)
}

@Serializable
data class AgentRequest(
    val id: String,
    val source: AgentContextRef,
    val target: AgentContextRef,
    val actorUserId: User.Id,
    val text: String,
    val createdAt: Instant,
    val readOnly: Boolean = false,
    val updatedAt: Instant = createdAt,
    val revision: Long = 0,
    val state: State = State.WORKING,
    val result: String? = null,
    val waitFor: List<String> = emptyList(),
) {
    @Serializable
    enum class State { WORKING, WAITING_USER, WAITING_RESULT, COMPLETED, CANCELLED, BLOCKED }
    val isOpen: Boolean get() = state in setOf(State.WORKING, State.WAITING_USER, State.WAITING_RESULT)
}

@Serializable
enum class AgentSendMode {
    @SerialName("context_only") CONTEXT_ONLY,
    @SerialName("activate") ACTIVATE,
    @SerialName("request") REQUEST,
}

@Serializable
data class AgentDelivery(
    val id: String,
    val requestId: String?,
    val source: AgentContextRef,
    val target: AgentContextRef,
    val actorUserId: User.Id,
    val kind: Kind,
    val text: String,
    val createdAt: Instant,
    val readOnly: Boolean = false,
    val state: State = State.PENDING,
    val error: String? = null,
) {
    init {
        require((kind == Kind.REQUEST || kind == Kind.RESULT) == (requestId != null)) {
            "Only request/result deliveries may reference a request"
        }
    }

    @Serializable enum class Kind { REQUEST, RESULT, MESSAGE, ACTIVATION }
    @Serializable enum class State { PENDING, QUEUED, BLOCKED }
}

/** The checker can route text and settle obligations, but cannot execute arbitrary tools. */
@Serializable
data class AgentResponseDecision(
    val userText: String?,
    val next: Next,
    val waitFor: List<String>,
    val requests: List<RequestDecision>,
) {
    @Serializable enum class Next { CONTINUE, ASK_USER, WAIT, COMPLETE }
    @Serializable data class RequestDecision(
        val requestId: String,
        val state: AgentRequest.State,
        val result: String?,
        val waitFor: List<String>,
    )
}

@Serializable
data class AgentResponseDraft(
    val id: String,
    val endpoint: AgentContextRef,
    val actorUserId: User.Id,
    val rootMessageId: Conversation.Message.Id,
    val turnId: String,
    val iteration: Int,
    val messages: List<Conversation.Message>,
    val incoming: List<AgentRequest>,
    val outgoing: List<AgentRequest>,
    val waitableIds: List<String>,
    val contextText: String,
    val inputMessageIds: List<String>,
    val createdAt: Instant,
    val decision: AgentResponseDecision? = null,
    val failure: String? = null,
)

const val AGENT_CONTEXT_QUERY_TOOL_NAME = "grz_agent_query_context"

/** Built-in collaboration tools are unavailable in externally bound conversations. */
val AGENT_COLLABORATION_TOOL_NAMES: Set<String> = setOf(
    AGENT_CONTEXT_QUERY_TOOL_NAME,
    "grz_agent_sessions", "grz_conversation_tab_move", "grz_agent_send",
    "grz_agent_reply", "grz_agent_requests", "grz_agent_request_cancel",
)

const val COLLABORATION_ORIGINAL_CONTENT = "gromozekaCollaborationOriginalContent"
const val COLLABORATION_MESSAGE_KIND = "gromozekaCollaborationKind"
const val COLLABORATION_DELIVERY_ID = "gromozekaCollaborationDeliveryId"
const val COLLABORATION_NEXT = "collaborationNext"

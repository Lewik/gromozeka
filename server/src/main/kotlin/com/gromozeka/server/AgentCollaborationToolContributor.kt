package com.gromozeka.server

import com.gromozeka.domain.tool.AiToolContextField.*
import com.gromozeka.domain.tool.AiToolContextRequirements

import com.gromozeka.application.service.AgentCollaborationService
import com.gromozeka.application.service.AgentSessionQuery
import com.gromozeka.domain.model.AgentSendMode
import com.gromozeka.domain.model.Conversation
import kotlin.time.Instant
import com.gromozeka.domain.tool.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(name = ["gromozeka.collaboration.enabled"], havingValue = "true")
class AgentCollaborationToolContributor(private val collaboration: AgentCollaborationService) : AiToolCallbackContributor {
    override val callbacks: List<AiToolCallback> = listOf(
        tool("grz_agent_sessions", SESSIONS_DESCRIPTION, SESSIONS_SCHEMA, emptyList()) { input, context ->
            val query = input.sessionQuery()
            val details = input.boolean("details", false)
            val (source, actor) = collaboration.source(context)
            collaboration.sessions(source, actor, input.optionalString("conversation_id"), input.optionalString("agent_id"), details, query).toString()
        },
        tool(
            "grz_conversation_tab_move",
            "Move one eligible open Conversation tab to a zero-based index in the authenticated user's saved tab layout. The selected source Gromozeka session defines project and Agent-policy eligibility. This changes the shared order across clients without opening, closing, selecting, waking, activating or modifying the Conversation. Inspect current tab_index values with grz_agent_sessions immediately before moving. The target Conversation must remain eligible and open, and tab_index must be within the current layout. After an uncertain failure, inspect the layout instead of retrying automatically.",
            """{"conversation_id":{"type":"string","minLength":1},"tab_index":{"type":"integer","minimum":0}}""",
            listOf("conversation_id", "tab_index"),
            loadingPolicy = AiToolLoadingPolicy.ON_DEMAND,
        ) { input, context ->
            val conversationId = input.string("conversation_id")
            val requestedIndex = input.integer("tab_index")
            require(requestedIndex >= 0) { "tab_index must not be negative" }
            val (source, actor) = collaboration.source(context)
            val layout = collaboration.moveOpenTab(source, actor, conversationId, requestedIndex)
            val actualIndex = layout.conversationIds.indexOf(Conversation.Id(conversationId))
            check(actualIndex >= 0) { "Moved tab is missing from the saved layout" }
            buildJsonObject {
                put("conversation_id", conversationId)
                put("tab_index", actualIndex)
                put("revision", layout.revision)
            }.toString()
        },
        tool("grz_agent_send", "Send to an existing agent session with an explicit mode. context_only adds the message to the recipient thread without activating the agent or scheduling an LLM turn; processing is not guaranteed. activate queues an agent turn without an obligation to reply. request queues work with an obligation to return a result through grz_agent_reply. Returns message_id and status=queued; request also returns request_id. Queued does not mean delivered or completed. Request results belong to the selected source Gromozeka session; conversation Runtime receives them automatically, while external callers can inspect that same session with grz_agent_requests. Delivery respects pause/stop, access policy and readonly restrictions; it never grants user permission. Do not send courtesy acknowledgements or create reply loops.", SEND_SCHEMA, listOf("target_conversation_id", "message", "mode")) { input, context ->
            send(input, context)
        },
        tool("grz_agent_reply", "Complete an incoming request addressed to the selected source Gromozeka session with its actual result or explicit inability/refusal. The runtime resolves the original requester; do not supply a destination. A normal user-facing response does not send this result. Completion is idempotent for the same result.", """{"request_id":{"type":"string"},"message":{"type":"string","minLength":1,"maxLength":32000}}""", listOf("request_id", "message")) { input, context ->
            val (source, actor) = collaboration.source(context)
            collaboration.reply(source.address, actor, input.string("request_id"), input.string("message"))
            """{"status":"result_queued"}"""
        },
        tool("grz_agent_requests", "Inspect collaboration requests and results for the selected source Gromozeka session when explicitly needed. Conversation Runtime receives results automatically; external callers may inspect explicitly but should not poll repeatedly while waiting.", "{}", emptyList()) { _, context ->
            val (source, actor) = collaboration.source(context)
            Json.encodeToString(collaboration.context(source.address, actor))
        },
        tool("grz_agent_request_cancel", "Cancel a collaboration request involving the selected source Gromozeka session. Prevents a pending request from starting and prevents subsequent completion; does not undo effects or kill unrelated tools in the recipient session.", """{"request_id":{"type":"string"}}""", listOf("request_id")) { input, context ->
            val (source, actor) = collaboration.source(context)
            collaboration.cancel(source.address, actor, input.string("request_id"))
            """{"status":"cancelled"}"""
        },
    )

    private suspend fun send(input: JsonObject, context: ToolExecutionContext?): String {
        val mode = Json.decodeFromJsonElement<AgentSendMode>(input.getValue("mode"))
        val targetConversationId = input.string("target_conversation_id")
        val targetAgentId = input.optionalString("target_agent_id")
        val message = input.string("message")
        val (source, actor) = collaboration.source(context)
        val key = context?.getString("toolCallId") ?: error("A tool-call identity is required")
        val sourceMessageId = context.getString(TOOL_CONTEXT_TARGET_MESSAGE_ID)?.takeIf(String::isNotBlank)
            ?.let(Conversation.Message::Id)
        if (context.requiredInvocationSurface().recordsToolCallInConversation) {
            requireNotNull(sourceMessageId) { "The originating turn message is required" }
        }
        val id = collaboration.send(source, actor, targetConversationId, targetAgentId, message, key, mode, sourceMessageId, originReadOnly = context.asyncOrigin?.readOnly == true)
        return buildJsonObject {
            put("message_id", "$id:input")
            if (mode == AgentSendMode.REQUEST) put("request_id", id)
            put("status", "queued")
        }.toString()
    }

    private fun tool(
        name: String,
        description: String,
        properties: String,
        required: List<String>,
        loadingPolicy: AiToolLoadingPolicy = AiToolLoadingPolicy.PRELOAD_WHEN_AVAILABLE,
        action: suspend (JsonObject, ToolExecutionContext?) -> String,
    ): AiToolCallback {
        val props = Json.parseToJsonElement(properties).jsonObject
        return object : AiToolCallback {
            override val definition = AiToolDefinition(name, description, buildJsonObject {
                put("type", "object"); put("properties", props); put("required", JsonArray(required.map(::JsonPrimitive))); put("additionalProperties", false)
            }.toString())
            override val metadata = AiToolMetadata(
                contextRequirements = AiToolContextRequirements(
                    required = setOf(USER, CONVERSATION, THREAD, AGENT) +
                        if (name == "grz_agent_send") setOf(TOOL_CALL_ID) else emptySet(),
                    optional = if (name == "grz_agent_send") setOf(TARGET_MESSAGE) else emptySet(),
                ),
                executionScope = AiToolExecutionScope.SERVER,
                loadingPolicy = loadingPolicy, visibleToMemoryPipeline = false, logInput = false)
            override fun call(toolInput: String, context: ToolExecutionContext?): String = runBlocking {
                val input = Json.parseToJsonElement(toolInput).jsonObject
                require(input.keys.all { it in props } && required.all { it in input }) { "Unexpected or missing tool arguments" }
                context?.cancellationSignal?.throwIfCancellationRequested()
                action(input, context)
            }
        }
    }
    private fun JsonObject.string(key: String): String = optionalString(key) ?: error("$key is required")
    private fun JsonObject.optionalString(key: String): String? = get(key)?.let {
        if (it == JsonNull) null else {
            require(it is JsonPrimitive && it.isString && it.content.isNotBlank()) { "$key must be a nonblank string" }
            it.content
        }
    }
    private fun JsonObject.boolean(key: String, default: Boolean): Boolean = get(key)?.let {
        require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) { "$key must be a boolean" }
        it.boolean
    } ?: default

    private fun JsonObject.integer(key: String): Int = get(key)?.let {
        require(it is JsonPrimitive && !it.isString && it.intOrNull != null) { "$key must be an integer" }
        it.int
    } ?: error("$key is required")

    private fun JsonObject.timestamp(key: String): Instant? = get(key)?.let { value ->
        require(value is JsonPrimitive && value.isString) { "last_message_at.$key must be an ISO-8601 timestamp" }
        try { Instant.parse(value.content) }
        catch (_: IllegalArgumentException) { throw IllegalArgumentException("last_message_at.$key must be an ISO-8601 timestamp with a timezone") }
    }

    private fun JsonObject.sessionQuery(): AgentSessionQuery {
        val time = get("last_message_at")?.takeUnless { it == JsonNull }?.let {
            require(it is JsonObject && it.keys.all { key -> key in setOf("gt", "lt") }) { "last_message_at must be an object with optional gt and lt" }
            it
        }
        val mode = get("query_mode")?.let {
            require(it is JsonPrimitive && it.isString) { "query_mode must be contains or regex" }
            when (it.content) {
                "contains" -> AgentSessionQuery.Mode.CONTAINS
                "regex" -> AgentSessionQuery.Mode.REGEX
                else -> throw IllegalArgumentException("query_mode must be contains or regex")
            }
        } ?: AgentSessionQuery.Mode.CONTAINS
        val limit = get("limit")?.let {
            require(it is JsonPrimitive && !it.isString && it.intOrNull != null) { "limit must be an integer" }
            it.int
        } ?: AgentSessionQuery.DEFAULT_LIMIT
        return AgentSessionQuery(boolean("open_only", true), optionalString("query"), mode,
            time?.timestamp("gt"), time?.timestamp("lt"), limit, optionalString("cursor"))
    }

    private companion object {
        const val SESSIONS_SCHEMA = """{
            "conversation_id":{"type":["string","null"],"minLength":1},
            "agent_id":{"type":["string","null"],"minLength":1},
            "details":{"type":"boolean","default":false},
            "open_only":{"type":"boolean","default":true,"description":"Only conversations in the authenticated user's saved open-tab layout. Set false to include closed tabs, including explicit conversation_id inspection."},
            "query":{"type":["string","null"],"minLength":1,"maxLength":512,"description":"Search the displayed conversation title, including its unnamed-title fallback; not agent names or message contents."},
            "query_mode":{"type":"string","enum":["contains","regex"],"default":"contains","description":"Case-insensitive literal substring or RE2 regex search. Regex requires query; use ^ and $ for full-title matching. Invalid or unsupported patterns fail explicitly."},
            "last_message_at":{"type":["object","null"],"properties":{"gt":{"type":"string","format":"date-time"},"lt":{"type":"string","format":"date-time"}},"additionalProperties":false,"description":"Optional strict timestamp bounds on the last message in the current thread, regardless of author. Either, both or neither bound may be supplied; empty threads do not match a nonempty range."},
            "limit":{"type":"integer","minimum":1,"maximum":200,"default":50},
            "cursor":{"type":["string","null"],"minLength":1,"maxLength":4096,"description":"Opaque next_cursor from the previous page. Reuse the same selectors and filters; limit may change. This is not a snapshot or an authorization grant."}
        }"""
        val SESSIONS_DESCRIPTION = """
            Read eligible other agent sessions relative to the selected source Gromozeka session, without waking models, sending messages or changing history. Same-project, authenticated-user and tool-policy checks still apply.
            By default only the user's saved open tabs are listed (open_only=true). This is saved tab layout, not current window focus or client connectivity. Set open_only=false to include closed tabs, even when selecting conversation_id explicitly.
            Returns {sessions:[...],next_cursor:string|null}. Each row includes conversation/thread/agent IDs, titles, is_open_tab, zero-based tab_index (null when closed), last_message_at and compact stored Runtime facts. tab_index refers to the authenticated user's complete saved tab layout, while result rows remain filtered to eligible sessions. last_message_at is the createdAt of the last linked message by position in the current thread, regardless of author; null for an empty thread. Renames, heartbeats and Runtime state updates do not change it. No message bodies or previews are read or returned.
            Search titles with query and query_mode=contains (default) or regex (RE2 syntax); both are case-insensitive. Regex searches within a title; use ^/$ to anchor it. Unsupported syntax, including lookaround and backreferences, fails rather than falling back.
            last_message_at.gt and .lt are independent optional strict bounds; {} is no time filter. Filters apply before pagination. Rows are ordered by last_message_at descending (null last), then conversation_id and agent_id ascending. limit defaults to 50, maximum 200; use next_cursor with unchanged selectors/filters to continue. Concurrent history/tab/permission changes may change later pages; pagination is not a frozen snapshot.
            agent_id requires conversation_id. details=true requires both IDs and adds up to 16 open request/wait references, never request text or results. Foreground state is conversation-wide; obligations are for the selected agent in the conversation, across history versions. IDLE means no scheduled foreground work, not a closed tab or no background work.
            runtime.last_completion is the last recorded agent-work completion in the conversation, not necessarily the selected agent or the currently active turn. It contains turn/task IDs, completed_at, status (COMPLETED, FAILED, STOPPED, INTERRUPTED, CANCELLED, UNKNOWN), a structured reason/summary, bounded error_type and its truncation flag, outcome_unknown and problem_count. It is independent of foreground_state and may remain visible during newer work. Null means no recorded completion, including executions before this tracking existed; never infer success from IDLE. A completed turn may have tool problems without being FAILED. No raw exception bodies or stack traces are returned. A failed or unknown outcome is not permission to replay side effects or override user pause/stop.
            Runtime read_at is Server read time; stored facts may be stale and are not an atomic snapshot across sources. Null control_state/state_updated_at means no stored execution state. Read failures are tool errors, not fabricated empty state or IDLE. No command output, worker-health check or inferred stuck status. Use explicit inspection, not polling; peer results arrive automatically.
        """.trimIndent()
        const val SEND_SCHEMA = """{"target_conversation_id":{"type":"string","minLength":1},"target_agent_id":{"type":["string","null"],"minLength":1},"message":{"type":"string","minLength":1,"maxLength":32000},"mode":{"type":"string","enum":["context_only","activate","request"]}}"""
    }
}

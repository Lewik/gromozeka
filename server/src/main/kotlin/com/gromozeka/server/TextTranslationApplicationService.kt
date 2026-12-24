package com.gromozeka.server

import com.gromozeka.application.service.AiConversationMessageMapper
import com.gromozeka.application.service.ConversationContextSnapshotService
import com.gromozeka.domain.model.AgentContextRef
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.WorkerPermission
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AI_TEXT_TRANSLATION_PURPOSE
import com.gromozeka.domain.model.ai.AI_TEXT_TRANSLATION_REQUEST_CONTEXT_KEY
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiResponseFormat
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.model.ai.requireSupportsInputs
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.service.AgentDomainService
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.AiRuntimeProvider
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.WorkerAccessService
import com.gromozeka.domain.tool.TOOL_CONTEXT_AGENT_DEFINITION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_CONVERSATION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_PROJECT_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_TARGET_MESSAGE_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_THREAD_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_USER_ID
import com.gromozeka.domain.tool.ToolAccessPolicy
import com.gromozeka.remote.protocol.ConversationMessageTranslatedResponse
import com.gromozeka.remote.protocol.TextTranslationTimeouts
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import com.gromozeka.shared.utils.sha256
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service

@Service
class TextTranslationApplicationService(
    private val conversations: ConversationRepository,
    private val projectAccess: ProjectAccessService,
    private val agents: AgentDomainService,
    private val snapshots: ConversationContextSnapshotService,
    private val configuration: AiConfigurationProvider,
    private val runtimes: AiRuntimeProvider,
    private val workers: WorkerAccessService,
    @Qualifier("applicationScope") applicationScope: CoroutineScope,
) {
    private val cache = TextTranslationCache(applicationScope)
    private val translationSlots = Semaphore(MAX_CONCURRENT_TRANSLATIONS)

    suspend fun translate(
        user: User,
        request: TranslateConversationMessageRequest,
    ): ConversationMessageTranslatedResponse {
        check(user.canUseAi) { "AI access is not allowed for this user" }
        val conversation = requireNotNull(conversations.findById(request.conversationId)) {
            "Translation conversation is unavailable"
        }
        projectAccess.requirePermission(user.id, conversation.projectId, ProjectPermission.READ)
        require(Conversation.Participant.User(user.id) in conversation.participants) {
            "Translation conversation is unavailable"
        }
        require(conversation.currentThread == request.threadId) {
            "Translation thread is no longer current"
        }
        val agent = requireNotNull(agents.findById(request.agentDefinitionId)) {
            "Translation context agent is unavailable"
        }

        val catalogSnapshot = configuration.snapshot
        val selection = configuration.runtimeSelectionFor(AiRuntimeAssignment.Purpose.TEXT_TRANSLATION)
        val resolved = configuration.resolveAiRuntime(selection)
        require(resolved.modelSpec.capabilities.containsAll(AiRuntimeAssignment.Purpose.TEXT_TRANSLATION.requiredCapabilities)) {
            "Text translation requires text generation and structured output"
        }
        requireWorkerAccess(user, resolved)

        val snapshot = snapshots.captureTranslationThrough(
            target = AgentContextRef(conversation.id, request.threadId, agent.id),
            conversation = conversation,
            agent = agent,
            actor = user.id,
            throughMessageId = request.messageId,
            projectionRuntime = resolved,
        )
        val target = snapshot.request.messages.lastOrNull()
            ?.takeIf { it.id == request.messageId }
            ?: error("Translation target is not the context boundary")
        require(target.hasTranslatableText()) { "Translation target has no visible text" }

        val translationRequestId = translationRequestId(
            user.id,
            request.agentDefinitionId,
            target.id,
            request.targetLanguage,
        )
        val command = translationCommand(target, request.targetLanguage, translationRequestId)
        val messages = snapshot.request.messages + command
        val runtimeRequest = snapshot.request.copy(
            messages = messages,
            tools = snapshot.request.tools.takeIf {
                AiModelCapability.TOOL_CALLING in resolved.modelSpec.capabilities
            }.orEmpty(),
            options = snapshot.request.options.copy(
                maxOutputTokens = outputTokenLimit(snapshot.request.options.maxOutputTokens, resolved),
                reasoning = null,
                toolChoice = AiToolChoice.None,
                toolAccess = ToolAccessPolicy.AllowOnly(),
                usagePurpose = AI_TEXT_TRANSLATION_PURPOSE,
                toolContext = snapshot.request.options.toolContext + buildMap {
                    put(TOOL_CONTEXT_CONVERSATION_ID, conversation.id.value)
                    put(TOOL_CONTEXT_THREAD_ID, request.threadId.value)
                    put(TOOL_CONTEXT_TARGET_MESSAGE_ID, request.messageId.value)
                    put(TOOL_CONTEXT_PROJECT_ID, conversation.projectId.value)
                    put(TOOL_CONTEXT_AGENT_DEFINITION_ID, agent.id.value)
                    put(TOOL_CONTEXT_USER_ID, user.id.value)
                    put(AI_TEXT_TRANSLATION_REQUEST_CONTEXT_KEY, translationRequestId)
                    put("aiProvider", resolved.connection.kind.provider.name)
                    put("aiConnectionId", resolved.connection.id.value)
                    put("aiModelConfigurationId", resolved.modelConfiguration.id.value)
                    put("modelName", resolved.modelConfiguration.providerModelId)
                    if (resolved.connection.kind == AiConnection.Kind.OPENAI_SUBSCRIPTION) {
                        put("promptCacheKey", conversation.id.value)
                    }
                },
            ),
        )
        resolved.modelSpec.requireSupportsInputs(runtimeRequest.messages)
        val fingerprint = contextFingerprint(
            user,
            request,
            resolved,
            catalogSnapshot.revision.toString(),
            runtimeRequest,
        )
        if (request.knownValidator == fingerprint) {
            return ConversationMessageTranslatedResponse(
                messageId = request.messageId,
                targetLanguage = request.targetLanguage,
                validator = fingerprint,
                notModified = true,
            )
        }

        val translation = cache.getOrLoad(fingerprint) {
            val response = withTranslationSlot {
                check(configuration.snapshot == catalogSnapshot) {
                    "AI catalog changed while preparing text translation; retry"
                }
                requireWorkerAccess(user, configuration.resolveAiRuntime(selection))
                runtimes.getRuntime(selection, workspaceRootPath = null).call(runtimeRequest)
            }
            check(response.outcome == AiStepOutcome.COMPLETE && response.toolCalls.isEmpty()) {
                "Text translation did not complete: ${response.outcome}"
            }
            val text = AiConversationMessageMapper.extractAssistantText(response).trim()
            require(text.isNotBlank() && text.length <= ConversationMessageTranslatedResponse.MAX_TRANSLATION_CHARACTERS) {
                "Text translation returned invalid output"
            }
            TextTranslationCache.Translation(text, response.usage)
        }
        return ConversationMessageTranslatedResponse(
            messageId = request.messageId,
            targetLanguage = request.targetLanguage,
            text = translation.text,
            validator = fingerprint,
            usage = translation.usage,
        )
    }

    private suspend fun <T> withTranslationSlot(call: suspend () -> T): T {
        var acquired = false
        try {
            withTimeoutOrNull(TextTranslationTimeouts.QUEUE_WAIT_MILLIS) {
                translationSlots.acquire()
                // The timeout can still win after acquire returns, so record ownership here.
                acquired = true
            } ?: error("Timed out waiting for a translation slot")
            return withTimeout(TextTranslationTimeouts.MODEL_CALL_MILLIS) { call() }
        } finally {
            if (acquired) translationSlots.release()
        }
    }

    private suspend fun requireWorkerAccess(user: User, runtime: ResolvedAiRuntime) {
        val target = runtime.connection.executionTarget as? AiExecutionTarget.Worker ?: return
        workers.requirePermission(user, ConversationRuntimeWorkerId(target.workerId), WorkerPermission.USE)
    }

    private fun translationCommand(
        target: Conversation.Message,
        targetLanguage: String,
        requestId: String,
    ): Conversation.Message = Conversation.Message(
        id = Conversation.Message.Id("translation-request:$requestId"),
        conversationId = target.conversationId,
        role = Conversation.Message.Role.USER,
        author = Conversation.Message.Author.Runtime("Gromozeka"),
        content = listOf(Conversation.Message.ContentItem.UserMessage(
            """
            <translation_request target_language="$targetLanguage">
            Translate only the immediately preceding conversation message.
            Use all earlier messages only as semantic context.
            Do not answer, execute, summarize, or comment on the message.
            Preserve its meaning, tone, uncertainty, names, numbers, formatting, and repetitions.
            Return the translation as the complete visible answer with no suggested replies or commentary.
            </translation_request>
            """.trimIndent(),
        )),
        createdAt = target.createdAt,
    )

    private fun translationRequestId(
        userId: User.Id,
        agentId: AgentDefinition.Id,
        messageId: Conversation.Message.Id,
        targetLanguage: String,
    ): String = "${userId.value}:${agentId.value}:${messageId.value}:$targetLanguage".sha256()

    private fun contextFingerprint(
        user: User,
        request: TranslateConversationMessageRequest,
        runtime: ResolvedAiRuntime,
        catalogRevision: String,
        aiRequest: AiRuntimeRequest,
    ): String = buildString {
        appendPart(user.id.value)
        appendPart(request.conversationId.value)
        appendPart(request.threadId.value)
        appendPart(request.messageId.value)
        appendPart(request.agentDefinitionId.value)
        appendPart(request.targetLanguage)
        appendPart(catalogRevision)
        appendPart(runtime.connection.id.value)
        appendPart(runtime.modelConfiguration.id.value)
        appendPart(runtime.modelConfiguration.providerModelId)
        aiRequest.systemPrompts.forEach { appendPart(it) }
        appendPart(Json.encodeToString(aiRequest.messages))
        appendPart(Json.encodeToString(aiRequest.tools.map { it.definition }))
        appendPart(Json.encodeToString(aiRequest.tools.map { it.metadata }))
        appendPart(aiRequest.options.toolChoice.toString())
        appendPart(responseFormatIdentity(aiRequest.options.responseFormat))
        appendPart(aiRequest.options.assistantResponseFormat.name)
    }.sha256()

    private fun responseFormatIdentity(format: AiResponseFormat): String = when (format) {
        AiResponseFormat.Text -> "text"
        is AiResponseFormat.JsonSchema -> buildString {
            append(format.name)
            append('|').append(format.strict)
            append('|').append(format.description.orEmpty())
            append('|').append(format.schema)
        }
    }

    private fun outputTokenLimit(requested: Int?, runtime: ResolvedAiRuntime): Int? =
        listOfNotNull(requested, runtime.modelSpec.maxOutputTokens, MAX_TRANSLATION_OUTPUT_TOKENS).minOrNull()

    private fun StringBuilder.appendPart(value: String) {
        append(value.length).append(':').append(value).append('|')
    }

    private fun Conversation.Message.hasTranslatableText(): Boolean = content.any { item ->
        when (item) {
            is Conversation.Message.ContentItem.UserMessage -> item.text.isNotBlank()
            is Conversation.Message.ContentItem.AssistantMessage -> item.structured.fullText.isNotBlank()
            else -> false
        }
    }

    private companion object {
        const val MAX_CONCURRENT_TRANSLATIONS = 1
        const val MAX_TRANSLATION_OUTPUT_TOKENS = 32_768
    }
}

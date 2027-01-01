package com.gromozeka.infrastructure.ai.openai.subscription

import com.gromozeka.domain.model.ai.AI_TEXT_TRANSLATION_PURPOSE
import com.gromozeka.domain.model.ai.AI_TEXT_TRANSLATION_REQUEST_CONTEXT_KEY
import com.gromozeka.domain.model.ai.AiContextInspection
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRequestTokenEstimator
import com.gromozeka.domain.model.ai.AiRuntimeCapabilities
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.service.AiRuntime
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.infrastructure.ai.openai.OpenAiProviderStateTokenEstimator
import com.gromozeka.infrastructure.ai.runtime.AiRuntimeBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class OpenAiSubscriptionRuntimeBackend(
    private val authService: OpenAiSubscriptionAuthService,
    private val modelsClient: OpenAiSubscriptionModelsClient,
    private val responsesClient: OpenAiSubscriptionResponsesClient,
    private val requestMapper: OpenAiSubscriptionRequestMapper,
    private val responseMapper: OpenAiSubscriptionResponseMapper,
    private val webSearch: OpenAiSubscriptionWebSearch,
    private val compaction: OpenAiSubscriptionCompaction,
) : AiRuntimeBackend {

    override fun supports(connectionKind: AiConnection.Kind): Boolean =
        connectionKind == AiConnection.Kind.OPENAI_SUBSCRIPTION

    override fun capabilities(
        connection: AiConnection,
        modelConfiguration: AiModelConfiguration,
    ): AiRuntimeCapabilities = AiRuntimeCapabilities(supportsNativeCompaction = true, supportsDetachedNativeCompaction = true)

    override fun tokenEstimator(runtime: ResolvedAiRuntime): AiRequestTokenEstimator = OpenAiProviderStateTokenEstimator(
        provider = runtime.connection.kind.name,
        connectionId = runtime.connection.id.value,
        modelConfigurationId = runtime.modelConfiguration.id.value,
        modelName = runtime.modelConfiguration.providerModelId,
        imageInputTokenization = runtime.modelSpec.imageInputTokenization,
    )

    override fun createRuntime(
        runtime: ResolvedAiRuntime,
        workspaceRootPath: String?,
    ): AiRuntime {
        val connection = runtime.connection
        val modelConfiguration = runtime.modelConfiguration
        val subscription = connection as? AiConnection.OpenAiSubscription
            ?: error("OpenAI subscription runtime requires an OpenAI subscription connection")
        return Runtime(
            connectionId = connection.id.value,
            webSearchEnabled = subscription.webSearchEnabled,
            configuration = modelConfiguration,
            authService = authService,
            modelsClient = modelsClient,
            responsesClient = responsesClient,
            requestMapper = requestMapper,
            responseMapper = responseMapper,
            webSearch = webSearch,
            compaction = compaction,
            tokenEstimator = tokenEstimator(runtime),
        )
    }
}

private class Runtime(
    private val connectionId: String,
    private val webSearchEnabled: Boolean,
    private val configuration: AiModelConfiguration,
    private val authService: OpenAiSubscriptionAuthService,
    private val modelsClient: OpenAiSubscriptionModelsClient,
    private val responsesClient: OpenAiSubscriptionResponsesClient,
    private val requestMapper: OpenAiSubscriptionRequestMapper,
    private val responseMapper: OpenAiSubscriptionResponseMapper,
    private val webSearch: OpenAiSubscriptionWebSearch,
    private val compaction: OpenAiSubscriptionCompaction,
    override val tokenEstimator: AiRequestTokenEstimator,
) : AiRuntime {
    private val modelConfigurationId get() = configuration.id.value
    private val modelName get() = configuration.providerModelId
    private val fallbackConversationKey = UUID.randomUUID().toString()
    override val capabilities: AiRuntimeCapabilities = AiRuntimeCapabilities(
        supportsNativeCompaction = true, supportsDetachedNativeCompaction = true,
    )

    override suspend fun inspectContext(request: AiRuntimeRequest, allowProviderCount: Boolean): AiContextInspection {
        val session = authService.getValidSession()
        val profile = modelsClient.getProfile(session, modelName)
        val body = requestMapper.toRequest(request, profile,
            request.subscriptionTransportNamespace(fallbackConversationKey).toOpenAiSubscriptionKey(), webSearchEnabled, connectionId)
        val boundary = request.messages.indexOfLast { it.content.any { content ->
            content is com.gromozeka.domain.model.Conversation.Message.ContentItem.ContextCompactionResult
        } }
        return compaction.inspectContext(
            request.messages.drop((boundary + 1).coerceAtLeast(0)),
            request,
            body,
            connectionId,
            modelConfigurationId,
            request.options.toolContext["threadId"] as? String,
            tokenEstimator,
        ).copy(nativeCompactionAvailable = profile.useResponsesLite)
    }

    override suspend fun compact(request: AiRuntimeRequest): AiRuntimeResponse =
        execute(request, retryOnUnauthorized = true, compactOnly = true)

    override suspend fun call(request: AiRuntimeRequest): AiRuntimeResponse {
        return execute(request, retryOnUnauthorized = true)
    }

    override fun stream(request: AiRuntimeRequest): Flow<AiRuntimeResponse> = flow {
        emit(call(request))
    }

    private suspend fun execute(
        request: AiRuntimeRequest,
        retryOnUnauthorized: Boolean,
        compactOnly: Boolean = false,
    ): AiRuntimeResponse = withContext(Dispatchers.IO) {
        val session = authService.getValidSession()
        val rawConversationKey = request.subscriptionTransportNamespace(fallbackConversationKey)
        val conversationKey = rawConversationKey.toOpenAiSubscriptionKey()
        val promptCacheKey = (request.options.toolContext["promptCacheKey"] as? String ?: rawConversationKey)
            .toOpenAiSubscriptionKey()
        try {
            if (!compactOnly) webSearch.executePending(request, session, conversationKey, configuration, webSearchEnabled)
                ?.let { return@withContext it }
            val modelProfile = modelsClient.getProfile(session, modelName)
            val requestBody = requestMapper.toRequest(
                request = request,
                modelProfile = modelProfile,
                conversationKey = promptCacheKey,
                webSearchEnabled = webSearchEnabled,
                connectionId = connectionId,
            )
            if (compactOnly) return@withContext compaction.execute(
                request, requestBody, modelProfile, session, conversationKey, connectionId, configuration, tokenEstimator,
            )
            val parsed = responsesClient.create(
                configuration = configuration,
                session = session,
                conversationKey = conversationKey,
                requestBody = requestBody,
                modelProfile = modelProfile,
                assistantResponseFormat = request.options.assistantResponseFormat,
            )
            val response = responseMapper.toRuntimeResponse(
                outputItems = parsed.outputItems,
                completed = parsed.completed,
                conversationKey = conversationKey,
                connectionId = connectionId,
                modelConfigurationId = modelConfigurationId,
                modelName = modelName,
                assistantResponseFormat = request.options.assistantResponseFormat,
                responseFormat = request.options.responseFormat,
            )
            compaction.recordContextUsage(
                request,
                requestBody,
                parsed,
                response,
                request.options.assistantResponseFormat,
                modelProfile,
                tokenEstimator,
            )
        } catch (error: OpenAiSubscriptionUnauthorizedException) {
            if (!retryOnUnauthorized) throw error

            authService.refreshTokens(session.refreshToken).getOrThrow()
            execute(request, retryOnUnauthorized = false, compactOnly = compactOnly)
        }
    }
}

/** Transport state is separate from the request's promptCacheKey. */
internal fun AiRuntimeRequest.subscriptionTransportNamespace(fallbackKey: String): String {
    val base = options.toolContext["conversationId"] as? String ?: fallbackKey
    (options.toolContext["compactionTransportId"] as? String)?.let {
        require(options.usagePurpose == "CONTEXT_COMPACTION" && it.isNotBlank()) { "Invalid detached compaction transport scope" }
        return "$base:compaction:$it"
    }
    return when (options.usagePurpose) {
        com.gromozeka.domain.model.ai.AI_ISOLATED_CALL_PURPOSE -> {
            val invocation = requireNotNull(options.toolContext["aiCallDiagnosticId"] as? String) {
                "Isolated AI call requires an invocation ID"
            }
            "$base:isolated-call:$invocation"
        }
        com.gromozeka.domain.model.ai.AI_CONTEXT_QUERY_PURPOSE -> "$base:context-query:$fallbackKey"
        AI_TEXT_TRANSLATION_PURPOSE -> {
            val requestId = requireNotNull(options.toolContext[AI_TEXT_TRANSLATION_REQUEST_CONTEXT_KEY] as? String)
                .takeIf(String::isNotBlank)
                ?: error("Text translation requires a request identity")
            "$base:text-translation:$requestId"
        }
        "MESSAGE_SQUASH", "AGENT_RESPONSE_REVIEW" -> "$base:message-squash:$fallbackKey"
        else -> base
    }
}

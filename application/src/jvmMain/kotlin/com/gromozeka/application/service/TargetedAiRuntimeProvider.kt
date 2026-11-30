package com.gromozeka.application.service

import com.gromozeka.domain.model.ai.AiContextInspection
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.User
import com.gromozeka.domain.repository.IdentityRepository
import com.gromozeka.domain.tool.TOOL_CONTEXT_USER_ID
import com.gromozeka.domain.model.ai.AiRuntimeCapabilities
import com.gromozeka.domain.model.ai.AiRequestTokenEstimator
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.requireSupportsInputs
import com.gromozeka.domain.model.ai.projectedMessages
import com.gromozeka.domain.model.ai.originalCollaborationMessages
import com.gromozeka.domain.model.ai.nativeCompactionProvider
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.AiRequestResponseExecutionClient
import com.gromozeka.domain.service.AiRuntime
import com.gromozeka.domain.service.AiRuntimeProvider
import com.gromozeka.domain.service.ConversationRuntimeCapability
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ConversationRuntimeWorkerTargetResolver
import com.gromozeka.domain.service.DirectAiRuntimeProvider
import com.gromozeka.domain.service.AiAdmissionOrigin
import com.gromozeka.domain.service.AiAdmissionOriginContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Service

@Service
@Primary
@ConditionalOnProperty(
    name = ["gromozeka.runtime.server.enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class TargetedAiRuntimeProvider(
    private val directProvider: DirectAiRuntimeProvider,
    private val configurationProvider: AiConfigurationProvider,
    private val workerTargetResolver: ConversationRuntimeWorkerTargetResolver,
    private val remoteClients: List<AiRequestResponseExecutionClient>,
    private val usageRecorder: AiUsageRecorder,
    private val identityRepository: IdentityRepository,
) : AiRuntimeProvider {
    override fun capabilities(selection: AiRuntimeSelection): AiRuntimeCapabilities =
        directProvider.capabilities(configurationProvider.resolveAiRuntime(selection))

    override fun getRuntime(
        selection: AiRuntimeSelection,
        workspaceRootPath: String?,
    ): AiRuntime {
        val runtime = configurationProvider.resolveAiRuntime(selection)
        val delegate = when (val target = runtime.connection.executionTarget) {
            AiExecutionTarget.Server -> directProvider.getRuntime(runtime, workspaceRootPath)
            is AiExecutionTarget.Worker -> {
                require(workspaceRootPath == null) {
                    "Worker-targeted AI runtime cannot receive a Server-local workspace path"
                }
                WorkerAiRuntime(
                    runtime = runtime,
                    workerId = ConversationRuntimeWorkerId(target.workerId),
                    capabilities = directProvider.capabilities(runtime),
                    tokenEstimator = directProvider.tokenEstimator(runtime),
                )
            }
        }
        return UsageRecordingAiRuntime(delegate, runtime)
    }

    private inner class UsageRecordingAiRuntime(
        private val delegate: AiRuntime,
        private val runtime: com.gromozeka.domain.service.ResolvedAiRuntime,
    ) : AiRuntime {
        override val capabilities: AiRuntimeCapabilities
            get() = delegate.capabilities
        override val tokenEstimator: AiRequestTokenEstimator
            get() = delegate.tokenEstimator

        override suspend fun inspectContext(request: AiRuntimeRequest, allowProviderCount: Boolean): AiContextInspection {
            requireAiPermission(request)
            return withContext(AiAdmissionOriginContext(AiAdmissionOrigin.fromContext(request.options.toolContext))) {
                delegate.inspectContext(request, allowProviderCount)
            }
        }

        override suspend fun compact(request: AiRuntimeRequest): AiRuntimeResponse {
            requireAiPermission(request)
            return withContext(AiAdmissionOriginContext(AiAdmissionOrigin.fromContext(request.options.toolContext))) {
                delegate.compact(request)
            }.also { usageRecorder.record(runtime, request, it) }
        }

        override suspend fun call(request: AiRuntimeRequest): AiRuntimeResponse {
            requireAiPermission(request)
            return withContext(AiAdmissionOriginContext(AiAdmissionOrigin.fromContext(request.options.toolContext))) {
                delegate.call(request)
            }.also { response -> usageRecorder.record(runtime, request, response) }
        }

        override fun stream(request: AiRuntimeRequest): Flow<AiRuntimeResponse> = flow {
            requireAiPermission(request)
            var finalResponse: AiRuntimeResponse? = null
            delegate.stream(request).flowOn(AiAdmissionOriginContext(AiAdmissionOrigin.fromContext(request.options.toolContext))).collect { response ->
                finalResponse = response
                emit(response)
            }
            finalResponse?.let { usageRecorder.record(runtime, request, it) }
        }
    }

    private suspend fun requireAiPermission(request: AiRuntimeRequest) {
        val userId = request.options.toolContext[TOOL_CONTEXT_USER_ID] ?: return
        require(userId is String) { "AI request user id must be a string" }
        check(identityRepository.findUserById(User.Id(userId))?.canUseAi == true) {
            "AI access is not allowed for this user"
        }
    }

    private inner class WorkerAiRuntime(
        private val runtime: com.gromozeka.domain.service.ResolvedAiRuntime,
        private val workerId: ConversationRuntimeWorkerId,
        override val capabilities: AiRuntimeCapabilities,
        override val tokenEstimator: AiRequestTokenEstimator,
    ) : AiRuntime {
        override suspend fun inspectContext(request: AiRuntimeRequest, allowProviderCount: Boolean): AiContextInspection {
            val target = workerTargetResolver.requireRegistered(workerId, ConversationRuntimeCapability.AI_REQUEST_RESPONSE)
            return remoteClient().inspectContext(target, runtime, null, request.copy(messages = request.originalCollaborationMessages()), allowProviderCount)
        }

        override suspend fun compact(request: AiRuntimeRequest): AiRuntimeResponse {
            val target = workerTargetResolver.requireRegistered(workerId, ConversationRuntimeCapability.AI_REQUEST_RESPONSE)
            return remoteClient().compact(target, runtime, null, request.copy(messages = request.originalCollaborationMessages()))
        }

        override suspend fun call(request: AiRuntimeRequest): AiRuntimeResponse {
            // Normalize on Server too: an older Worker must not replay the UI correction
            // as if the provider had generated it. Reviewer sessions are explicitly isolated.
            val reviewerId = request.options.toolContext["agentResponseDraftId"] as? String
            val forwarded = if (request.options.usagePurpose == "AGENT_RESPONSE_REVIEW" && reviewerId != null) {
                val isolated = "response-review:$reviewerId"
                request.copy(messages = request.messages.map { it.copy(conversationId = com.gromozeka.domain.model.Conversation.Id(isolated)) },
                    options = request.options.copy(toolContext = request.options.toolContext + mapOf("conversationId" to isolated, "threadId" to isolated)))
            } else request.copy(messages = request.originalCollaborationMessages())
            runtime.modelSpec.requireSupportsInputs(request.projectedMessages(runtime.connection.kind))
            val client = remoteClient()
            val target = workerTargetResolver.requireRegistered(workerId, ConversationRuntimeCapability.AI_REQUEST_RESPONSE)
            if (request.options.usagePurpose == com.gromozeka.domain.model.ai.AI_CONTEXT_QUERY_PURPOSE) {
                check(workerTargetResolver.requireRegistered(workerId, ConversationRuntimeCapability.AI_ISOLATED_CONTEXT_QUERY) == target) {
                    "Worker changed during isolated context query authorization"
                }
            }
            if (request.options.usagePurpose == com.gromozeka.domain.model.ai.AI_ISOLATED_CALL_PURPOSE) {
                check(workerTargetResolver.requireRegistered(workerId, ConversationRuntimeCapability.AI_ISOLATED_CALL) == target) {
                    "Worker changed during isolated AI call authorization"
                }
            }
            return client.call(
                target = target,
                runtime = runtime,
                workspaceRootPath = null,
                request = forwarded,
            )
        }

        override fun stream(request: AiRuntimeRequest): Flow<AiRuntimeResponse> =
            throw UnsupportedOperationException(
                "Streaming AI runtime requires a Server-targeted connection; " +
                    "connection targets Worker ${workerId.value}"
            )
    }

    private fun remoteClient(): AiRequestResponseExecutionClient =
        remoteClients.singleOrNull()
            ?: error(
                if (remoteClients.isEmpty()) {
                    "Worker-targeted AI execution requires Worker Gateway transport"
                } else {
                    "Multiple AI request-response transports are configured"
                }
            )
}

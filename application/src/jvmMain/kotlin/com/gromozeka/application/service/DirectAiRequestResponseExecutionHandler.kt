package com.gromozeka.application.service

import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaRequest
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaSnapshot
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.AiEmbeddingResponse
import com.gromozeka.domain.service.AiRequestResponseExecutionHandler
import com.gromozeka.domain.service.AiSpeechSynthesisRequest
import com.gromozeka.domain.service.AiSpeechSynthesisResponse
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.DirectAiEmbeddingProvider
import com.gromozeka.domain.service.DirectAiRuntimeProvider
import com.gromozeka.domain.service.DirectAiSpeechToTextProvider
import com.gromozeka.domain.service.DirectLocalSpeechToTextProvider
import com.gromozeka.domain.service.DirectAiSubscriptionQuotaProvider
import com.gromozeka.domain.service.DirectAiTextToSpeechProvider
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SpeechTranscriptionTarget
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(
    name = ["gromozeka.runtime.worker.enabled"],
    havingValue = "true",
)
class DirectAiRequestResponseExecutionHandler(
    private val runtimeProvider: DirectAiRuntimeProvider,
    private val embeddingProvider: DirectAiEmbeddingProvider,
    private val speechToTextProvider: DirectAiSpeechToTextProvider,
    private val localSpeechToTextProvider: DirectLocalSpeechToTextProvider,
    private val textToSpeechProvider: DirectAiTextToSpeechProvider,
    private val subscriptionQuotaProviders: List<DirectAiSubscriptionQuotaProvider>,
    private val connectionModelsExecutor: com.gromozeka.domain.service.AiConnectionModelsExecutor,
) : AiRequestResponseExecutionHandler {
    override suspend fun listModels(connection: com.gromozeka.domain.model.ai.AiConnection, deadline: kotlin.time.Instant) =
        connectionModelsExecutor.listModels(connection, deadline)

    override suspend fun inspectContext(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest, allowProviderCount: Boolean) =
        runtimeProvider.getRuntime(runtime, workspaceRootPath).inspectContext(request, allowProviderCount)

    override suspend fun compact(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest) =
        runtimeProvider.getRuntime(runtime, workspaceRootPath).compact(request)

    override suspend fun call(
        runtime: ResolvedAiRuntime,
        workspaceRootPath: String?,
        request: AiRuntimeRequest,
    ): AiRuntimeResponse =
        runtimeProvider.getRuntime(runtime, workspaceRootPath).call(request)

    override suspend fun embed(
        runtime: ResolvedAiRuntime,
        request: AiEmbeddingRequest,
    ): AiEmbeddingResponse =
        embeddingProvider.embed(runtime, request)

    override suspend fun transcribe(
        target: SpeechTranscriptionTarget,
        request: AiSpeechTranscriptionRequest,
    ): String = when (target) {
        is SpeechTranscriptionTarget.ConfiguredModel -> speechToTextProvider.transcribe(target.runtime, request)
        is SpeechTranscriptionTarget.LocalWhisper -> localSpeechToTextProvider.transcribe(target.settings, request)
    }

    override suspend fun synthesize(
        runtime: ResolvedAiRuntime,
        request: AiSpeechSynthesisRequest,
    ): AiSpeechSynthesisResponse =
        textToSpeechProvider.synthesize(runtime, request)

    override suspend fun readSubscriptionQuota(
        request: AiSubscriptionQuotaRequest,
    ): AiSubscriptionQuotaSnapshot =
        subscriptionQuotaProviders.singleOrNull { it.supports(request) }?.read(request)
            ?: error(
                if (subscriptionQuotaProviders.none { it.supports(request) }) {
                    "No subscription quota provider registered for ${request.connection.kind}"
                } else {
                    "Multiple subscription quota providers registered for ${request.connection.kind}"
                }
            )
}

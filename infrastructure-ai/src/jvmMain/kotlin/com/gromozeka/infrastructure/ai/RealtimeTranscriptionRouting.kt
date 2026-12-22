package com.gromozeka.infrastructure.ai

import com.gromozeka.domain.model.SpeechAvailabilityException
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.SpeechAvailabilityFailure.Code
import com.gromozeka.domain.model.failSpeechAvailability
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.RealtimeTranscriptionProvider
import com.gromozeka.domain.service.RealtimeTranscriptionSession
import com.gromozeka.domain.service.ResolvedAiRuntime
import org.springframework.stereotype.Service

interface RealtimeTranscriptionBackend {
    fun supports(runtime: ResolvedAiRuntime): Boolean

    fun availabilityFailure(runtime: ResolvedAiRuntime): SpeechAvailabilityFailure?

    suspend fun open(
        userStableId: String,
        runtime: ResolvedAiRuntime,
        languages: List<String>,
        nativeTranslationLanguage: String?,
        sonioxEndpointDetectionEnabled: Boolean,
    ): RealtimeTranscriptionSession
}

@Service
class RoutingRealtimeTranscriptionProvider(
    private val configurations: AiConfigurationProvider,
    private val backends: List<RealtimeTranscriptionBackend>,
) : RealtimeTranscriptionProvider {
    override fun availabilityFailure(selection: AiRuntimeSelection): SpeechAvailabilityFailure? = try {
        val route = resolveRoute(selection)
        route.backend.availabilityFailure(route.runtime)
    } catch (error: SpeechAvailabilityException) {
        error.failure
    } catch (error: Exception) {
        SpeechAvailabilityFailure(Code.UNAVAILABLE, diagnostic = error.message)
    }

    override suspend fun open(
        userStableId: String,
        selection: AiRuntimeSelection,
        languages: List<String>,
        nativeTranslationLanguage: String?,
        sonioxEndpointDetectionEnabled: Boolean,
    ): RealtimeTranscriptionSession {
        val route = resolveRoute(selection)
        return route.backend.open(
            userStableId,
            route.runtime,
            languages,
            nativeTranslationLanguage,
            sonioxEndpointDetectionEnabled,
        )
    }

    private fun resolveRoute(selection: AiRuntimeSelection): Route {
        val runtime = configurations.resolveAiRuntime(selection)
        if (!runtime.connection.enabled) {
            failSpeechAvailability(Code.CONNECTION_DISABLED, "connection" to runtime.connection.id.value)
        }
        if (runtime.connection.executionTarget != AiExecutionTarget.Server) {
            failSpeechAvailability(Code.REALTIME_REQUIRES_SERVER)
        }
        require(AiModelCapability.REALTIME_TRANSCRIPTION in runtime.modelSpec.capabilities) {
            "The selected model does not support Live transcription"
        }
        val matching = backends.filter { it.supports(runtime) }
        require(matching.size == 1) {
            "Expected one Live transcription backend for ${runtime.connection.kind}/" +
                "${runtime.modelConfiguration.providerModelId}, found ${matching.size}"
        }
        return Route(runtime, matching.single())
    }

    private data class Route(
        val runtime: ResolvedAiRuntime,
        val backend: RealtimeTranscriptionBackend,
    )
}

package com.gromozeka.infrastructure.ai.speech

import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.DirectAiSpeechToTextProvider
import com.gromozeka.domain.service.ResolvedAiRuntime
import klog.KLoggers
import org.springframework.stereotype.Service

interface AiSpeechTranscriptionBackend {
    fun supports(runtime: ResolvedAiRuntime): Boolean

    suspend fun transcribe(
        runtime: ResolvedAiRuntime,
        request: AiSpeechTranscriptionRequest,
    ): String
}

@Service
class RoutingAiSpeechToTextProvider(
    private val backends: List<AiSpeechTranscriptionBackend>,
) : DirectAiSpeechToTextProvider {
    private val log = KLoggers.logger(this)

    override suspend fun transcribe(
        runtime: ResolvedAiRuntime,
        request: AiSpeechTranscriptionRequest,
    ): String {
        log.debug {
            "Transcribing audio (${request.audioData.size} bytes, format=${request.format}, " +
                "connection=${runtime.connection.kind}, model=${runtime.modelConfiguration.providerModelId})"
        }
        if (!request.hasTranscribableAudio()) {
            log.debug { "Speech transcription audio is shorter than 0.1 seconds" }
            return ""
        }
        require(AiModelCapability.SPEECH_TO_TEXT in runtime.modelSpec.capabilities) {
            "The selected model does not support speech transcription"
        }
        val matching = backends.filter { it.supports(runtime) }
        require(matching.size == 1) {
            "Expected one speech transcription backend for ${runtime.connection.kind}/" +
                "${runtime.modelConfiguration.providerModelId}, found ${matching.size}"
        }
        return matching.single().transcribe(runtime, request)
    }
}

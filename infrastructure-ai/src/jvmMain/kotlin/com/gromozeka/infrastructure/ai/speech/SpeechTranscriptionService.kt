package com.gromozeka.infrastructure.ai.speech

import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.AiRequestResponseExecutionClient
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.ConversationRuntimeCapability
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ConversationRuntimeWorkerTargetResolver
import com.gromozeka.domain.service.DirectAiSpeechToTextProvider
import com.gromozeka.domain.service.DirectLocalSpeechToTextProvider
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.domain.service.SpeechTranscriptionTarget
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(
    name = ["gromozeka.runtime.worker.enabled"],
    havingValue = "false",
    matchIfMissing = true,
)
class SpeechTranscriptionService(
    private val settingsProvider: SettingsProvider,
    private val aiConfigurationProvider: AiConfigurationProvider,
    private val aiProvider: DirectAiSpeechToTextProvider,
    private val localProvider: DirectLocalSpeechToTextProvider,
    private val workerTargetResolver: ConversationRuntimeWorkerTargetResolver,
    private val remoteClients: List<AiRequestResponseExecutionClient>,
) {
    suspend fun transcribe(
        audioData: ByteArray,
        format: SpeechAudioFormat,
        language: String? = null,
        prompt: String? = null,
    ): String {
        val configured = configuredRequest(audioData, format, language, prompt)
        return when (val executionTarget = configured.executionTarget) {
            AiExecutionTarget.Server -> transcribeDirect(configured.target, configured.request)
            is AiExecutionTarget.Worker -> remoteClient().transcribe(
                target = workerTargetResolver.requireOnline(
                    ConversationRuntimeWorkerId(executionTarget.workerId),
                    ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
                ),
                transcriptionTarget = configured.target,
                request = configured.request,
            )
        }
    }

    private suspend fun transcribeDirect(
        target: SpeechTranscriptionTarget,
        request: AiSpeechTranscriptionRequest,
    ): String = when (target) {
        is SpeechTranscriptionTarget.ConfiguredModel -> aiProvider.transcribe(target.runtime, request)
        is SpeechTranscriptionTarget.LocalWhisper -> localProvider.transcribe(target.settings, request)
    }

    private fun configuredRequest(
        audioData: ByteArray,
        format: SpeechAudioFormat,
        language: String?,
        prompt: String?,
    ): ConfiguredSpeechTranscription {
        val settings = settingsProvider.userProfile.speechSettings.speechToText
        val requestedLanguage = language?.trim()?.takeIf { it.isNotBlank() }
            ?: settings.mainLanguageCode
        val request = AiSpeechTranscriptionRequest(
            audioData = audioData,
            format = format,
            language = requestedLanguage,
            prompt = prompt,
        )
        return when (settings.backend) {
            UserProfile.SpeechSettings.SpeechToText.Backend.LOCAL_WHISPER ->
                ConfiguredSpeechTranscription(
                    executionTarget = settings.localWhisper.executionTarget,
                    target = SpeechTranscriptionTarget.LocalWhisper(settings.localWhisper),
                    request = request,
                )

            UserProfile.SpeechSettings.SpeechToText.Backend.CONFIGURED_MODEL -> {
                val runtime = aiConfigurationProvider.resolveAiRuntime(AiRuntimeAssignment.Purpose.SPEECH_TO_TEXT)
                ConfiguredSpeechTranscription(
                    executionTarget = runtime.connection.executionTarget,
                    target = SpeechTranscriptionTarget.ConfiguredModel(runtime),
                    request = request,
                )
            }
        }
    }

    private fun remoteClient(): AiRequestResponseExecutionClient =
        remoteClients.singleOrNull()
            ?: error(
                if (remoteClients.isEmpty()) {
                    "Worker-targeted speech transcription requires Worker Gateway transport"
                } else {
                    "Multiple AI request-response transports are configured"
                }
            )

    private data class ConfiguredSpeechTranscription(
        val executionTarget: AiExecutionTarget,
        val target: SpeechTranscriptionTarget,
        val request: AiSpeechTranscriptionRequest,
    )
}

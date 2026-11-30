package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiHttpCallBudget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.service.AiCallAdmission
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.infrastructure.ai.runtime.SdkHttpSupport
import com.gromozeka.infrastructure.ai.speech.AiSpeechTranscriptionBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import org.springframework.stereotype.Component

@Component
class SonioxSpeechTranscriptionBackend(
    private val settingsProvider: SettingsProvider,
    private val admission: AiCallAdmission,
) : AiSpeechTranscriptionBackend {
    override fun supports(runtime: ResolvedAiRuntime): Boolean =
        runtime.connection.kind == AiConnection.Kind.SONIOX_API &&
            AiModelCapability.SPEECH_TO_TEXT in runtime.modelSpec.capabilities &&
            AiModelCapability.REALTIME_TRANSCRIPTION !in runtime.modelSpec.capabilities

    override suspend fun transcribe(
        runtime: ResolvedAiRuntime,
        request: AiSpeechTranscriptionRequest,
    ): String {
        val connection = requireNotNull(runtime.connection as? AiConnection.SonioxApi) {
            "Soniox speech transcription requires a Soniox API connection"
        }
        val languageHints = request.language
            ?.takeUnless { it.equals("auto", ignoreCase = true) }
            ?.let(::normalizeSonioxLanguageCode)
            ?.let(::listOf)
            .orEmpty()
        val context = request.prompt?.trim()?.takeIf(String::isNotEmpty)
        require(context == null || context.length <= 10_000) {
            "Soniox context must not exceed 10,000 characters"
        }
        val client = SonioxAsyncSttClient(
            configuredBaseUrl = connection.baseUrl,
            apiKey = SdkHttpSupport.token(connection, settingsProvider, "SONIOX_API_KEY"),
            httpSettings = connection.httpSettings,
        )
        val admitted = admission.openSession(runtime.modelConfiguration, "SPEECH_TO_TEXT")
        var outcome = AiAdmissionOutcome.FAILED
        try {
            val timeoutMillis = (runtime.modelConfiguration.defaultParameters.timeoutSeconds
                ?: AiHttpCallBudget.DEFAULT_TIMEOUT_SECONDS) * 1_000L
            return withTimeout(timeoutMillis) {
                client.transcribe(
                    model = runtime.modelConfiguration.providerModelId,
                    wav = request.audioData,
                    languages = languageHints,
                    contextText = context,
                ).also { outcome = AiAdmissionOutcome.SUCCEEDED }
            }
        } catch (error: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) {
                outcome = AiAdmissionOutcome.CANCELLED
                throw error
            }
            throw IllegalStateException("Soniox speech-to-text request timed out", error)
        } catch (error: CancellationException) {
            outcome = AiAdmissionOutcome.CANCELLED
            throw error
        } catch (error: Exception) {
            throw IllegalStateException("Soniox speech-to-text request failed: ${error.message}", error)
        } finally {
            admitted.finish(outcome)
        }
    }
}

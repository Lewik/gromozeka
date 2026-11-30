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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.springframework.stereotype.Component

@Component
class SonioxSpeechTranscriptionBackend(
    private val settingsProvider: SettingsProvider,
    private val admission: AiCallAdmission,
) : AiSpeechTranscriptionBackend {
    override fun supports(runtime: ResolvedAiRuntime): Boolean =
        runtime.connection.kind == AiConnection.Kind.SONIOX_API &&
            AiModelCapability.REALTIME_TRANSCRIPTION in runtime.modelSpec.capabilities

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
        val collector = SonioxBoundedTranscriptCollector()
        val configuration = SonioxRealtimeSttConfiguration(
            baseUrl = connection.baseUrl ?: DEFAULT_SONIOX_REALTIME_URL,
            apiKey = SdkHttpSupport.token(connection, settingsProvider, "SONIOX_API_KEY"),
            model = runtime.modelConfiguration.providerModelId,
            audioFormat = SonioxRealtimeAudioFormat.AUTO,
            languages = languageHints,
            enableLanguageIdentification = true,
            enableSpeakerDiarization = false,
            enableEndpointDetection = false,
            contextText = context,
            httpSettings = connection.httpSettings,
        )
        val admitted = admission.openSession(runtime.modelConfiguration, "SPEECH_TO_TEXT")
        val session = SonioxRealtimeSttSession(
            configuration = configuration,
            onResponse = collector::accept,
        )
        var outcome = AiAdmissionOutcome.FAILED
        try {
            val timeoutMillis = (runtime.modelConfiguration.defaultParameters.timeoutSeconds
                ?: AiHttpCallBudget.DEFAULT_TIMEOUT_SECONDS) * 1_000L
            return withTimeout(timeoutMillis) {
                session.start()
                var offset = 0
                while (offset < request.audioData.size) {
                    val end = minOf(offset + SONIOX_MAX_AUDIO_FRAME_BYTES, request.audioData.size)
                    session.appendAudio(request.audioData.copyOfRange(offset, end))
                    offset = end
                }
                session.finishInput()
                collector.result().also { outcome = AiAdmissionOutcome.SUCCEEDED }
            }
        } catch (error: TimeoutCancellationException) {
            throw IllegalStateException("Soniox speech-to-text request timed out", error)
        } catch (error: CancellationException) {
            outcome = AiAdmissionOutcome.CANCELLED
            throw error
        } catch (error: Exception) {
            throw IllegalStateException("Soniox speech-to-text request failed: ${error.message}", error)
        } finally {
            withContext(NonCancellable) {
                session.close()
                admitted.finish(outcome)
            }
        }
    }
}

internal class SonioxBoundedTranscriptCollector {
    private val stable = StringBuilder()
    private var latestDraft: List<SonioxRealtimeToken> = emptyList()
    private var finished = false

    @Synchronized
    fun accept(response: SonioxRealtimeResponse) {
        check(!finished) { "Soniox returned data after the bounded transcription finished" }
        var sawNonFinal = false
        response.tokens.forEach { token ->
            require(token.translationStatus in setOf(null, "none")) {
                "Unexpected Soniox translation token in speech transcription"
            }
            if (token.isFinal) {
                check(!sawNonFinal) { "Soniox final token followed a provisional token in one response" }
                if (token.text !in setOf("<end>", "<fin>")) stable.append(token.text)
            } else {
                sawNonFinal = true
            }
        }
        latestDraft = response.tokens.filterNot { it.isFinal }
        if (response.finished) {
            check(latestDraft.isEmpty()) { "Soniox bounded transcription ended with provisional tokens" }
            finished = true
        }
    }

    @Synchronized
    fun result(): String {
        check(finished) { "Soniox bounded transcription did not finish" }
        return stable.toString().trim()
    }
}

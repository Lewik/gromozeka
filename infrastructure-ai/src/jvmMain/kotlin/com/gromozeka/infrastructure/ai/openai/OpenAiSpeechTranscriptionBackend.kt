package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.service.AiCallAdmission
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.infrastructure.ai.runtime.SdkHttpCallExecutor
import com.gromozeka.infrastructure.ai.speech.AiSpeechTranscriptionBackend
import com.openai.models.audio.AudioResponseFormat
import com.openai.models.audio.transcriptions.TranscriptionCreateParams
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component

@Component
class OpenAiSpeechTranscriptionBackend(
    private val clientFactory: OpenAiSdkClientFactory,
    private val admission: AiCallAdmission,
) : AiSpeechTranscriptionBackend {
    override fun supports(runtime: ResolvedAiRuntime): Boolean =
        runtime.connection.kind in setOf(AiConnection.Kind.OPENAI_API, AiConnection.Kind.OPENAI_COMPATIBLE)

    override suspend fun transcribe(
        runtime: ResolvedAiRuntime,
        request: AiSpeechTranscriptionRequest,
    ): String = withContext(Dispatchers.IO) {
        val executor = SdkHttpCallExecutor(
            runtime.connection,
            runtime.modelConfiguration.defaultParameters.timeoutSeconds,
            admission = admission,
            modelConfiguration = runtime.modelConfiguration,
        ) { end -> clientFactory.createInferenceClient(runtime.connection, end) }
        val tempFile = File.createTempFile("gromozeka-stt", ".${request.format.fileExtension}")

        try {
            tempFile.writeBytes(request.audioData)
            val params = TranscriptionCreateParams.builder()
                .file(tempFile.toPath())
                .model(runtime.modelConfiguration.providerModelId)
                .responseFormat(AudioResponseFormat.JSON)
                .temperature(0.0)
                .apply {
                    request.language
                        ?.takeUnless { it.equals("auto", ignoreCase = true) }
                        ?.let { languages(listOf(it)) }
                    request.prompt?.trim()?.takeIf { it.isNotBlank() }?.let(::prompt)
                }
                .build()
            executor.call(AiRuntimeOptions(usagePurpose = "SPEECH_TO_TEXT")) { client, remaining, _ ->
                client.async().audio().transcriptions().create(
                    params,
                    com.openai.core.RequestOptions.builder().timeout(remaining).build(),
                ).thenApply { it.asTranscription().text() }
            }
        } catch (error: Exception) {
            throw IllegalStateException("Speech-to-text request failed: ${error.message}", error)
        } finally {
            tempFile.delete()
        }
    }
}

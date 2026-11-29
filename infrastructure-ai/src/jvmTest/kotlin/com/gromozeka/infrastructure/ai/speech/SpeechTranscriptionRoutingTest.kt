package com.gromozeka.infrastructure.ai.speech

import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.shared.audio.SpeechPcmWav
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SpeechTranscriptionRoutingTest {
    @Test
    fun `routes a bounded recording to the one backend supporting the selected runtime`() = runBlocking {
        val expected = RecordingBackend("selected") { it.modelConfiguration.providerModelId == "selected" }
        val other = RecordingBackend("other") { false }
        val provider = RoutingAiSpeechToTextProvider(listOf(other, expected))
        val request = request(pcmBytes = 6_400)

        assertEquals("selected", provider.transcribe(runtime(), request))
        assertEquals(listOf(request), expected.requests)
        assertEquals(emptyList(), other.requests)
    }

    @Test
    fun `short recordings finish without opening a provider backend`() = runBlocking {
        val backend = RecordingBackend("unexpected") { true }
        val provider = RoutingAiSpeechToTextProvider(listOf(backend))

        assertEquals("", provider.transcribe(runtime(), request(pcmBytes = 1_000)))
        assertEquals(emptyList(), backend.requests)
    }

    @Test
    fun `missing or ambiguous runtime adapters fail explicitly`() = runBlocking {
        val request = request(pcmBytes = 6_400)
        assertFailsWith<IllegalArgumentException> {
            RoutingAiSpeechToTextProvider(emptyList()).transcribe(runtime(), request)
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingAiSpeechToTextProvider(listOf(
                RecordingBackend("one") { true },
                RecordingBackend("two") { true },
            )).transcribe(runtime(), request)
        }
        Unit
    }

    private fun request(pcmBytes: Int) = AiSpeechTranscriptionRequest(
        audioData = SpeechPcmWav.encode(ByteArray(pcmBytes)),
        format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
        language = "en",
        prompt = "Gromozeka",
    )

    private fun runtime(): ResolvedAiRuntime {
        val connection = AiConnection.OpenAiApi(
            id = AiConnection.Id("speech-connection"),
            displayName = "Speech",
            enabled = true,
        )
        val configuration = AiModelConfiguration(
            id = AiModelConfiguration.Id("speech-configuration"),
            connectionId = connection.id,
            providerModelId = "selected",
            displayName = "Selected",
        )
        return ResolvedAiRuntime(
            connection = connection,
            modelConfiguration = configuration,
            modelSpec = AiModelSpec(
                id = configuration.providerModelId,
                provider = AiProvider.OPENAI,
                capabilities = setOf(AiModelCapability.SPEECH_TO_TEXT),
            ),
        )
    }

    private class RecordingBackend(
        private val result: String,
        private val predicate: (ResolvedAiRuntime) -> Boolean,
    ) : AiSpeechTranscriptionBackend {
        val requests = mutableListOf<AiSpeechTranscriptionRequest>()

        override fun supports(runtime: ResolvedAiRuntime): Boolean = predicate(runtime)

        override suspend fun transcribe(
            runtime: ResolvedAiRuntime,
            request: AiSpeechTranscriptionRequest,
        ): String {
            requests += request
            return result
        }
    }
}

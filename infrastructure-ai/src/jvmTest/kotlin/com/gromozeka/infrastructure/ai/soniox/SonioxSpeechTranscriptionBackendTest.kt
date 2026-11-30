package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.AppMode
import com.gromozeka.domain.model.SecretRef
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.infrastructure.ai.runtime.TestAiAdmission
import com.gromozeka.shared.audio.SpeechPcmWav
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SonioxSpeechTranscriptionBackendTest {
    @Test
    fun `bounded transcription streams the complete wav and drains final tokens`() = runBlocking {
        val pcm = ByteArray(64_000) { index -> (index % 251).toByte() }
        val wav = SpeechPcmWav.encode(pcm)
        val admission = TestAiAdmission()

        withSocket { endpoint, receivedAudio ->
            val runtime = runtime(endpoint)
            val backend = SonioxSpeechTranscriptionBackend(TestSettings, admission)
            val text = backend.transcribe(
                runtime,
                AiSpeechTranscriptionRequest(
                    audioData = wav,
                    format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
                    language = "ru-RU",
                    prompt = "Gromozeka is a product name.",
                ),
            )

            assertEquals("Привет, мир!", text)
            assertContentEquals(wav, receivedAudio.await())
        }

        assertEquals(AiAdmissionOutcome.SUCCEEDED, admission.completed.single().second)
    }

    @Test
    fun `real Soniox bounded transcription accepts a wav container`() = runBlocking {
        if (!System.getenv("GROMOZEKA_SONIOX_SPEECH_SMOKE").equals("true", ignoreCase = true)) return@runBlocking
        val wavPath = requireNotNull(System.getenv("GROMOZEKA_SONIOX_SPEECH_WAV")) {
            "GROMOZEKA_SONIOX_SPEECH_WAV is required for the Soniox speech smoke test"
        }
        val wav = Files.readAllBytes(Path.of(wavPath))
        SpeechPcmWav.requireValid(wav)
        val admission = TestAiAdmission()
        val backend = SonioxSpeechTranscriptionBackend(TestSettings, admission)
        val text = backend.transcribe(
            runtime(
                endpoint = null,
                apiKey = SecretRef.EnvironmentVariable("SONIOX_API_KEY"),
            ),
            AiSpeechTranscriptionRequest(
                audioData = wav,
                format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
                language = System.getenv("GROMOZEKA_SONIOX_SPEECH_LANGUAGE")?.trim()?.ifEmpty { null } ?: "auto",
                prompt = "Gromozeka and Soniox are product names.",
            ),
        )

        println("SONIOX_SPEECH_TEXT=$text")
        assertTrue(text.isNotBlank(), "Soniox returned an empty bounded transcription")
        val missing = System.getenv("GROMOZEKA_SONIOX_SPEECH_EXPECTED")
            ?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            .orEmpty()
            .filter { expected -> !text.contains(expected, ignoreCase = true) }
        assertTrue(missing.isEmpty(), "Soniox missing=$missing text=$text")
        assertEquals(AiAdmissionOutcome.SUCCEEDED, admission.completed.single().second)
    }

    private suspend fun withSocket(
        body: suspend (endpoint: String, receivedAudio: CompletableDeferred<ByteArray>) -> Unit,
    ) {
        val receivedAudio = CompletableDeferred<ByteArray>()
        val completed = CompletableDeferred<Unit>()
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                webSocket("/transcribe-websocket") {
                    try {
                        assertEquals("Bearer synthetic-token", call.request.headers["Authorization"])
                        val configuration = receiveJson()
                        assertEquals("stt-rt-v6", configuration.getValue("model").jsonPrimitive.content)
                        assertEquals("auto", configuration.getValue("audio_format").jsonPrimitive.content)
                        assertEquals(
                            listOf("ru"),
                            configuration.getValue("language_hints").jsonArray.map { it.jsonPrimitive.content },
                        )
                        assertEquals(
                            "Gromozeka is a product name.",
                            configuration.getValue("context").jsonObject.getValue("text").jsonPrimitive.content,
                        )
                        val audio = ByteArrayOutputStream()
                        while (true) {
                            when (val frame = incoming.receive()) {
                                is Frame.Binary -> audio.write(frame.readBytes())
                                is Frame.Text -> {
                                    assertEquals("", frame.readText())
                                    break
                                }
                                else -> error("Unexpected Soniox client frame: ${frame.frameType}")
                            }
                        }
                        receivedAudio.complete(audio.toByteArray())
                        outgoing.send(Frame.Text("""
                            {"tokens":[{"text":"Привет","is_final":true},{"text":", мир!","is_final":true}],
                             "final_audio_proc_ms":2000,"total_audio_proc_ms":2000}
                        """.trimIndent()))
                        outgoing.send(Frame.Text("""
                            {"tokens":[],"final_audio_proc_ms":2000,"total_audio_proc_ms":2000,"finished":true}
                        """.trimIndent()))
                        completed.complete(Unit)
                    } catch (error: Throwable) {
                        receivedAudio.completeExceptionally(error)
                        completed.completeExceptionally(error)
                        throw error
                    }
                }
            }
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            body("http://127.0.0.1:$port/transcribe-websocket", receivedAudio)
            withTimeout(2_000) { completed.await() }
        } finally {
            server.stop(0, 1_000)
        }
    }

    private suspend fun DefaultWebSocketServerSession.receiveJson() =
        Json.parseToJsonElement((incoming.receive() as Frame.Text).readText()).jsonObject

    private fun runtime(
        endpoint: String?,
        apiKey: SecretRef = SecretRef.Inline("synthetic-token"),
    ): ResolvedAiRuntime {
        val connection = AiConnection.SonioxApi(
            id = AiConnection.Id("soniox-test"),
            displayName = "Soniox test",
            enabled = true,
            baseUrl = endpoint,
            apiKey = apiKey,
            executionTarget = AiExecutionTarget.Server,
        )
        val configuration = AiModelConfiguration(
            id = AiModelConfiguration.Id("soniox-test-stt"),
            connectionId = connection.id,
            providerModelId = "stt-rt-v6",
            displayName = "Soniox STT",
            defaultParameters = AiModelConfiguration.DefaultParameters(timeoutSeconds = 10),
        )
        val spec = AiModelSpec(
            id = configuration.providerModelId,
            provider = AiProvider.SONIOX,
            capabilities = setOf(AiModelCapability.SPEECH_TO_TEXT, AiModelCapability.REALTIME_TRANSCRIPTION),
        )
        return ResolvedAiRuntime(connection, configuration, spec)
    }

    private object TestSettings : SettingsProvider {
        override val userProfile = UserProfile()
        override val userDeviceSettings = UserDeviceSettings.Desktop()
        override val mode = AppMode.TEST
        override val homeDirectory = System.getProperty("java.io.tmpdir")
        override fun resolveSecret(secretRef: SecretRef?): String? = when (secretRef) {
            is SecretRef.Inline -> secretRef.value
            is SecretRef.EnvironmentVariable -> System.getenv(secretRef.name)
            else -> null
        }
    }
}

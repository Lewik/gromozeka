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
import com.gromozeka.domain.model.ai.AiHttpSettings
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.infrastructure.ai.runtime.TestAiAdmission
import com.gromozeka.shared.audio.SpeechPcmWav
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SonioxSpeechTranscriptionBackendTest {
    @Test
    fun `bounded transcription uploads wav polls result and removes remote resources`() = runBlocking {
        val wav = SpeechPcmWav.encode(ByteArray(64_000) { index -> (index % 251).toByte() })
        val admission = TestAiAdmission()
        val deleted = mutableListOf<String>()
        val failure = AtomicReference<Throwable?>(null)
        val polls = AtomicInteger()

        withServer({ exchange ->
            try {
                assertEquals("Bearer synthetic-token", exchange.requestHeaders.getFirst("Authorization"))
                when (exchange.requestMethod to exchange.requestURI.path) {
                    "POST" to "/v1/files" -> {
                        assertTrue(exchange.requestHeaders.getFirst("Content-Type").startsWith("multipart/form-data; boundary="))
                        assertTrue(exchange.requestBody.readBytes().containsSubsequence(wav))
                        exchange.json(201, """{"id":"$FILE_ID","filename":"speech.wav","size":${wav.size},"created_at":"2026-01-01T00:00:00Z"}""")
                    }
                    "POST" to "/v1/transcriptions" -> {
                        val body = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
                        assertEquals("stt-async-v6", body.getValue("model").jsonPrimitive.content)
                        assertEquals(FILE_ID, body.getValue("file_id").jsonPrimitive.content)
                        assertEquals(listOf("ru"), body.getValue("language_hints").jsonArray.map { it.jsonPrimitive.content })
                        assertEquals("Gromozeka is a product name.",
                            body.getValue("context").jsonObject.getValue("text").jsonPrimitive.content)
                        exchange.json(201, transcription("queued"))
                    }
                    "GET" to "/v1/transcriptions/$TRANSCRIPTION_ID" -> {
                        exchange.json(200, transcription(if (polls.incrementAndGet() == 1) "processing" else "completed"))
                    }
                    "GET" to "/v1/transcriptions/$TRANSCRIPTION_ID/transcript" -> {
                        exchange.json(200, """{"id":"$TRANSCRIPTION_ID","text":"Привет, мир!","tokens":[]}""")
                    }
                    "DELETE" to "/v1/transcriptions/$TRANSCRIPTION_ID" -> {
                        deleted += "transcription"
                        exchange.sendResponseHeaders(204, -1)
                    }
                    "DELETE" to "/v1/files/$FILE_ID" -> {
                        deleted += "file"
                        exchange.sendResponseHeaders(204, -1)
                    }
                    else -> error("Unexpected Soniox request: ${exchange.requestMethod} ${exchange.requestURI}")
                }
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
                runCatching { exchange.json(500, """{"error_type":"fixture_failed","message":"fixture failed"}""") }
            } finally {
                exchange.close()
            }
        }) { endpoint ->
            val text = SonioxSpeechTranscriptionBackend(TestSettings, admission).transcribe(
                runtime(endpoint),
                request(wav, language = "rus", prompt = "Gromozeka is a product name."),
            )
            assertEquals("Привет, мир!", text)
        }

        failure.get()?.let { throw AssertionError("Soniox fixture failed", it) }
        assertEquals(listOf("transcription", "file"), deleted)
        assertEquals(AiAdmissionOutcome.SUCCEEDED, admission.completed.single().second)
    }

    @Test
    fun `complete 429 rejection respects configured attempt limit`() = runBlocking {
        for (maxAttempts in listOf(1, 3)) {
            val wav = SpeechPcmWav.encode(ByteArray(3_200))
            val polls = AtomicInteger()
            val admission = TestAiAdmission()
            withServer({ exchange ->
                when (exchange.requestMethod to exchange.requestURI.path) {
                    "POST" to "/v1/files" -> exchange.json(201, """{"id":"$FILE_ID"}""")
                    "POST" to "/v1/transcriptions" -> exchange.json(201, transcription("queued"))
                    "GET" to "/v1/transcriptions/$TRANSCRIPTION_ID" -> {
                        if (polls.incrementAndGet() == 1) {
                            exchange.responseHeaders.set("Retry-After", "0")
                            exchange.json(429, """{"error_type":"rate_limited","message":"try again"}""")
                        } else {
                            exchange.json(200, transcription("completed"))
                        }
                    }
                    "GET" to "/v1/transcriptions/$TRANSCRIPTION_ID/transcript" ->
                        exchange.json(200, """{"id":"$TRANSCRIPTION_ID","text":"done","tokens":[]}""")
                    "DELETE" to "/v1/transcriptions/$TRANSCRIPTION_ID",
                    "DELETE" to "/v1/files/$FILE_ID" -> exchange.sendResponseHeaders(204, -1)
                    else -> error("Unexpected Soniox request: ${exchange.requestMethod} ${exchange.requestURI}")
                }
                exchange.close()
            }) { endpoint ->
                val operation: suspend () -> String = {
                    SonioxSpeechTranscriptionBackend(TestSettings, admission).transcribe(
                        runtime(endpoint, maxAttempts = maxAttempts),
                        request(wav),
                    )
                }
                if (maxAttempts == 1) {
                    assertFailsWith<IllegalStateException> { operation() }
                    assertEquals(AiAdmissionOutcome.FAILED, admission.completed.single().second)
                } else {
                    assertEquals("done", operation())
                    assertEquals(AiAdmissionOutcome.SUCCEEDED, admission.completed.single().second)
                }
            }
            assertEquals(if (maxAttempts == 1) 1 else 2, polls.get())
        }
    }

    @Test
    fun `complete server failure is never retried`() = runBlocking {
        val wav = SpeechPcmWav.encode(ByteArray(3_200))
        val polls = AtomicInteger()
        val admission = TestAiAdmission()
        withServer({ exchange ->
            when (exchange.requestMethod to exchange.requestURI.path) {
                "POST" to "/v1/files" -> exchange.json(201, """{"id":"$FILE_ID"}""")
                "POST" to "/v1/transcriptions" -> exchange.json(201, transcription("queued"))
                "GET" to "/v1/transcriptions/$TRANSCRIPTION_ID" -> {
                    polls.incrementAndGet()
                    exchange.json(503, """{"error_type":"unavailable","message":"not now"}""")
                }
                "DELETE" to "/v1/transcriptions/$TRANSCRIPTION_ID",
                "DELETE" to "/v1/files/$FILE_ID" -> exchange.sendResponseHeaders(204, -1)
                else -> error("Unexpected Soniox request: ${exchange.requestMethod} ${exchange.requestURI}")
            }
            exchange.close()
        }) { endpoint ->
            assertFailsWith<IllegalStateException> {
                SonioxSpeechTranscriptionBackend(TestSettings, admission).transcribe(
                    runtime(endpoint, maxAttempts = 3),
                    request(wav),
                )
            }
        }
        assertEquals(1, polls.get())
        assertEquals(AiAdmissionOutcome.FAILED, admission.completed.single().second)
    }

    @Test
    fun `parent timeout remains cancellation`() = runBlocking {
        val admission = TestAiAdmission()
        withSlowUploadServer { endpoint ->
            assertFailsWith<TimeoutCancellationException> {
                withTimeout(100) {
                    SonioxSpeechTranscriptionBackend(TestSettings, admission).transcribe(
                        runtime(endpoint, timeoutSeconds = 10),
                        request(SpeechPcmWav.encode(ByteArray(3_200))),
                    )
                }
            }
        }
        assertEquals(AiAdmissionOutcome.CANCELLED, admission.completed.single().second)
    }

    @Test
    fun `backend timeout is reported as failure`() = runBlocking {
        val admission = TestAiAdmission()
        withSlowUploadServer { endpoint ->
            val error = assertFailsWith<IllegalStateException> {
                SonioxSpeechTranscriptionBackend(TestSettings, admission).transcribe(
                    runtime(endpoint, timeoutSeconds = 1),
                    request(SpeechPcmWav.encode(ByteArray(3_200))),
                )
            }
            assertTrue(error.message.orEmpty().contains("timed out"))
        }
        assertEquals(AiAdmissionOutcome.FAILED, admission.completed.single().second)
    }

    @Test
    fun `realtime regional endpoint maps to matching REST region`() {
        assertEquals(
            "https://api.eu.soniox.com",
            sonioxApiBaseUrl("https://stt-rt.eu.soniox.com/transcribe-websocket"),
        )
        assertEquals("http://127.0.0.1:8080", sonioxApiBaseUrl("http://127.0.0.1:8080/v1"))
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
        val text = SonioxSpeechTranscriptionBackend(TestSettings, admission).transcribe(
            runtime(endpoint = null, apiKey = SecretRef.EnvironmentVariable("SONIOX_API_KEY")),
            request(
                wav = wav,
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

    private suspend fun withSlowUploadServer(body: suspend (String) -> Unit) {
        withServer({ exchange ->
            Thread.sleep(2_000)
            runCatching { exchange.json(500, """{"error_type":"too_late","message":"too late"}""") }
            exchange.close()
        }, body)
    }

    private suspend fun withServer(
        handler: (HttpExchange) -> Unit,
        body: suspend (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/", handler)
        server.start()
        try {
            body("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun runtime(
        endpoint: String?,
        apiKey: SecretRef = SecretRef.Inline("synthetic-token"),
        timeoutSeconds: Int = 10,
        maxAttempts: Int = 3,
    ): ResolvedAiRuntime {
        val connection = AiConnection.SonioxApi(
            id = AiConnection.Id("soniox-test"),
            displayName = "Soniox test",
            enabled = true,
            baseUrl = endpoint,
            apiKey = apiKey,
            executionTarget = AiExecutionTarget.Server,
            httpSettings = AiHttpSettings(maxAttempts = maxAttempts),
        )
        val configuration = AiModelConfiguration(
            id = AiModelConfiguration.Id("soniox-test-stt"),
            connectionId = connection.id,
            providerModelId = "stt-async-v6",
            displayName = "Soniox STT",
            defaultParameters = AiModelConfiguration.DefaultParameters(timeoutSeconds = timeoutSeconds),
        )
        val spec = AiModelSpec(
            id = configuration.providerModelId,
            provider = AiProvider.SONIOX,
            capabilities = setOf(AiModelCapability.SPEECH_TO_TEXT, AiModelCapability.SPEAKER_DIARIZATION),
        )
        return ResolvedAiRuntime(connection, configuration, spec)
    }

    private fun request(
        wav: ByteArray,
        language: String? = "auto",
        prompt: String? = null,
    ) = AiSpeechTranscriptionRequest(
        audioData = wav,
        format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
        language = language,
        prompt = prompt,
    )

    private fun transcription(status: String): String =
        """{"id":"$TRANSCRIPTION_ID","status":"$status","model":"stt-async-v6","filename":"speech.wav","enable_speaker_diarization":false,"enable_language_identification":true}"""

    private fun HttpExchange.json(status: Int, content: String) {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun ByteArray.containsSubsequence(candidate: ByteArray): Boolean {
        if (candidate.isEmpty() || candidate.size > size) return false
        outer@ for (offset in 0..size - candidate.size) {
            for (index in candidate.indices) if (this[offset + index] != candidate[index]) continue@outer
            return true
        }
        return false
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

    private companion object {
        const val FILE_ID = "84c32fc6-4fb5-4e7a-b656-b5ec70493753"
        const val TRANSCRIPTION_ID = "73d4357d-cad2-4338-a60d-ec6f2044f721"
    }
}

package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.SpeechAvailabilityFailure.Code
import com.gromozeka.domain.model.SpeechAvailabilityException
import com.gromozeka.domain.model.failSpeechAvailability
import com.gromozeka.domain.model.SpeechAudioSource
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.SettingsProvider
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.service.AiCallAdmission
import com.gromozeka.domain.service.AiAdmittedSession
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.springframework.stereotype.Service
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.math.roundToInt

@Service
class OpenAiRealtimeTranscriptionService(
    private val settingsProvider: SettingsProvider,
    private val aiConfigurationProvider: AiConfigurationProvider,
    private val clientFactory: OpenAiSdkClientFactory,
    private val admission: AiCallAdmission,
) {
    fun availabilityFailure(): SpeechAvailabilityFailure? =
        runCatching {
            resolveConfiguration()
            null
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            (error as? SpeechAvailabilityException)?.failure
                ?: SpeechAvailabilityFailure(Code.PROVIDER_VAD_UNAVAILABLE, diagnostic = error.message)
        }

    suspend fun start(
        userStableId: String,
        languageCode: String?,
        prompt: String?,
    ): OpenAiRealtimeTranscriptionSession {
        val (modelConfiguration, configuration) = resolveConfiguration(languageCode, prompt)
        val admitted = admission.openSession(modelConfiguration, "SPEECH_TO_TEXT")
        val session = OpenAiRealtimeTranscriptionSession(configuration, userStableId, admitted)
        try {
            session.start()
            return session
        } catch (error: Throwable) {
            session.stop(AiAdmissionOutcome.FAILED)
            throw error
        }
    }

    private fun resolveConfiguration(
        languageCode: String? = null,
        prompt: String? = null,
    ): Pair<AiModelConfiguration, OpenAiRealtimeTranscriptionConfiguration> {
        val speechToText = settingsProvider.userProfile.speechSettings.speechToText
        if (!speechToText.enabled) failSpeechAvailability(Code.SPEECH_TO_TEXT_DISABLED)
        if (speechToText.backend != UserProfile.SpeechSettings.SpeechToText.Backend.CONFIGURED_MODEL) {
            failSpeechAvailability(Code.PROVIDER_VAD_REQUIRES_OPENAI)
        }
        if (speechToText.audioSource != SpeechAudioSource.CurrentClient) {
            failSpeechAvailability(Code.PROVIDER_VAD_REQUIRES_CLIENT_MICROPHONE)
        }

        val runtime = aiConfigurationProvider.resolveAiRuntime(AiRuntimeAssignment.Purpose.SPEECH_TO_TEXT)
        if (!runtime.connection.enabled) {
            failSpeechAvailability(Code.CONNECTION_DISABLED, "connection" to runtime.connection.id.value)
        }
        if (runtime.connection.executionTarget != AiExecutionTarget.Server) {
            failSpeechAvailability(Code.REALTIME_REQUIRES_SERVER)
        }
        if (runtime.connection.kind != AiConnection.Kind.OPENAI_API) {
            failSpeechAvailability(Code.PROVIDER_VAD_REQUIRES_OPENAI)
        }

        return runtime.modelConfiguration to OpenAiRealtimeTranscriptionConfiguration(
            apiKey = clientFactory.resolveApiKey(runtime.connection),
            baseUrl = clientFactory.resolveBaseUrl(runtime.connection),
            transcriptionModel = REALTIME_TRANSCRIPTION_MODEL,
            languageCode = languageCode?.trim()?.takeIf { it.isNotBlank() && !it.equals("auto", ignoreCase = true) }
                ?: speechToText.mainLanguageCode?.trim()?.takeIf {
                    it.isNotBlank() && !it.equals("auto", ignoreCase = true)
                },
            prompt = prompt?.trim()?.takeIf { it.isNotBlank() },
        )
    }

    private companion object {
        const val REALTIME_TRANSCRIPTION_MODEL = "gpt-transcribe"
    }
}

class OpenAiRealtimeTranscriptionSession internal constructor(
    private val configuration: OpenAiRealtimeTranscriptionConfiguration,
    private val userStableId: String,
    private val admission: AiAdmittedSession,
) {
    private val log = KLoggers.logger(this)
    private val json = Json { ignoreUnknownKeys = true }
    private val eventsChannel = Channel<OpenAiRealtimeTranscriptionEvent>(Channel.UNLIMITED)
    private val textBuffer = StringBuilder()
    private var webSocket: WebSocket? = null
    private val stopMutex = Mutex()
    @Volatile private var failed = false
    val events: Flow<OpenAiRealtimeTranscriptionEvent> = eventsChannel.receiveAsFlow().onCompletion { error ->
        stop(if (error != null || failed) AiAdmissionOutcome.FAILED else AiAdmissionOutcome.SUCCEEDED)
    }

    suspend fun start() {
        val uri = URI.create("${configuration.websocketBaseUrl()}/realtime?intent=transcription")
        val listener = Listener()
        val socket = withContext(Dispatchers.IO) {
            HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .header("Authorization", "Bearer ${configuration.apiKey}")
                .header("OpenAI-Safety-Identifier", userStableId.toSha256())
                .buildAsync(uri, listener)
                .get(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
        webSocket = socket
        sendJson(sessionUpdateEvent())
        eventsChannel.trySend(OpenAiRealtimeTranscriptionEvent.Status("Provider VAD transcription session started"))
    }

    suspend fun appendPcm16(
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        byteOrder: OpenAiRealtimePcmByteOrder,
    ) {
        if (pcm.isEmpty()) return
        require(channels == 1) { "OpenAI realtime transcription currently supports mono PCM input" }
        val pcm24k = resamplePcm16To24kLittleEndian(pcm, sampleRate, byteOrder)
        val base64 = Base64.getEncoder().encodeToString(pcm24k)
        sendJson(
            buildJsonObject {
                put("type", "input_audio_buffer.append")
                put("audio", base64)
            }
        )
    }

    suspend fun stop(outcome: AiAdmissionOutcome = AiAdmissionOutcome.SUCCEEDED): Unit = withContext(NonCancellable) {
        stopMutex.withLock {
            val socket = webSocket
            webSocket = null
            try {
                withContext(Dispatchers.IO) {
                    runCatching { socket?.sendClose(WebSocket.NORMAL_CLOSURE, "stopped")?.get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                }
            } finally { socket?.abort() }
            eventsChannel.trySend(OpenAiRealtimeTranscriptionEvent.Stopped)
            eventsChannel.close()
            admission.finish(outcome)
        }
    }

    private suspend fun sendJson(payload: JsonObject) {
        val text = json.encodeToString(payload)
        val socket = requireNotNull(webSocket) { "OpenAI realtime transcription session is not connected" }
        withContext(Dispatchers.IO) {
            socket.sendText(text, true).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun sessionUpdateEvent(): JsonObject =
        buildJsonObject {
            put("type", "session.update")
            putJsonObject("session") {
                put("type", "transcription")
                putJsonObject("audio") {
                    putJsonObject("input") {
                        putJsonObject("format") {
                            put("type", "audio/pcm")
                            put("rate", OPENAI_SAMPLE_RATE)
                        }
                        putJsonObject("transcription") {
                            put("model", configuration.transcriptionModel)
                            configuration.languageCode?.let { language ->
                                putJsonArray("languages") {
                                    add(language)
                                }
                            }
                            configuration.prompt?.let { put("prompt", it) }
                        }
                        putJsonObject("noise_reduction") {
                            put("type", "near_field")
                        }
                        putJsonObject("turn_detection") {
                            put("type", "semantic_vad")
                            put("eagerness", "low")
                            put("create_response", false)
                            put("interrupt_response", false)
                        }
                    }
                }
            }
        }

    private fun handleMessage(message: String) {
        val payload = runCatching { json.parseToJsonElement(message).jsonObject }
            .getOrElse { error ->
                log.warn(error) { "Failed to parse OpenAI realtime event: ${message.take(500)}" }
                return
            }
        val type = payload["type"]?.jsonPrimitive?.contentOrNull ?: return
        when (type) {
            "session.created", "session.updated" ->
                eventsChannel.trySend(OpenAiRealtimeTranscriptionEvent.Status(type))
            "input_audio_buffer.speech_started" -> {
                val itemId = payload["item_id"]?.jsonPrimitive?.contentOrNull
                if (itemId.isNullOrBlank()) {
                    eventsChannel.trySend(OpenAiRealtimeTranscriptionEvent.Failed("Speech start event is missing item_id"))
                } else {
                    eventsChannel.trySend(OpenAiRealtimeTranscriptionEvent.SpeechStarted(itemId))
                }
            }
            "input_audio_buffer.speech_stopped" ->
                eventsChannel.trySend(OpenAiRealtimeTranscriptionEvent.SpeechStopped)
            "conversation.item.input_audio_transcription.delta" -> {
                val delta = payload["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (delta.isNotBlank()) {
                    eventsChannel.trySend(
                        OpenAiRealtimeTranscriptionEvent.TranscriptDelta(
                            itemId = payload["item_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            delta = delta,
                        )
                    )
                }
            }
            "conversation.item.input_audio_transcription.completed" -> {
                val transcript = payload["transcript"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                eventsChannel.trySend(
                    OpenAiRealtimeTranscriptionEvent.TranscriptCompleted(
                        itemId = payload["item_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        text = transcript,
                    )
                )
            }
            "conversation.item.input_audio_transcription.failed" ->
                fail(payload.openAiErrorMessage())
            "error" ->
                fail(payload.openAiErrorMessage())
            else -> Unit
        }
    }

    private fun fail(message: String) {
        failed = true
        eventsChannel.trySend(OpenAiRealtimeTranscriptionEvent.Failed(message))
        eventsChannel.close()
        runCatching { webSocket?.abort() }
    }

    private inner class Listener : WebSocket.Listener {
        override fun onText(
            webSocket: WebSocket,
            data: CharSequence,
            last: Boolean,
        ): CompletionStage<*>? {
            textBuffer.append(data)
            if (last) {
                val message = textBuffer.toString()
                textBuffer.clear()
                handleMessage(message)
            }
            webSocket.request(1)
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            failed = true
            log.warn(error) { "OpenAI realtime transcription WebSocket failed: ${error.message}" }
            eventsChannel.trySend(
                OpenAiRealtimeTranscriptionEvent.Failed(
                    error.message ?: "OpenAI realtime transcription failed"
                )
            )
            eventsChannel.close(error)
        }

        override fun onClose(
            webSocket: WebSocket,
            statusCode: Int,
            reason: String,
        ): CompletionStage<*>? {
            eventsChannel.trySend(OpenAiRealtimeTranscriptionEvent.Stopped)
            eventsChannel.close()
            return null
        }
    }

    private companion object {
        const val OPENAI_SAMPLE_RATE = 24_000
        const val OPEN_TIMEOUT_SECONDS = 20L
        const val SEND_TIMEOUT_SECONDS = 10L
        const val CLOSE_TIMEOUT_SECONDS = 5L
    }
}

data class OpenAiRealtimeTranscriptionConfiguration(
    val apiKey: String,
    val baseUrl: String,
    val transcriptionModel: String,
    val languageCode: String?,
    val prompt: String?,
) {
    fun websocketBaseUrl(): String =
        baseUrl.removeSuffix("/")
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
}

enum class OpenAiRealtimePcmByteOrder {
    BIG_ENDIAN,
    LITTLE_ENDIAN,
}

sealed interface OpenAiRealtimeTranscriptionEvent {
    data class Status(val message: String) : OpenAiRealtimeTranscriptionEvent
    data class SpeechStarted(val itemId: String) : OpenAiRealtimeTranscriptionEvent
    data object SpeechStopped : OpenAiRealtimeTranscriptionEvent
    data class TranscriptDelta(val itemId: String, val delta: String) : OpenAiRealtimeTranscriptionEvent
    data class TranscriptCompleted(val itemId: String, val text: String) : OpenAiRealtimeTranscriptionEvent
    data class Failed(val message: String) : OpenAiRealtimeTranscriptionEvent
    data object Stopped : OpenAiRealtimeTranscriptionEvent
}

internal fun resamplePcm16To24kLittleEndian(
    input: ByteArray,
    sourceSampleRate: Int,
    byteOrder: OpenAiRealtimePcmByteOrder,
): ByteArray {
    require(sourceSampleRate > 0) { "PCM source sample rate must be positive" }
    require(input.size % 2 == 0) { "PCM16 input byte size must be even" }
    if (input.isEmpty()) return input

    val sourceSamples = ShortArray(input.size / 2)
    var inputIndex = 0
    var sampleIndex = 0
    while (inputIndex < input.size) {
        val first = input[inputIndex].toInt() and 0xff
        val second = input[inputIndex + 1].toInt() and 0xff
        sourceSamples[sampleIndex] = when (byteOrder) {
            OpenAiRealtimePcmByteOrder.BIG_ENDIAN -> ((first shl 8) or second).toShort()
            OpenAiRealtimePcmByteOrder.LITTLE_ENDIAN -> ((second shl 8) or first).toShort()
        }
        inputIndex += 2
        sampleIndex += 1
    }

    val targetSampleRate = 24_000
    val targetSamples = if (sourceSampleRate == targetSampleRate) {
        sourceSamples
    } else {
        val targetSize = (sourceSamples.size.toLong() * targetSampleRate / sourceSampleRate).toInt()
            .coerceAtLeast(1)
        ShortArray(targetSize) { targetIndex ->
            val sourcePosition = targetIndex.toDouble() * sourceSampleRate / targetSampleRate
            val leftIndex = floor(sourcePosition).toInt().coerceIn(sourceSamples.indices)
            val rightIndex = (leftIndex + 1).coerceAtMost(sourceSamples.lastIndex)
            val fraction = sourcePosition - leftIndex
            val value = sourceSamples[leftIndex] * (1.0 - fraction) + sourceSamples[rightIndex] * fraction
            value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    val output = ByteArray(targetSamples.size * 2)
    targetSamples.forEachIndexed { index, sample ->
        val value = sample.toInt()
        output[index * 2] = (value and 0xff).toByte()
        output[index * 2 + 1] = ((value ushr 8) and 0xff).toByte()
    }
    return output
}

private fun JsonObject.openAiErrorMessage(): String {
    val error = this["error"]?.jsonObject
    return error?.get("message")?.jsonPrimitive?.contentOrNull
        ?: this["message"]?.jsonPrimitive?.contentOrNull
        ?: "OpenAI realtime transcription failed"
}

private fun String.toSha256(): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(toByteArray(StandardCharsets.UTF_8))
    return digest.joinToString("") { byte -> "%02x".format(byte) }
}

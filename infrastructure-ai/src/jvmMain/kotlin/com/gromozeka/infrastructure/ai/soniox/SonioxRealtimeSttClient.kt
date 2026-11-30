package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.model.ai.AiHttpSettings
import com.gromozeka.domain.service.LiveTranscriptionException
import com.gromozeka.infrastructure.ai.runtime.SdkHttpSupport
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal const val DEFAULT_SONIOX_REALTIME_URL = "https://stt-rt.soniox.com/transcribe-websocket"
internal const val SONIOX_MAX_AUDIO_FRAME_BYTES = 32_000
private const val SONIOX_IDLE_TIMEOUT_MILLIS = 20_000
private val LIVE_LANGUAGE_TAG = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")
private val SONIOX_LANGUAGE_CODE = Regex("[a-z]{2}")

internal fun normalizeSonioxLanguageCode(language: String): String {
    val normalized = language.trim().lowercase()
    require(normalized.matches(LIVE_LANGUAGE_TAG)) { "Invalid language tag: $language" }
    return normalized.substringBefore('-').also { code ->
        require(code.matches(SONIOX_LANGUAGE_CODE)) {
            "Soniox requires a two-letter ISO 639-1 language code: $language"
        }
    }
}

internal enum class SonioxRealtimeAudioFormat {
    PCM_S16BE_16_KHZ_MONO,
    AUTO,
}

internal class SonioxRealtimeSttConfiguration(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val audioFormat: SonioxRealtimeAudioFormat,
    val languages: List<String>,
    val enableLanguageIdentification: Boolean,
    val enableSpeakerDiarization: Boolean,
    val enableEndpointDetection: Boolean,
    val nativeTranslationLanguage: String? = null,
    val contextText: String? = null,
    val httpSettings: AiHttpSettings = AiHttpSettings(),
) {
    init {
        require(model.isNotBlank()) { "Soniox model must not be blank" }
        require(languages.size <= 32 && languages.distinct().size == languages.size &&
            languages.all { it.matches(SONIOX_LANGUAGE_CODE) }) {
            "Soniox language hints must be distinct two-letter ISO 639-1 codes"
        }
        require(nativeTranslationLanguage == null || nativeTranslationLanguage.matches(SONIOX_LANGUAGE_CODE)) {
            "Soniox native translation language must be a two-letter ISO 639-1 code"
        }
        require(contextText == null || contextText.isNotBlank() && contextText.length <= 10_000) {
            "Soniox context must contain between 1 and 10,000 characters"
        }
    }

    fun endpoint(): URI {
        val base = URI(baseUrl)
        require(base.scheme?.lowercase() in setOf("http", "https") && !base.host.isNullOrBlank() &&
            base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null) {
            "Soniox base URL must be an absolute HTTP(S) endpoint"
        }
        val scheme = if (base.scheme.equals("https", ignoreCase = true)) "wss" else "ws"
        val path = base.rawPath.takeUnless { it.isNullOrBlank() || it == "/" } ?: "/transcribe-websocket"
        return URI("$scheme://${base.rawAuthority}${path.trimEnd('/')}")
    }

    fun httpClient(): HttpClient {
        val builder = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
        SdkHttpSupport.proxy(httpSettings, baseUrl)?.let { selected ->
            builder.proxy(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> = listOf(selected)
                override fun connectFailed(uri: URI, address: SocketAddress, error: IOException) = Unit
            })
        }
        SdkHttpSupport.tls(SdkHttpSupport.readCaBundle(httpSettings))?.let { tls ->
            builder.sslContext(SSLContext.getInstance("TLS").apply { init(null, arrayOf(tls.trustManager), SecureRandom()) })
        }
        return builder.build()
    }

    fun requestHeaders(): Map<String, String> {
        val headers = linkedMapOf("Authorization" to "Bearer $apiKey")
        SdkHttpSupport.headers(httpSettings).forEach { (name, value) ->
            headers.keys.firstOrNull { it.equals(name, ignoreCase = true) }?.let(headers::remove)
            headers[name] = value
        }
        return headers
    }

    fun startRequest(): String = buildJsonObject {
        put("model", model)
        when (audioFormat) {
            SonioxRealtimeAudioFormat.PCM_S16BE_16_KHZ_MONO -> {
                put("audio_format", "pcm_s16be")
                put("sample_rate", 16_000)
                put("num_channels", 1)
            }
            SonioxRealtimeAudioFormat.AUTO -> put("audio_format", "auto")
        }
        if (languages.isNotEmpty()) putJsonArray("language_hints") { languages.forEach(::add) }
        put("enable_language_identification", enableLanguageIdentification)
        put("enable_speaker_diarization", enableSpeakerDiarization)
        put("enable_endpoint_detection", enableEndpointDetection)
        contextText?.let { text -> put("context", buildJsonObject { put("text", text) }) }
        nativeTranslationLanguage?.let { target ->
            put("translation", buildJsonObject {
                put("type", "one_way")
                put("target_language", target)
            })
        }
        put("idle_timeout_ms", SONIOX_IDLE_TIMEOUT_MILLIS)
    }.toString()
}

@Serializable
internal data class SonioxRealtimeToken(
    val text: String,
    @SerialName("is_final") val isFinal: Boolean,
    @SerialName("start_ms") val startMillis: Long? = null,
    @SerialName("end_ms") val endMillis: Long? = null,
    val confidence: Double? = null,
    val speaker: String? = null,
    val language: String? = null,
    @SerialName("source_language") val sourceLanguage: String? = null,
    @SerialName("translation_status") val translationStatus: String? = null,
) {
    init {
        require(text.length <= 4_096) { "Soniox token text exceeds size limit" }
        require((startMillis == null) == (endMillis == null) &&
            (startMillis == null || startMillis >= 0 && endMillis!! >= startMillis)) {
            "Soniox token audio range is invalid"
        }
        require(confidence == null || confidence in 0.0..1.0) { "Soniox token confidence is invalid" }
        require(speaker == null || speaker.isNotBlank() && speaker.length <= 64) { "Soniox speaker id is invalid" }
        require(language == null || language.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*"))) {
            "Soniox token language is invalid"
        }
        require(sourceLanguage == null || sourceLanguage.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*"))) {
            "Soniox token source language is invalid"
        }
        require(translationStatus in setOf(null, "none", "original", "translation")) {
            "Soniox translation status is invalid"
        }
    }
}

@Serializable
internal data class SonioxRealtimeResponse(
    val tokens: List<SonioxRealtimeToken> = emptyList(),
    @SerialName("final_audio_proc_ms") val finalAudioMillis: Long = 0,
    @SerialName("total_audio_proc_ms") val totalAudioMillis: Long = 0,
    val finished: Boolean = false,
    @SerialName("error_code") val errorCode: Int? = null,
    @SerialName("error_type") val errorType: String? = null,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("request_id") val requestId: String? = null,
)

internal class SonioxRealtimeSttSession(
    private val configuration: SonioxRealtimeSttConfiguration,
    private val onResponse: (SonioxRealtimeResponse) -> Unit,
    private val onFailure: (Exception) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val writeMutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val finishingInput = AtomicBoolean(false)
    private val finished = CompletableDeferred<Unit>()
    private val failure = AtomicReference<Exception?>(null)
    private val messageBuffer = StringBuilder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var keepalive: Job? = null
    private var finalAudioMillis = 0L
    private var totalAudioMillis = 0L
    @Volatile private var socket: WebSocket? = null

    suspend fun start() {
        val builder = configuration.httpClient().newWebSocketBuilder()
        configuration.requestHeaders().forEach { (name, value) -> builder.header(name, value) }
        try {
            socket = runInterruptible(Dispatchers.IO) {
                builder.buildAsync(configuration.endpoint(), Listener()).get(20, TimeUnit.SECONDS)
            }
            sendText(configuration.startRequest())
            keepalive = scope.launch {
                try {
                    while (isActive) {
                        delay(10_000)
                        writeMutex.withLock {
                            if (!finishingInput.get() && !closed.get()) sendText("{\"type\":\"keepalive\"}")
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    fail(error)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val handshake = error.cause as? WebSocketHandshakeException ?: error as? WebSocketHandshakeException
            val status = handshake?.response?.statusCode()
            throw failure.get() ?: LiveTranscriptionException(
                message = if (status == null) "Soniox realtime connection failed" else
                    "Soniox realtime connection failed (HTTP $status)",
                retryable = status == null || status == 408 || status == 429 || status >= 500,
                cause = error,
            )
        }
    }

    suspend fun appendAudio(audio: ByteArray) = writeMutex.withLock {
        failure.get()?.let { throw it }
        check(!finishingInput.get()) { "Soniox realtime input is already finishing" }
        require(audio.isNotEmpty() && audio.size <= SONIOX_MAX_AUDIO_FRAME_BYTES &&
            (configuration.audioFormat != SonioxRealtimeAudioFormat.PCM_S16BE_16_KHZ_MONO || audio.size % 2 == 0)) {
            "Soniox realtime audio chunks must contain at most $SONIOX_MAX_AUDIO_FRAME_BYTES bytes " +
                "and complete PCM16 samples when using raw PCM"
        }
        val connected = checkNotNull(socket) { "Soniox realtime session is not connected" }
        try {
            runInterruptible(Dispatchers.IO) {
                connected.sendBinary(ByteBuffer.wrap(audio), true).get(10, TimeUnit.SECONDS)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw LiveTranscriptionException("Soniox realtime audio transport failed", retryable = true, cause = error)
        }
        Unit
    }

    suspend fun finishInput() {
        failure.get()?.let { throw it }
        check(finishingInput.compareAndSet(false, true)) { "Soniox realtime input is already finishing" }
        keepalive?.cancel()
        withTimeout(20_000) {
            writeMutex.withLock { sendText("") }
            finished.await()
        }
        failure.get()?.let { throw it }
    }

    private suspend fun sendText(text: String) {
        failure.get()?.let { throw it }
        check(!closed.get()) { "Soniox realtime session is closed" }
        val connected = checkNotNull(socket) { "Soniox realtime session is not connected" }
        try {
            runInterruptible(Dispatchers.IO) { connected.sendText(text, true).get(10, TimeUnit.SECONDS) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw LiveTranscriptionException("Soniox realtime control transport failed", retryable = true, cause = error)
        }
    }

    suspend fun close(): Unit = withContext(NonCancellable) {
        if (!closed.compareAndSet(false, true)) return@withContext
        keepalive?.cancel()
        scope.cancel()
        val connected = socket
        socket = null
        try {
            withContext(Dispatchers.IO) {
                connected?.sendClose(WebSocket.NORMAL_CLOSURE, "stopped")?.get(2, TimeUnit.SECONDS)
            }
        } catch (_: Exception) {
            // Closing is best effort after the explicit Soniox drain or failure.
        } finally {
            connected?.abort()
        }
    }

    private fun handle(message: String) {
        val response = json.decodeFromString<SonioxRealtimeResponse>(message)
        response.errorType?.let { type ->
            fail(LiveTranscriptionException(
                message = "Soniox realtime failed: $type${response.errorMessage?.let { ": $it" }.orEmpty()}",
                retryable = type in setOf(
                    "request_timeout",
                    "rate_limit_exceeded",
                    "limit_exceeded",
                    "max_concurrent_connections_reached",
                    "internal_error",
                    "service_unavailable",
                ),
            ))
            return
        }
        check(response.finalAudioMillis >= finalAudioMillis && response.totalAudioMillis >= totalAudioMillis &&
            response.totalAudioMillis >= response.finalAudioMillis) {
            "Soniox audio progress moved backwards"
        }
        finalAudioMillis = response.finalAudioMillis
        totalAudioMillis = response.totalAudioMillis
        onResponse(response)
        if (response.finished) finished.complete(Unit)
    }

    private fun fail(error: Exception) {
        if (closed.get() || !failure.compareAndSet(null, error)) return
        try {
            onFailure(error)
        } finally {
            finished.completeExceptionally(error)
            socket?.abort()
        }
    }

    private inner class Listener : WebSocket.Listener {
        override fun onOpen(webSocket: WebSocket) {
            socket = webSocket
            if (closed.get()) webSocket.abort() else webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            try {
                check(messageBuffer.length + data.length <= 1_048_576) { "Soniox realtime event exceeds size limit" }
                messageBuffer.append(data)
                if (last) {
                    val message = messageBuffer.toString()
                    messageBuffer.clear()
                    handle(message)
                }
                webSocket.request(1)
            } catch (error: Exception) {
                fail(error)
            }
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            fail(LiveTranscriptionException(
                "Soniox realtime connection was interrupted",
                retryable = true,
                cause = error,
            ))
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            if (!closed.get() && !finished.isCompleted) {
                fail(LiveTranscriptionException(
                    "Soniox realtime connection closed (code $statusCode)",
                    retryable = true,
                ))
            }
            return null
        }
    }
}

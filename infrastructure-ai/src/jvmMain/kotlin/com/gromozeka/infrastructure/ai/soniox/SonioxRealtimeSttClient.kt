package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.model.ai.AiHttpSettings
import java.net.URI
import java.net.http.HttpClient
import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal const val DEFAULT_SONIOX_REALTIME_URL = "https://stt-rt.soniox.com/transcribe-websocket"
internal const val SONIOX_MAX_AUDIO_FRAME_BYTES = 32_000
private const val SONIOX_IDLE_TIMEOUT_MILLIS = 20_000
private val LIVE_LANGUAGE_TAG = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")
private val SONIOX_LANGUAGE_CODE = Regex("[a-z]{2}")
private val ISO_639_3_TO_1: Map<String, String> by lazy {
    Locale.getISOLanguages().mapNotNull { iso6391 ->
        val locale = Locale.forLanguageTag(iso6391)
        runCatching { locale.getISO3Language().lowercase() }
            .getOrNull()
            ?.takeIf(String::isNotBlank)
            ?.let { iso6393 -> iso6393 to locale.language.lowercase() }
    }.toMap()
}

internal fun normalizeSonioxLanguageCode(language: String): String {
    val normalized = language.trim().lowercase()
    require(normalized.matches(LIVE_LANGUAGE_TAG)) { "Invalid language tag: $language" }
    val primaryLanguage = normalized.substringBefore('-')
    if (primaryLanguage.matches(SONIOX_LANGUAGE_CODE)) return primaryLanguage
    return requireNotNull(ISO_639_3_TO_1[primaryLanguage]) {
        "Soniox requires an ISO 639-1 language code and '$primaryLanguage' has no such equivalent"
    }
}

internal class SonioxRealtimeSttConfiguration(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val languages: List<String>,
    val enableLanguageIdentification: Boolean,
    val enableSpeakerDiarization: Boolean,
    val enableEndpointDetection: Boolean,
    val nativeTranslationLanguage: String? = null,
    val httpSettings: AiHttpSettings = AiHttpSettings(),
    val idleTimeoutMillis: Int = SONIOX_IDLE_TIMEOUT_MILLIS,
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
        require(idleTimeoutMillis in 3_000..20_000) {
            "Soniox idle timeout must be between 3000 and 20000 milliseconds"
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

    fun httpClient(): HttpClient = sonioxHttpClient(baseUrl, httpSettings)

    fun requestHeaders(): Map<String, String> = sonioxRequestHeaders(apiKey, httpSettings)

    fun startRequest(): String = buildJsonObject {
        put("model", model)
        put("audio_format", "pcm_s16be")
        put("sample_rate", 16_000)
        put("num_channels", 1)
        if (languages.isNotEmpty()) putJsonArray("language_hints") { languages.forEach(::add) }
        put("enable_language_identification", enableLanguageIdentification)
        put("enable_speaker_diarization", enableSpeakerDiarization)
        put("enable_endpoint_detection", enableEndpointDetection)
        put("enable_reconnect", true)
        nativeTranslationLanguage?.let { target ->
            put("translation", buildJsonObject {
                put("type", "one_way")
                put("target_language", target)
            })
        }
        put("idle_timeout_ms", idleTimeoutMillis)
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
    val type: String? = null,
    val id: Long? = null,
    val seq: Long? = null,
    @SerialName("reconnect_token") val reconnectToken: String? = null,
    @SerialName("reconnect_url") val reconnectUrl: String? = null,
    @SerialName("last_request") val lastRequest: Long? = null,
    val tokens: List<SonioxRealtimeToken> = emptyList(),
    @SerialName("final_audio_proc_ms") val finalAudioMillis: Long = 0,
    @SerialName("total_audio_proc_ms") val totalAudioMillis: Long = 0,
    val finished: Boolean = false,
    @SerialName("error_code") val errorCode: Int? = null,
    @SerialName("error_type") val errorType: String? = null,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("request_id") val requestId: String? = null,
)

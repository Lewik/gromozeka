package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.model.ai.AiHttpSettings
import com.gromozeka.infrastructure.ai.runtime.parseRetryAfter
import com.gromozeka.infrastructure.ai.runtime.retryDelayMillis
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal class SonioxAsyncSttClient(
    configuredBaseUrl: String?,
    apiKey: String,
    httpSettings: AiHttpSettings,
) {
    private val baseUrl = sonioxApiBaseUrl(configuredBaseUrl)
    private val client = sonioxHttpClient(baseUrl, httpSettings)
    private val headers = sonioxRequestHeaders(apiKey, httpSettings)
    private val maxAttempts = httpSettings.maxAttempts
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun transcribe(
        model: String,
        wav: ByteArray,
        languages: List<String>,
        contextText: String?,
    ): String {
        require(model.isNotBlank()) { "Soniox async model must not be blank" }
        require(wav.isNotEmpty()) { "Soniox async audio must not be empty" }
        require(languages.size <= 32 && languages.distinct().size == languages.size) {
            "Soniox language hints must be distinct"
        }
        var fileId: String? = null
        var transcriptionId: String? = null
        var primaryFailure: Throwable? = null
        try {
            fileId = validateResourceId(upload(wav).id, "file")
            transcriptionId = validateResourceId(
                createTranscription(model, fileId, languages, contextText).id,
                "transcription",
            )
            awaitCompletion(transcriptionId)
            return getTranscript(transcriptionId).text.trim()
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            val cleanupFailure = cleanup(transcriptionId, fileId)
            if (cleanupFailure != null) {
                primaryFailure?.addSuppressed(cleanupFailure) ?: throw cleanupFailure
            }
        }
    }

    private suspend fun upload(wav: ByteArray): SonioxUploadedFile {
        val boundary = "gromozeka-${UUID.randomUUID()}"
        val prefix = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n")
            append("Content-Type: audio/wav\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        val suffix = "\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8)
        val body = ByteArray(prefix.size + wav.size + suffix.size)
        prefix.copyInto(body)
        wav.copyInto(body, destinationOffset = prefix.size)
        suffix.copyInto(body, destinationOffset = prefix.size + wav.size)
        return decode(request(
            method = "POST",
            path = "/v1/files",
            body = body,
            contentType = "multipart/form-data; boundary=$boundary",
            expectedStatuses = setOf(201),
        ))
    }

    private suspend fun createTranscription(
        model: String,
        fileId: String,
        languages: List<String>,
        contextText: String?,
    ): SonioxAsyncTranscription {
        val body = buildJsonObject {
            put("model", model)
            put("file_id", fileId)
            if (languages.isNotEmpty()) putJsonArray("language_hints") { languages.forEach(::add) }
            put("enable_language_identification", true)
            put("enable_speaker_diarization", false)
            contextText?.let { text -> put("context", buildJsonObject { put("text", text) }) }
        }.toString().toByteArray(StandardCharsets.UTF_8)
        return decode(request(
            method = "POST",
            path = "/v1/transcriptions",
            body = body,
            contentType = "application/json",
            expectedStatuses = setOf(200, 201),
        ))
    }

    private suspend fun awaitCompletion(transcriptionId: String) {
        var pollDelayMillis = 100L
        while (true) {
            val state: SonioxAsyncTranscription = decode(request(
                method = "GET",
                path = "/v1/transcriptions/$transcriptionId",
                expectedStatuses = setOf(200),
            ))
            when (state.status) {
                "queued", "processing" -> {
                    delay(pollDelayMillis)
                    pollDelayMillis = minOf(pollDelayMillis * 2, 1_000L)
                }
                "completed" -> return
                "error" -> throw SonioxAsyncSttException(
                    "Soniox async transcription failed: ${state.errorType ?: "unknown"}" +
                        state.errorMessage?.let { ": $it" }.orEmpty(),
                )
                else -> error("Unknown Soniox async transcription status: ${state.status}")
            }
        }
    }

    private suspend fun getTranscript(transcriptionId: String): SonioxAsyncTranscript = decode(request(
        method = "GET",
        path = "/v1/transcriptions/$transcriptionId/transcript",
        expectedStatuses = setOf(200),
    ))

    private suspend fun cleanup(transcriptionId: String?, fileId: String?): Throwable? = withContext(NonCancellable) {
        val failures = mutableListOf<Throwable>()
        try {
            withTimeout(CLEANUP_TIMEOUT_MILLIS) {
                transcriptionId?.let { id ->
                    runCatching { delete("/v1/transcriptions/$id") }.exceptionOrNull()?.let(failures::add)
                }
                fileId?.let { id ->
                    runCatching { delete("/v1/files/$id") }.exceptionOrNull()?.let(failures::add)
                }
            }
        } catch (error: Throwable) {
            failures += error
        }
        failures.takeIf { it.isNotEmpty() }?.let { errors ->
            IllegalStateException("Soniox async cleanup failed").also { combined ->
                errors.forEach(combined::addSuppressed)
            }
        }
    }

    private suspend fun delete(path: String) {
        request(method = "DELETE", path = path, expectedStatuses = setOf(200, 204, 404))
    }

    private suspend fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String? = null,
        expectedStatuses: Set<Int>,
    ): ByteArray {
        val requestHeaders = LinkedHashMap(headers)
        if (contentType != null) {
            requestHeaders.keys.firstOrNull { it.equals("Content-Type", ignoreCase = true) }?.let(requestHeaders::remove)
            requestHeaders["Content-Type"] = contentType
        }
        val builder = HttpRequest.newBuilder(URI("$baseUrl$path"))
            .timeout(Duration.ofMinutes(5))
        requestHeaders.forEach(builder::header)
        val publisher = body?.let(HttpRequest.BodyPublishers::ofByteArray)
            ?: HttpRequest.BodyPublishers.noBody()
        val request = builder.method(method, publisher).build()
        var attempt = 1
        while (true) {
            val response = runInterruptible(Dispatchers.IO) {
                client.send(request, HttpResponse.BodyHandlers.ofByteArray())
            }
            val responseBody = response.body()
            require(responseBody.size <= MAX_RESPONSE_BYTES) { "Soniox REST response exceeds size limit" }
            if (response.statusCode() in expectedStatuses) return responseBody
            if (response.statusCode() != 429 || attempt >= maxAttempts) {
                throw restError(response.statusCode(), responseBody)
            }
            delay(retryDelayMillis(
                attempt = attempt,
                retryAfterMillis = parseRetryAfter(response.headers().firstValue("Retry-After").orElse(null)),
            ))
            attempt++
        }
    }

    private fun restError(status: Int, body: ByteArray): SonioxAsyncSttException {
        val error = runCatching { json.decodeFromString<SonioxRestError>(body.toString(StandardCharsets.UTF_8)) }.getOrNull()
        val detail = error?.errorType ?: "HTTP $status"
        val message = error?.message?.let { ": $it" }.orEmpty()
        return SonioxAsyncSttException("Soniox REST request failed: $detail$message")
    }

    private inline fun <reified T> decode(body: ByteArray): T {
        require(body.size <= MAX_RESPONSE_BYTES) { "Soniox REST response exceeds size limit" }
        return json.decodeFromString(body.toString(StandardCharsets.UTF_8))
    }

    private fun validateResourceId(value: String, kind: String): String = value.also {
        require(it.matches(RESOURCE_ID)) { "Soniox returned an invalid $kind id" }
    }

    private companion object {
        val RESOURCE_ID = Regex(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
        )
        const val CLEANUP_TIMEOUT_MILLIS = 10_000L
        const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024
    }
}

internal class SonioxAsyncSttException(message: String) : IllegalStateException(message)

@Serializable
private data class SonioxUploadedFile(val id: String)

@Serializable
private data class SonioxAsyncTranscription(
    val id: String,
    val status: String,
    @SerialName("error_type") val errorType: String? = null,
    @SerialName("error_message") val errorMessage: String? = null,
)

@Serializable
private data class SonioxAsyncTranscript(val text: String)

@Serializable
private data class SonioxRestError(
    @SerialName("error_type") val errorType: String? = null,
    val message: String? = null,
)
